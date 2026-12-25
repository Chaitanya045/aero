package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.CloudPlanContext
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.SixClockMetrics
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.perception.AccessibilityTraversalGuard
import com.skydive.mobile.core.router.LocalCommandRouter
import com.skydive.mobile.core.router.LocalRouteMatch
import com.skydive.mobile.core.router.SafetyDecision
import com.skydive.mobile.core.router.SafetyGate
import com.skydive.mobile.core.safety.PiiRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-owner pure-Kotlin state controller coordinating observation, Tier-0 local fast-path,
 * and Tier-1 guarded autonomous multi-step loop (up to [MAX_AUTONOMOUS_STEPS] steps):
 * - Tree-first perception with on-demand blind-spot vision capture.
 * - Mandatory on-device [PiiRedactor] before every cloud call & visual mask.
 * - SHA-256 [StructuralUiSettle] + 1350ms stale re-observe + [MutatingActionIdempotencyLock] (`H06`).
 * - Guarded 2-action micro-batching protected by [MidBatchGuard] (`H01`).
 * - Live [TargetResolver] node snapping.
 * - [FailureStreakBreaker] strategy switch & frontier VLM + vision escalation.
 * - Structured [InfoPool] working memory & resumable `AskUser`.
 * - Immediate in-flight voice steering via [steer] + [CloudPlanner.cancelActiveRequest].
 */
class AgentSessionController(
    private val driver: DeviceDriver,
    private val cloudPlanner: CloudPlanner,
    private val router: LocalCommandRouter = LocalCommandRouter(),
    private val safetyGate: SafetyGate = SafetyGate(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isOwnPackageAllowed: () -> Boolean = { false },
    private val piiRedactor: PiiRedactor = PiiRedactor(),
    private val structuralUiSettle: StructuralUiSettle = StructuralUiSettle(),
    private val targetResolver: TargetResolver = TargetResolver(),
    private val idempotencyLock: MutatingActionIdempotencyLock = MutatingActionIdempotencyLock(clockMs = clockMs),
    private val failureStreakBreaker: FailureStreakBreaker = FailureStreakBreaker(),
    val infoPool: InfoPool = InfoPool(),
    private val staleReobserveDelayMs: Long = STALE_REOBSERVE_DELAY_MS,
) {
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val pipelineMutex = Mutex()
    private val controlLock = Any()
    private val generationCounter = AtomicLong(0L)
    private val stepIdCounter = AtomicLong(0L)

    @Volatile
    private var activeJob: Job? = null

    private val pendingConfirmContext = AtomicReference<PendingConfirmContext?>(null)
    private val pendingAskUserMeta = AtomicReference<PendingAskUserMeta?>(null)

    private val recentHistory = ArrayDeque<String>()
    private var totalSessionCostUsd: Double = 0.0
    private var completedStepsCount: Int = 0

    fun setMode(mode: ExecutionMode) {
        _snapshot.update { it.copy(mode = mode) }
    }

    fun setActiveModel(modelId: String) {
        _snapshot.update { it.copy(activeModelId = modelId) }
    }

    fun setActiveSttLabel(label: String) {
        _snapshot.update { it.copy(activeSttLabel = label) }
    }

    fun setWakeWordConfig(enabled: Boolean, name: String) {
        val cleaned = name.trim().ifEmpty { "Aero" }
        _snapshot.update {
            it.copy(
                wakeWordEnabled = enabled,
                wakeWordName = cleaned,
            )
        }
    }

    fun updateSystemStatus(
        accessibilityConnected: Boolean,
        screenCaptureActive: Boolean,
        imeEnabled: Boolean,
        speakerHalfDuplex: Boolean,
    ) {
        _snapshot.update {
            it.copy(
                accessibilityConnected = accessibilityConnected,
                screenCaptureActive = screenCaptureActive,
                imeEnabled = imeEnabled,
                speakerHalfDuplex = speakerHalfDuplex,
            )
        }
    }

    fun startListeningSession(caption: String = "Listening...") {
        synchronized(controlLock) {
            generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            activeJob?.cancel()
            activeJob = null
        }
        cloudPlanner.cancelActiveRequest()
        // Preserve infoPool.pendingAskUser so voice answers to AskUser resume the original goal!
        driver.abortAllGestures()
        clearGoalAndSetState(
            AgentState.Listening(
                caption = caption.ifBlank { "Listening..." },
                isMicActive = true,
            ),
        )
    }

    fun updateListeningCaption(caption: String) {
        val normalized = caption.ifBlank { "Listening..." }
        _snapshot.update { current ->
            val state = current.state
            if (state is AgentState.Listening && state.isMicActive) {
                current.copy(state = state.copy(caption = normalized))
            } else {
                current
            }
        }
    }

    fun wakeListening(caption: String = "Listening...") {
        startListeningSession(caption)
    }

    fun showStatus(caption: String) {
        _snapshot.update {
            it.copy(
                state = AgentState.Listening(caption.ifBlank { "Ready" }, isMicActive = false),
            )
        }
    }

    fun collapseToIdle() {
        synchronized(controlLock) {
            generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            pendingAskUserMeta.set(null)
            activeJob?.cancel()
            activeJob = null
        }
        cloudPlanner.cancelActiveRequest()
        infoPool.reset()
        failureStreakBreaker.reset()
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.Idle)
    }

    fun hardStop(reason: String = "Stopped by user") {
        synchronized(controlLock) {
            generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            pendingAskUserMeta.set(null)
            activeJob?.cancel()
            activeJob = null
        }
        cloudPlanner.cancelActiveRequest()
        infoPool.reset()
        failureStreakBreaker.reset()
        idempotencyLock.reset()
        driver.abortAllGestures()
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.UserOverride(reason))
    }

    fun handleSecureScreen(packageName: String, reason: String) {
        synchronized(controlLock) {
            generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            pendingAskUserMeta.set(null)
            activeJob?.cancel()
            activeJob = null
        }
        cloudPlanner.cancelActiveRequest()
        infoPool.reset()
        failureStreakBreaker.reset()
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.SecurePaused(packageName, reason))
    }

    fun cancelPendingConfirm() {
        synchronized(controlLock) {
            generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            activeJob?.cancel()
            activeJob = null
        }
        driver.clearOverlays()
        driver.speakFeedback("Cancelled.")
        clearGoalAndSetState(AgentState.Listening("Action cancelled", isMicActive = false))
    }

    /**
     * Smoothly redirects an active in-flight goal by cancelling any pending OkHttp call,
     * aborting active gestures, preserving prior working notes, and launching the new instruction.
     */
    fun steer(
        newInstruction: String,
        allowOwnPackage: Boolean = false,
        modeOverride: ExecutionMode? = null,
    ): Job {
        val trimmed = newInstruction.trim()
        if (trimmed.isEmpty()) {
            return Job().apply { complete() }
        }
        if (isImmediateStopCommand(trimmed)) {
            hardStop("User said '$trimmed'")
            return Job().apply { complete() }
        }

        val previousGoal = _snapshot.value.activeGoal
            ?: infoPool.goal.takeIf { it.isNotBlank() }

        cloudPlanner.cancelActiveRequest()
        driver.abortAllGestures()
        val job = synchronized(controlLock) {
            val expectedGen = generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            pendingAskUserMeta.set(null)
            infoPool.clearPendingAskUser()
            activeJob?.cancel()

            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                pipelineMutex.withLock {
                    if (expectedGen != generationCounter.get()) return@withLock
                    processUserCommandLocked(
                        expectedGen = expectedGen,
                        command = trimmed,
                        allowOwnPackage = allowOwnPackage,
                        modeOverride = modeOverride,
                        steeredFromGoal = previousGoal,
                    )
                }
            }
            activeJob = newJob
            newJob
        }
        job.start()
        return job
    }

    /**
     * Submits a natural-language command through the serialized pipeline:
     * - Immediate stop-word bypass
     * - Smooth in-flight steering if a run is currently active (Thinking / Acting)
     * - Resumable `AskUser` continuation if awaiting a clarifying answer
     * - Step 0 Observe -> Secure Guard -> Tier-0 Single-Step Local Fast-Path (<20ms, $0)
     * - OR Tier-1 Guarded Autonomous Multi-Step Goal Loop
     */
    fun submitUserCommand(
        command: String,
        allowOwnPackage: Boolean = false,
        modeOverride: ExecutionMode? = null,
    ): Job {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return Job().apply { complete() }
        }

        if (isImmediateStopCommand(trimmed)) {
            hardStop("User said '$trimmed'")
            return Job().apply { complete() }
        }

        // Smooth in-flight steering when a new instruction arrives while actively thinking or acting.
        val shouldSteer = synchronized(controlLock) {
            val currentState = _snapshot.value.state
            activeJob?.isActive == true && (currentState is AgentState.Thinking || currentState is AgentState.Acting)
        }
        if (shouldSteer) {
            return steer(trimmed, allowOwnPackage, modeOverride)
        }

        cloudPlanner.cancelActiveRequest()
        val job = synchronized(controlLock) {
            val expectedGen = generationCounter.incrementAndGet()
            pendingConfirmContext.set(null)
            activeJob?.cancel()
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                pipelineMutex.withLock {
                    if (expectedGen != generationCounter.get()) return@withLock
                    processUserCommandLocked(
                        expectedGen = expectedGen,
                        command = trimmed,
                        allowOwnPackage = allowOwnPackage,
                        modeOverride = modeOverride,
                        steeredFromGoal = null,
                    )
                }
            }
            activeJob = newJob
            newJob
        }
        job.start()
        return job
    }

    /**
     * Executes the exact pending confirmation action after passing the Dual Verifier scope check.
     * If paused mid-goal in a multi-step loop, settles UI and resumes the loop from stepIndex + 1.
     */
    fun approvePendingConfirm(overrideAction: UiAction? = null): Job {
        val job = synchronized(controlLock) {
            // Atomically claim pending confirmation under controlLock to prevent double-approval & stop races.
            val ctx = pendingConfirmContext.getAndSet(null) ?: return Job().apply { complete() }
            val expectedGen = generationCounter.incrementAndGet()
            activeJob?.cancel()
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                pipelineMutex.withLock {
                    if (expectedGen != generationCounter.get()) return@withLock
                    val gen = expectedGen
                    val actualAction = overrideAction ?: ctx.request.pendingAction

                    if (!safetyGate.validateApprovalScope(ctx.request.pendingAction, actualAction)) {
                        val msg = "Blocked action that did not match the approved target."
                        driver.speakFeedback(msg)
                        recordStepAndMetrics(
                            command = ctx.command,
                            routeBadge = "${ctx.routeBadge}·SCOPE_BLOCK",
                            summary = msg,
                            t0Ms = ctx.t0Ms,
                            t1Ms = ctx.t1Ms,
                            t2Ms = ctx.t2Ms,
                            t3Ms = ctx.t3Ms,
                            t4Ms = 0L,
                            t5Ms = 0L,
                            costUsd = ctx.costUsd,
                            succeeded = false,
                        )
                        clearGoalAndSetState(AgentState.Listening(msg, isMicActive = false))
                        return@withLock
                    }

                    // Explicit confirmation releases any existing idempotency cooldown for this target.
                    val sig = actionSignature(actualAction)
                    val targetKey = ctx.targetKey.ifBlank { sig }
                    val mutCategory = MutatingActionIdempotencyLock.classifyMutatingAction(
                        action = actualAction,
                        targetLabel = ctx.targetLabel,
                    )
                    if (mutCategory != null) {
                        idempotencyLock.releaseOnExplicitConfirm(ctx.packageName, targetKey, sig)
                    }

                    // Shift goalStartedMs forward by paused time so reading the card never eats the wall-clock budget.
                    val pausedDurationMs = (clockMs() - ctx.pausedAtMs).coerceAtLeast(0L)
                    val adjustedGoalStartedMs = ctx.goalStartedMs + pausedDurationMs

                    val displayStep = if (ctx.isMultiStep) ctx.stepIndex else (_snapshot.value.steps.size + 1)
                    val displayMax = if (ctx.isMultiStep) ctx.maxSteps else 1
                    _snapshot.update {
                        it.copy(
                            activeGoal = if (ctx.isMultiStep) ctx.goal else null,
                            currentStepIndex = if (ctx.isMultiStep) ctx.stepIndex else 0,
                            maxSteps = if (ctx.isMultiStep) ctx.maxSteps else 0,
                            state = AgentState.Acting(actualAction.intentReason, displayStep, gen, displayMax),
                        )
                    }

                    val t4Start = clockMs()
                    val result = try {
                        driver.executeAction(
                            action = actualAction,
                            userConfirmed = true,
                            biometricVerified = ctx.request.requiresBiometric,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (gen == generationCounter.get()) {
                            recoverFromError(
                                command = ctx.command,
                                routeBadge = "${ctx.routeBadge}·CONFIRMED",
                                throwable = t,
                                t0Ms = ctx.t0Ms,
                                t1Ms = ctx.t1Ms,
                                t2Ms = ctx.t2Ms,
                                t3Ms = ctx.t3Ms,
                                costUsd = ctx.costUsd,
                            )
                        }
                        return@withLock
                    }
                    val t4Ms = if (result.dispatchMs > 0L) result.dispatchMs else (clockMs() - t4Start).coerceAtLeast(0L)

                    if (gen != generationCounter.get()) return@withLock
                    if (result.interruptedByUser) {
                        hardStop("Interrupted by user")
                        return@withLock
                    }

                    // Arm H06 idempotency lock immediately after confirmed mutating execution succeeds!
                    if (mutCategory != null && result.succeeded && ctx.beforeDigest != null) {
                        idempotencyLock.recordAccepted(
                            packageName = ctx.packageName,
                            targetUidOrLabel = targetKey,
                            actionSignature = sig,
                            preActionDigest = ctx.beforeDigest,
                            category = mutCategory,
                            nowMs = clockMs(),
                        )
                    }

                    try {
                        driver.waitForUiSettle(actualAction)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort UI settle.
                    }
                    if (gen != generationCounter.get()) return@withLock

                    val feedback = result.message.ifBlank { actualAction.intentReason }
                    val t5Start = clockMs()
                    if (!ctx.isMultiStep && feedback.isNotBlank()) {
                        driver.speakFeedback(feedback)
                    }
                    val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                    recordHistory("${ctx.command} -> ${actualAction.intentReason} (${if (result.succeeded) "ok" else "failed"})")
                    recordStepAndMetrics(
                        command = ctx.command,
                        routeBadge = "${ctx.routeBadge}·CONFIRMED",
                        summary = feedback,
                        t0Ms = ctx.t0Ms,
                        t1Ms = ctx.t1Ms,
                        t2Ms = ctx.t2Ms,
                        t3Ms = ctx.t3Ms,
                        t4Ms = t4Ms,
                        t5Ms = t5Ms,
                        costUsd = ctx.costUsd,
                        succeeded = result.succeeded,
                    )

                    if (!ctx.isMultiStep) {
                        clearGoalAndSetState(AgentState.Listening(feedback, isMicActive = false))
                        return@withLock
                    }

                    // Multi-step continuation: inspect settled screen (with structural digest) and resume from stepIndex + 1.
                    val updatedHistory = ctx.goalHistory.toMutableList()
                    val outcomeTag = if (result.succeeded) "confirmed, ok" else "confirmed, failed"
                    updatedHistory.add("Step ${ctx.stepIndex}: ${actualAction.intentReason} ($outcomeTag)")
                    infoPool.recordStep(
                        stepIndex = ctx.stepIndex,
                        actionSummary = actualAction.intentReason,
                        outcome = outcomeTag,
                        packageName = ctx.packageName,
                    )

                    var nextNoOpCount = ctx.consecutiveNoOpCount
                    var nextReflectionHint: String? = null
                    val visitedStateActions = ctx.visitedStateActions.toMutableSet()
                    if (ctx.beforeDigest != null) {
                        visitedStateActions.add(ctx.beforeDigest to sig)
                        val (afterScreen, afterDigest) = observePostActionWithStaleReobserve(ctx.beforeDigest, gen)
                        if (gen != generationCounter.get()) return@withLock
                        if (afterScreen != null && afterDigest == ctx.beforeDigest) {
                            nextNoOpCount++
                            if (nextNoOpCount >= MAX_CONSECUTIVE_NO_OPS) {
                                val stuckMsg = STUCK_LOOP_MESSAGE
                                driver.speakFeedback(stuckMsg)
                                clearGoalAndSetState(AgentState.Listening(stuckMsg, isMicActive = false))
                                return@withLock
                            }
                            nextReflectionHint = buildNoOpReflectionHint(ctx.stepIndex, actualAction.intentReason, result.succeeded)
                        } else if (afterScreen != null) {
                            nextNoOpCount = 0
                            nextReflectionHint = null
                            failureStreakBreaker.recordOutcome(toolNameForAction(actualAction), "", succeeded = true)
                        }
                    }

                    if (ctx.stepIndex >= ctx.maxSteps) {
                        if (feedback.isNotBlank()) {
                            driver.speakFeedback(feedback)
                        }
                        clearGoalAndSetState(AgentState.Listening(feedback, isMicActive = false))
                        return@withLock
                    }

                    runMultiStepGoalLoop(
                        goal = ctx.goal,
                        mode = ctx.modeOverride ?: _snapshot.value.mode,
                        modeOverride = ctx.modeOverride,
                        allowOwnPackage = ctx.allowOwnPackage,
                        gen = gen,
                        startStepIndex = ctx.stepIndex + 1,
                        maxSteps = ctx.maxSteps,
                        goalStartedMs = adjustedGoalStartedMs,
                        goalHistory = updatedHistory,
                        initialNoOpCount = nextNoOpCount,
                        initialReflectionHint = nextReflectionHint,
                        visitedStateActions = visitedStateActions,
                    )
                }
            }
            activeJob = newJob
            newJob
        }
        job.start()
        return job
    }

    private suspend fun processUserCommandLocked(
        expectedGen: Long,
        command: String,
        allowOwnPackage: Boolean,
        modeOverride: ExecutionMode?,
        steeredFromGoal: String?,
    ) {
        val gen = expectedGen
        if (gen != generationCounter.get()) return
        pendingConfirmContext.set(null)
        driver.clearOverlays()
        val mode = modeOverride ?: _snapshot.value.mode

        // Resumable AskUser: clear on steer; otherwise consume only if still within TTL.
        if (steeredFromGoal != null) {
            infoPool.clearPendingAskUser()
            pendingAskUserMeta.set(null)
        } else {
            val now = clockMs()
            val freshPending = infoPool.consumePendingAskUserIfFresh(nowMs = now)
            val meta = pendingAskUserMeta.getAndSet(null)
            if (freshPending != null) {
                val resumed = infoPool.resumeFromUserAnswer(freshPending, command)
                val pausedMs = if (meta != null) (now - meta.pausedAtMs).coerceAtLeast(0L) else 0L
                val adjustedStartedMs = if (meta != null) meta.goalStartedMs + pausedMs else now
                val resumedHistory = (meta?.goalHistory ?: emptyList()).toMutableList()
                resumedHistory.add("User answered '${resumed.question}': ${resumed.userAnswer}")
                val effectiveMode = modeOverride ?: meta?.modeOverride ?: mode
                val effectiveAllowOwn = allowOwnPackage || (meta?.allowOwnPackage == true)
                val maxSteps = meta?.maxSteps ?: MAX_AUTONOMOUS_STEPS
                val nextStep = (resumed.resumedFromStepIndex + 1).coerceAtMost(maxSteps)

                refreshInstalledAppCatalog()
                runMultiStepGoalLoop(
                    goal = resumed.restoredGoal.ifBlank { command },
                    mode = effectiveMode,
                    modeOverride = modeOverride ?: meta?.modeOverride,
                    allowOwnPackage = effectiveAllowOwn,
                    gen = gen,
                    startStepIndex = nextStep,
                    maxSteps = maxSteps,
                    goalStartedMs = adjustedStartedMs,
                    goalHistory = resumedHistory,
                    initialNoOpCount = 0,
                    initialReflectionHint = "User answered '${resumed.question}' with: '${resumed.userAnswer}'. Continue toward the original goal.",
                    visitedStateActions = mutableSetOf(),
                )
                return
            }
        }

        _snapshot.update {
            it.copy(
                activeGoal = null,
                currentStepIndex = 0,
                maxSteps = 0,
                state = AgentState.Thinking(caption = command, routeLabel = "OBSERVE"),
            )
        }

        // Step 0: Observe lightweight accessibility tree first.
        val t0Start = clockMs()
        val screen = try {
            driver.captureSnapshot(includeScreenshot = false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failT0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
            if (gen == generationCounter.get()) {
                recoverFromError(
                    command = command,
                    routeBadge = "OBSERVE",
                    throwable = t,
                    t0Ms = failT0Ms,
                )
            }
            return
        }
        val t0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
        if (gen != generationCounter.get()) return

        // Secure screen guard BEFORE routing or cloud transmission.
        safetyGate.checkSecureScreen(screen)?.let { pause ->
            driver.clearOverlays()
            clearGoalAndSetState(AgentState.SecurePaused(pause.packageName, pause.reason))
            return
        }

        // Tier 0: Local deterministic fast-path router ($0, <20ms) for single-intent commands ONLY.
        val localMatch = router.route(command, screen)
        if (localMatch != null) {
            executeSingleStepLocalMatch(
                command = command,
                localMatch = localMatch,
                screen = screen,
                mode = mode,
                modeOverride = modeOverride,
                allowOwnPackage = allowOwnPackage,
                t0Ms = t0Ms,
                gen = gen,
            )
            return
        }

        // Initialize InfoPool & reset FailureStreakBreaker for the new autonomous goal.
        val priorNotes = if (steeredFromGoal != null) infoPool.importantNotes else emptyList()
        infoPool.startTask(command)
        priorNotes.forEach { infoPool.addNote(it) }
        if (steeredFromGoal != null) {
            infoPool.addNote("Redirected mid-task from '$steeredFromGoal' to '$command'")
        }
        refreshInstalledAppCatalog()
        failureStreakBreaker.reset()

        // Tier 1: Guarded Autonomous Multi-Step Goal Loop.
        runMultiStepGoalLoop(
            goal = command,
            mode = mode,
            modeOverride = modeOverride,
            allowOwnPackage = allowOwnPackage,
            gen = gen,
            startStepIndex = 1,
            maxSteps = MAX_AUTONOMOUS_STEPS,
            goalStartedMs = clockMs(),
            goalHistory = mutableListOf(),
            initialNoOpCount = 0,
            initialReflectionHint = if (steeredFromGoal != null) {
                "User steered mid-task from '$steeredFromGoal' to '$command'. Adapt immediately."
            } else {
                null
            },
            visitedStateActions = mutableSetOf(),
        )
    }

    private fun refreshInstalledAppCatalog() {
        val apps = runCatching { driver.listTopAppNames(MAX_CATALOG_APPS) }.getOrDefault(emptyList())
        if (apps.isNotEmpty()) {
            infoPool.setInstalledAppCatalog(
                apps.map { name -> AppCatalogEntry(appName = name, packageName = "") },
            )
        }
    }

    private suspend fun executeSingleStepLocalMatch(
        command: String,
        localMatch: LocalRouteMatch,
        screen: ScreenSnapshot,
        mode: ExecutionMode,
        modeOverride: ExecutionMode?,
        allowOwnPackage: Boolean,
        t0Ms: Long,
        gen: Long,
    ) {
        if (localMatch.action is UiAction.Stop) {
            hardStop(localMatch.action.reason)
            return
        }

        val action = localMatch.action
        val routeBadge = localMatch.routeLabel
        val matchedBounds = localMatch.matchedNodeBounds
        val spokenReply = action.intentReason

        val effectiveAction = if (mode == ExecutionMode.GUIDE) {
            toGuideHighlightIfPointTarget(action, screen, matchedBounds)
        } else {
            action
        }

        val effectiveAllowOwn = allowOwnPackage || isOwnPackageAllowed()
        val t3Start = clockMs()
        val decision = safetyGate.evaluate(
            action = effectiveAction,
            snapshot = screen,
            mode = mode,
            userCommand = command,
            allowOwnPackage = effectiveAllowOwn,
        )
        val t3Ms = (clockMs() - t3Start).coerceAtLeast(0L)
        if (gen != generationCounter.get()) return

        if (mode == ExecutionMode.DRY_RUN) {
            handleDryRunDecision(
                decision = decision,
                effectiveAction = effectiveAction,
                screen = screen,
                matchedBounds = matchedBounds,
                command = command,
                routeBadge = routeBadge,
                t0Ms = t0Ms,
                t1Ms = 0L,
                t2Ms = 0L,
                t3Ms = t3Ms,
                costUsd = 0.0,
            )
            return
        }

        when (decision) {
            is SafetyDecision.PauseSecure -> {
                driver.clearOverlays()
                clearGoalAndSetState(AgentState.SecurePaused(decision.packageName, decision.reason))
            }

            is SafetyDecision.Block -> {
                val t5Start = clockMs()
                driver.speakFeedback(decision.reason)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·BLOCKED",
                    summary = decision.reason,
                    t0Ms = t0Ms,
                    t1Ms = 0L,
                    t2Ms = 0L,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = 0.0,
                    succeeded = false,
                )
                clearGoalAndSetState(AgentState.Listening(decision.reason, isMicActive = false))
            }

            is SafetyDecision.RequireConfirm -> {
                val now = clockMs()
                val targetNode = resolveNodeForAction(effectiveAction, screen)
                val targetLabel = resolveTargetLabel(effectiveAction, targetNode)
                val targetKey = resolveTargetKey(effectiveAction, targetNode)
                pendingConfirmContext.set(
                    PendingConfirmContext(
                        request = decision.request,
                        command = command,
                        routeBadge = routeBadge,
                        t0Ms = t0Ms,
                        t1Ms = 0L,
                        t2Ms = 0L,
                        t3Ms = t3Ms,
                        costUsd = 0.0,
                        generation = gen,
                        isMultiStep = false,
                        goal = command,
                        stepIndex = 1,
                        maxSteps = 1,
                        goalHistory = emptyList(),
                        allowOwnPackage = allowOwnPackage,
                        modeOverride = modeOverride,
                        goalStartedMs = now,
                        pausedAtMs = now,
                        beforeDigest = structuralUiSettle.structuralDigest(screen),
                        packageName = screen.packageName,
                        targetKey = targetKey,
                        targetLabel = targetLabel,
                        consecutiveNoOpCount = 0,
                        visitedStateActions = emptySet(),
                    ),
                )
                _snapshot.update { it.copy(state = AgentState.AwaitingConfirm(decision.request)) }
                driver.speakFeedback("${decision.request.summaryTitle}. Please confirm.")
            }

            is SafetyDecision.Allow -> {
                dispatchSingleStepAllowedAction(
                    action = effectiveAction,
                    command = command,
                    routeBadge = routeBadge,
                    spokenReply = spokenReply,
                    t0Ms = t0Ms,
                    t1Ms = 0L,
                    t2Ms = 0L,
                    t3Ms = t3Ms,
                    costUsd = 0.0,
                    gen = gen,
                )
            }
        }
    }

    private suspend fun runMultiStepGoalLoop(
        goal: String,
        mode: ExecutionMode,
        modeOverride: ExecutionMode?,
        allowOwnPackage: Boolean,
        gen: Long,
        startStepIndex: Int,
        maxSteps: Int,
        goalStartedMs: Long,
        goalHistory: MutableList<String>,
        initialNoOpCount: Int,
        initialReflectionHint: String?,
        visitedStateActions: MutableSet<Pair<String, String>>,
    ) {
        var consecutiveNoOpCount = initialNoOpCount
        var selfClickRetryCount = 0
        var reflectionHint: String? = initialReflectionHint
        var failureStreakDirective: String? = null
        var escalatedModelId: String? = null
        var explicitVisionRequested = false

        for (stepIndex in startStepIndex..maxSteps) {
            if (gen != generationCounter.get()) return

            // Wall-clock safety budget guard.
            if (stepIndex > 1 && (clockMs() - goalStartedMs) >= MAX_GOAL_WALL_MS) {
                val timeoutMsg = "Reached the time limit for this task."
                driver.speakFeedback(timeoutMsg)
                clearGoalAndSetState(AgentState.Listening(timeoutMsg, isMicActive = false))
                return
            }

            val activeModel = escalatedModelId ?: _snapshot.value.activeModelId
            _snapshot.update {
                it.copy(
                    activeGoal = goal,
                    currentStepIndex = stepIndex,
                    maxSteps = maxSteps,
                    state = AgentState.Thinking(
                        caption = goal,
                        routeLabel = "CLOUD:$activeModel",
                        stepIndex = stepIndex,
                        maxSteps = maxSteps,
                    ),
                )
            }

            // Tree-first observation: lightweight multi-window accessibility hierarchy only.
            val t0Start = clockMs()
            val rawScreen = try {
                driver.captureSnapshot(includeScreenshot = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val failT0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
                if (gen == generationCounter.get()) {
                    recoverFromError(
                        command = goal,
                        routeBadge = "OBSERVE",
                        throwable = t,
                        t0Ms = failT0Ms,
                    )
                }
                return
            }
            if (gen != generationCounter.get()) return

            // Verify secure screen BEFORE PII redaction or any visual capture / cloud call.
            safetyGate.checkSecureScreen(rawScreen)?.let { pause ->
                driver.clearOverlays()
                clearGoalAndSetState(AgentState.SecurePaused(pause.packageName, pause.reason))
                return
            }

            // Mandatory on-device PII redaction before cloud prompt or visual capture.
            val redacted = piiRedactor.redact(rawScreen)

            // Trigger on-demand vision ONLY on genuine blind spots or escalation.
            val currentStreak = maxOf(failureStreakBreaker.currentStreak(), failureStreakBreaker.totalFailureStreak())
            val blindSpotReason = detectVisualBlindSpot(
                snapshot = redacted.snapshot,
                failureStreak = currentStreak,
                explicitVisionRequested = explicitVisionRequested,
            )
            val combinedRedactionRects = (redacted.redactionRects + rawScreen.piiRedactionRects).distinct()
            val visualJpeg = if (blindSpotReason != null) {
                try {
                    driver.captureOnDemandVisual(redacted.snapshot, combinedRedactionRects)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            val t0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
            if (gen != generationCounter.get()) return

            val cloudSnapshot = redacted.snapshot.copy(
                jpegBytes = visualJpeg?.takeIf { it.isNotEmpty() },
            )
            val beforeDigest = structuralUiSettle.structuralDigest(rawScreen)

            val installedApps = infoPool.installedAppCatalog.map { it.appName }
            val planContext = CloudPlanContext(
                infoPoolBlock = infoPool.toPromptBlock(),
                installedApps = installedApps,
                failureStreakDirective = failureStreakDirective,
                preferredModelId = escalatedModelId,
                visionRequested = blindSpotReason != null,
            )

            val planBatch = try {
                cloudPlanner.planNextActions(
                    userCommand = goal,
                    snapshot = cloudSnapshot,
                    mode = mode,
                    history = goalHistory.toList(),
                    stepIndex = stepIndex,
                    maxSteps = maxSteps,
                    reflectionHint = reflectionHint,
                    context = planContext,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (gen == generationCounter.get()) {
                    recoverFromError(
                        command = goal,
                        routeBadge = "CLOUD:$activeModel",
                        throwable = t,
                        t0Ms = t0Ms,
                    )
                }
                return
            }
            if (gen != generationCounter.get()) return

            val routeBadge = "CLOUD:${planBatch.modelId}"
            val t1Ms = planBatch.transportMs
            val t2Ms = planBatch.inferenceMs
            val costUsd = planBatch.estimatedCostUsd

            val actionsQueue = planBatch.actions.ifEmpty { listOf(planBatch.primaryAction) }.toMutableList()

            // Process leading Remember note inline without mutating UI or burning a full step.
            if (actionsQueue.firstOrNull() is UiAction.Remember) {
                val rememberAction = actionsQueue.removeAt(0) as UiAction.Remember
                infoPool.addNote(rememberAction.note)
                goalHistory.add("Step $stepIndex: Remembered '${rememberAction.note.take(80)}'")
                recordHistory("$goal -> Remembered: ${rememberAction.note.take(80)}")
                recordStepAndMetrics(
                    command = goal,
                    routeBadge = "$routeBadge·REMEMBER",
                    summary = "Saved note: ${rememberAction.note.take(80)}",
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = 0L,
                    t4Ms = 0L,
                    t5Ms = 0L,
                    costUsd = costUsd,
                    succeeded = true,
                )
                if (actionsQueue.isEmpty()) {
                    continue
                }
            }

            val action = actionsQueue[0]
            val batchSecondAction: UiAction? = actionsQueue.getOrNull(1)

            // Handle terminal and utility actions immediately.
            when (action) {
                is UiAction.Stop -> {
                    hardStop(action.reason)
                    return
                }

                is UiAction.FinishTask -> {
                    val t5Start = clockMs()
                    driver.speakFeedback(action.summary)
                    val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                    recordHistory("$goal -> Done: ${action.summary}")
                    infoPool.recordStep(stepIndex, "FinishTask", action.summary, rawScreen.packageName)
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = "$routeBadge·DONE",
                        summary = action.summary,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = 0L,
                        t4Ms = 0L,
                        t5Ms = t5Ms,
                        costUsd = costUsd,
                        succeeded = true,
                    )
                    clearGoalAndSetState(AgentState.Listening(action.summary, isMicActive = false))
                    return
                }

                is UiAction.AskUser -> {
                    val now = clockMs()
                    infoPool.pauseForUserQuestion(
                        question = action.question,
                        stepIndex = stepIndex,
                        packageName = rawScreen.packageName,
                        nowMs = now,
                    )
                    pendingAskUserMeta.set(
                        PendingAskUserMeta(
                            goalHistory = goalHistory.toList(),
                            allowOwnPackage = allowOwnPackage,
                            modeOverride = modeOverride,
                            goalStartedMs = goalStartedMs,
                            pausedAtMs = now,
                            maxSteps = maxSteps,
                        ),
                    )
                    val t5Start = clockMs()
                    driver.speakFeedback(action.question)
                    val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                    recordHistory("$goal -> Asked: ${action.question}")
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = "$routeBadge·ASK",
                        summary = action.question,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = 0L,
                        t4Ms = 0L,
                        t5Ms = t5Ms,
                        costUsd = costUsd,
                        succeeded = true,
                    )
                    clearGoalAndSetState(AgentState.Listening(action.question, isMicActive = false))
                    return
                }

                is UiAction.SpeakOnly -> {
                    val t5Start = clockMs()
                    driver.speakFeedback(action.message)
                    val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                    recordHistory("$goal -> ${action.message}")
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = routeBadge,
                        summary = action.message,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = 0L,
                        t4Ms = 0L,
                        t5Ms = t5Ms,
                        costUsd = costUsd,
                        succeeded = true,
                    )
                    clearGoalAndSetState(AgentState.Listening(action.message, isMicActive = false))
                    return
                }

                is UiAction.Wait -> {
                    val clampedMs = action.durationMs.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
                    _snapshot.update {
                        it.copy(
                            state = AgentState.Acting(action.intentReason, stepIndex, gen, maxSteps),
                        )
                    }
                    val t4Start = clockMs()
                    delay(clampedMs)
                    if (gen != generationCounter.get()) return
                    val t4Ms = (clockMs() - t4Start).coerceAtLeast(0L)

                    goalHistory.add("Step $stepIndex: ${action.intentReason} (${clampedMs}ms)")
                    infoPool.recordStep(stepIndex, action.intentReason, "waited ${clampedMs}ms", rawScreen.packageName)
                    recordHistory("$goal -> ${action.intentReason}")
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = "$routeBadge·WAIT",
                        summary = action.intentReason,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = 0L,
                        t4Ms = t4Ms,
                        t5Ms = 0L,
                        costUsd = costUsd,
                        succeeded = true,
                    )

                    val afterWaitScreen = captureLightweightOrNull()
                    if (gen != generationCounter.get()) return
                    val afterWaitDigest = afterWaitScreen?.let { structuralUiSettle.structuralDigest(it) }
                    if (afterWaitScreen != null && afterWaitDigest == beforeDigest) {
                        consecutiveNoOpCount++
                        if (consecutiveNoOpCount >= MAX_CONSECUTIVE_NO_OPS) {
                            driver.speakFeedback(STUCK_LOOP_MESSAGE)
                            clearGoalAndSetState(AgentState.Listening(STUCK_LOOP_MESSAGE, isMicActive = false))
                            return
                        }
                        reflectionHint = buildNoOpReflectionHint(stepIndex, action.intentReason, succeeded = true)
                    } else if (afterWaitScreen != null) {
                        consecutiveNoOpCount = 0
                        reflectionHint = null
                    }
                    continue
                }

                else -> Unit
            }

            // Live TargetResolver snapping before safety evaluation & actuation.
            val snappedAction = snapActionToLiveTree(action, rawScreen)

            // In GUIDE mode, convert Tap/ClickNode into non-mutating GuideHighlight before safety evaluation.
            val effectiveAction = if (mode == ExecutionMode.GUIDE) {
                toGuideHighlightIfPointTarget(snappedAction, rawScreen, matchedBounds = null)
            } else {
                snappedAction
            }

            val effectiveAllowOwn = allowOwnPackage || isOwnPackageAllowed()
            val t3Start = clockMs()
            val decision = safetyGate.evaluate(
                action = effectiveAction,
                snapshot = rawScreen,
                mode = mode,
                userCommand = goal,
                allowOwnPackage = effectiveAllowOwn,
            )
            val t3Ms = (clockMs() - t3Start).coerceAtLeast(0L)
            if (gen != generationCounter.get()) return

            // DRY_RUN: preview only, NEVER mutate, exit loop.
            if (mode == ExecutionMode.DRY_RUN) {
                handleDryRunDecision(
                    decision = decision,
                    effectiveAction = effectiveAction,
                    screen = rawScreen,
                    matchedBounds = null,
                    command = goal,
                    routeBadge = routeBadge,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    costUsd = costUsd,
                )
                return
            }

            // H06 Mutating-Action Idempotency Lock check (after PauseSecure/Block/GUIDE/DRY_RUN):
            // Prevents duplicate execution OR duplicate confirm spam while a slow backend mutation is still in flight.
            if (mode == ExecutionMode.ACT &&
                (decision is SafetyDecision.Allow || decision is SafetyDecision.RequireConfirm) &&
                effectiveAction !is UiAction.GuideHighlight
            ) {
                val targetNode = resolveNodeForAction(effectiveAction, rawScreen)
                val targetLabel = resolveTargetLabel(effectiveAction, targetNode)
                val targetKey = resolveTargetKey(effectiveAction, targetNode)
                val sig = actionSignature(effectiveAction)
                val mutCategory = MutatingActionIdempotencyLock.classifyMutatingAction(effectiveAction, targetLabel)
                if (mutCategory != null) {
                    val lockDecision = idempotencyLock.checkExecution(
                        packageName = rawScreen.packageName,
                        targetUidOrLabel = targetKey,
                        actionSignature = sig,
                        currentDigest = beforeDigest,
                        nowMs = clockMs(),
                    )
                    if (lockDecision is IdempotencyDecision.Blocked) {
                        if (!lockDecision.uiUnchanged && decision is SafetyDecision.Allow) {
                            // Structural digest actually changed on a non-confirm Allow action -> release and allow.
                            idempotencyLock.releaseOnExplicitConfirm(rawScreen.packageName, targetKey, sig)
                        } else if (lockDecision.uiUnchanged) {
                            goalHistory.add("Step $stepIndex: Blocked duplicate ${mutCategory.name} on '$targetKey'")
                            infoPool.recordStep(
                                stepIndex = stepIndex,
                                actionSummary = effectiveAction.intentReason,
                                outcome = "blocked by idempotency lock",
                                packageName = rawScreen.packageName,
                            )
                            recordStepAndMetrics(
                                command = goal,
                                routeBadge = "$routeBadge·IDEMPOTENCY_GUARD",
                                summary = lockDecision.reason,
                                t0Ms = t0Ms,
                                t1Ms = t1Ms,
                                t2Ms = t2Ms,
                                t3Ms = t3Ms,
                                t4Ms = 0L,
                                t5Ms = 0L,
                                costUsd = costUsd,
                                succeeded = false,
                            )
                            if (staleReobserveDelayMs > 0L) {
                                delay(staleReobserveDelayMs)
                                if (gen != generationCounter.get()) return
                            }
                            val reobserved = captureLightweightOrNull()
                            val reobservedDigest = reobserved?.let { structuralUiSettle.structuralDigest(it) }
                            if (reobserved != null && reobservedDigest != beforeDigest) {
                                consecutiveNoOpCount = 0
                                reflectionHint = "Previous ${mutCategory.name} action completed asynchronously; inspect the updated screen."
                            } else {
                                consecutiveNoOpCount++
                                if (consecutiveNoOpCount >= MAX_CONSECUTIVE_NO_OPS) {
                                    driver.speakFeedback(lockDecision.reason)
                                    clearGoalAndSetState(AgentState.Listening(lockDecision.reason, isMicActive = false))
                                    return
                                }
                                reflectionHint = lockDecision.reason
                            }
                            continue
                        }
                    }
                }
            }

            when (decision) {
                is SafetyDecision.PauseSecure -> {
                    driver.clearOverlays()
                    clearGoalAndSetState(AgentState.SecurePaused(decision.packageName, decision.reason))
                    return
                }

                is SafetyDecision.Block -> {
                    val isOwnScreenSelfClick =
                        mode != ExecutionMode.GUIDE &&
                            rawScreen.packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true) &&
                            decision.reason.contains("self-click", ignoreCase = true)

                    if (isOwnScreenSelfClick &&
                        selfClickRetryCount < MAX_SELF_CLICK_RETRIES &&
                        consecutiveNoOpCount + 1 < MAX_CONSECUTIVE_NO_OPS &&
                        stepIndex < maxSteps
                    ) {
                        selfClickRetryCount++
                        consecutiveNoOpCount++
                        goalHistory.add("Step $stepIndex: ${effectiveAction.intentReason} (blocked self-click on AERO)")
                        recordStepAndMetrics(
                            command = goal,
                            routeBadge = "$routeBadge·SELF_CLICK_RETRY",
                            summary = decision.reason,
                            t0Ms = t0Ms,
                            t1Ms = t1Ms,
                            t2Ms = t2Ms,
                            t3Ms = t3Ms,
                            t4Ms = 0L,
                            t5Ms = 0L,
                            costUsd = costUsd,
                            succeeded = false,
                        )
                        reflectionHint = SELF_CLICK_REFLECTION_HINT
                        continue
                    }

                    val t5Start = clockMs()
                    driver.speakFeedback(decision.reason)
                    val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = "$routeBadge·BLOCKED",
                        summary = decision.reason,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = t3Ms,
                        t4Ms = 0L,
                        t5Ms = t5Ms,
                        costUsd = costUsd,
                        succeeded = false,
                    )
                    clearGoalAndSetState(AgentState.Listening(decision.reason, isMicActive = false))
                    return
                }

                is SafetyDecision.RequireConfirm -> {
                    val targetNode = resolveNodeForAction(effectiveAction, rawScreen)
                    val targetLabel = resolveTargetLabel(effectiveAction, targetNode)
                    val targetKey = resolveTargetKey(effectiveAction, targetNode)
                    pendingConfirmContext.set(
                        PendingConfirmContext(
                            request = decision.request,
                            command = goal,
                            routeBadge = routeBadge,
                            t0Ms = t0Ms,
                            t1Ms = t1Ms,
                            t2Ms = t2Ms,
                            t3Ms = t3Ms,
                            costUsd = costUsd,
                            generation = gen,
                            isMultiStep = true,
                            goal = goal,
                            stepIndex = stepIndex,
                            maxSteps = maxSteps,
                            goalHistory = goalHistory.toList(),
                            allowOwnPackage = allowOwnPackage,
                            modeOverride = modeOverride,
                            goalStartedMs = goalStartedMs,
                            pausedAtMs = clockMs(),
                            beforeDigest = beforeDigest,
                            packageName = rawScreen.packageName,
                            targetKey = targetKey,
                            targetLabel = targetLabel,
                            consecutiveNoOpCount = consecutiveNoOpCount,
                            visitedStateActions = visitedStateActions.toSet(),
                        ),
                    )
                    _snapshot.update {
                        it.copy(
                            activeGoal = goal,
                            currentStepIndex = stepIndex,
                            maxSteps = maxSteps,
                            state = AgentState.AwaitingConfirm(decision.request),
                        )
                    }
                    driver.speakFeedback("${decision.request.summaryTitle}. Please confirm.")
                    return
                }

                is SafetyDecision.Allow -> {
                    if (effectiveAction is UiAction.GuideHighlight) {
                        driver.showGuideHighlight(effectiveAction.bounds, effectiveAction.label, effectiveAction.spokenHint)
                        val t5Start = clockMs()
                        driver.speakFeedback(effectiveAction.spokenHint)
                        val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)
                        recordHistory("$goal -> Guide: ${effectiveAction.label}")
                        recordStepAndMetrics(
                            command = goal,
                            routeBadge = "$routeBadge·GUIDE",
                            summary = effectiveAction.label,
                            t0Ms = t0Ms,
                            t1Ms = t1Ms,
                            t2Ms = t2Ms,
                            t3Ms = t3Ms,
                            t4Ms = 0L,
                            t5Ms = t5Ms,
                            costUsd = costUsd,
                            succeeded = true,
                        )
                        clearGoalAndSetState(
                            AgentState.Guiding(effectiveAction.label, effectiveAction.bounds, effectiveAction.spokenHint),
                        )
                        return
                    }

                    // ACT mode: execute atomic action 1, settle UI, and verify visible progress.
                    val targetNode = resolveNodeForAction(effectiveAction, rawScreen)
                    val targetLabel = resolveTargetLabel(effectiveAction, targetNode)
                    val targetKey = resolveTargetKey(effectiveAction, targetNode)
                    val sig = actionSignature(effectiveAction)
                    val mutCategory = MutatingActionIdempotencyLock.classifyMutatingAction(effectiveAction, targetLabel)

                    if (gen != generationCounter.get()) return
                    _snapshot.update {
                        it.copy(
                            activeGoal = goal,
                            currentStepIndex = stepIndex,
                            maxSteps = maxSteps,
                            state = AgentState.Acting(effectiveAction.intentReason, stepIndex, gen, maxSteps),
                        )
                    }

                    val t4Start = clockMs()
                    val result = try {
                        driver.executeAction(effectiveAction)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (gen == generationCounter.get()) {
                            recoverFromError(
                                command = goal,
                                routeBadge = routeBadge,
                                throwable = t,
                                t0Ms = t0Ms,
                                t1Ms = t1Ms,
                                t2Ms = t2Ms,
                                t3Ms = t3Ms,
                                costUsd = costUsd,
                            )
                        }
                        return
                    }
                    val t4Ms = if (result.dispatchMs > 0L) result.dispatchMs else (clockMs() - t4Start).coerceAtLeast(0L)

                    if (gen != generationCounter.get()) return
                    if (result.interruptedByUser) {
                        hardStop("Interrupted by user touch")
                        return
                    }

                    // Record accepted mutating action in H06 idempotency lock immediately.
                    if (mutCategory != null && result.succeeded) {
                        idempotencyLock.recordAccepted(
                            packageName = rawScreen.packageName,
                            targetUidOrLabel = targetKey,
                            actionSignature = sig,
                            preActionDigest = beforeDigest,
                            category = mutCategory,
                            nowMs = clockMs(),
                        )
                    }

                    try {
                        driver.waitForUiSettle(effectiveAction)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort UI settle.
                    }
                    if (gen != generationCounter.get()) return

                    val stepSummary = effectiveAction.intentReason.ifBlank { result.message }
                    val statusTag = if (result.succeeded) "ok" else "failed: ${result.message}"
                    goalHistory.add("Step $stepIndex: $stepSummary ($statusTag)")
                    infoPool.recordStep(stepIndex, stepSummary, statusTag, rawScreen.packageName)
                    recordHistory("$goal -> $stepSummary (${if (result.succeeded) "ok" else "failed"})")
                    recordStepAndMetrics(
                        command = goal,
                        routeBadge = routeBadge,
                        summary = stepSummary,
                        t0Ms = t0Ms,
                        t1Ms = t1Ms,
                        t2Ms = t2Ms,
                        t3Ms = t3Ms,
                        t4Ms = t4Ms,
                        t5Ms = 0L,
                        costUsd = costUsd,
                        succeeded = result.succeeded,
                    )

                    // Guarded 2-action micro-batching (H01 fix): verify MidBatchGuard before step 2!
                    var batchSecondExecuted = false
                    var batchSecondSucceeded = result.succeeded
                    var lastToolName = toolNameForAction(effectiveAction)
                    var lastActionError = if (result.succeeded) "" else result.message

                    if (batchSecondAction != null && result.succeeded) {
                        val midBatchScreen = captureLightweightOrNull()
                        if (gen != generationCounter.get()) return

                        if (midBatchScreen != null) {
                            safetyGate.checkSecureScreen(midBatchScreen)?.let { pause ->
                                driver.clearOverlays()
                                clearGoalAndSetState(AgentState.SecurePaused(pause.packageName, pause.reason))
                                return
                            }

                            val expectedUid = resolveExpectedBatchTargetUid(
                                firstAction = effectiveAction,
                                secondAction = batchSecondAction,
                                beforeScreen = rawScreen,
                            )
                            val abortReason = MidBatchGuard.shouldAbortBatch(
                                before = rawScreen,
                                after = midBatchScreen,
                                expectedTargetUid = expectedUid,
                                expectedPackage = rawScreen.packageName,
                            )
                            if (abortReason != null) {
                                val abortMsg = "Mid-batch step 2 aborted: ${abortReason.message}"
                                goalHistory.add("Step $stepIndex.2: $abortMsg")
                                infoPool.recordStep(stepIndex, batchSecondAction.intentReason, "batch aborted", midBatchScreen.packageName)
                                recordStepAndMetrics(
                                    command = goal,
                                    routeBadge = "$routeBadge·BATCH_ABORT",
                                    summary = abortMsg,
                                    t0Ms = 0L,
                                    t1Ms = 0L,
                                    t2Ms = 0L,
                                    t3Ms = 0L,
                                    t4Ms = 0L,
                                    t5Ms = 0L,
                                    costUsd = 0.0,
                                    succeeded = false,
                                )
                                consecutiveNoOpCount = 0
                                reflectionHint = "$abortMsg Inspect the new screen before acting."
                                continue
                            }

                            // Safe to run step 2 after snapping & safety verification against midBatchScreen!
                            val snappedSecond = snapActionToLiveTree(batchSecondAction, midBatchScreen)
                            val secondDecision = safetyGate.evaluate(
                                action = snappedSecond,
                                snapshot = midBatchScreen,
                                mode = mode,
                                userCommand = goal,
                                allowOwnPackage = effectiveAllowOwn,
                            )
                            when (secondDecision) {
                                is SafetyDecision.PauseSecure -> {
                                    driver.clearOverlays()
                                    clearGoalAndSetState(AgentState.SecurePaused(secondDecision.packageName, secondDecision.reason))
                                    return
                                }
                                is SafetyDecision.RequireConfirm -> {
                                    val midDigest = structuralUiSettle.structuralDigest(midBatchScreen)
                                    val secNode = resolveNodeForAction(snappedSecond, midBatchScreen)
                                    pendingConfirmContext.set(
                                        PendingConfirmContext(
                                            request = secondDecision.request,
                                            command = goal,
                                            routeBadge = "$routeBadge·BATCH",
                                            t0Ms = t0Ms,
                                            t1Ms = t1Ms,
                                            t2Ms = t2Ms,
                                            t3Ms = t3Ms,
                                            costUsd = 0.0,
                                            generation = gen,
                                            isMultiStep = true,
                                            goal = goal,
                                            stepIndex = stepIndex,
                                            maxSteps = maxSteps,
                                            goalHistory = goalHistory.toList(),
                                            allowOwnPackage = allowOwnPackage,
                                            modeOverride = modeOverride,
                                            goalStartedMs = goalStartedMs,
                                            pausedAtMs = clockMs(),
                                            beforeDigest = midDigest,
                                            packageName = midBatchScreen.packageName,
                                            targetKey = resolveTargetKey(snappedSecond, secNode),
                                            targetLabel = resolveTargetLabel(snappedSecond, secNode),
                                            consecutiveNoOpCount = consecutiveNoOpCount,
                                            visitedStateActions = visitedStateActions.toSet(),
                                        ),
                                    )
                                    _snapshot.update {
                                        it.copy(
                                            activeGoal = goal,
                                            currentStepIndex = stepIndex,
                                            maxSteps = maxSteps,
                                            state = AgentState.AwaitingConfirm(secondDecision.request),
                                        )
                                    }
                                    driver.speakFeedback("${secondDecision.request.summaryTitle}. Please confirm.")
                                    return
                                }
                                is SafetyDecision.Block -> {
                                    goalHistory.add("Step $stepIndex.2: Blocked (${secondDecision.reason})")
                                    reflectionHint = secondDecision.reason
                                    continue
                                }
                                is SafetyDecision.Allow -> {
                                    val midDigest = structuralUiSettle.structuralDigest(midBatchScreen)
                                    val secNode = resolveNodeForAction(snappedSecond, midBatchScreen)
                                    val secLabel = resolveTargetLabel(snappedSecond, secNode)
                                    val secKey = resolveTargetKey(snappedSecond, secNode)
                                    val secSig = actionSignature(snappedSecond)
                                    val secMutCategory = MutatingActionIdempotencyLock.classifyMutatingAction(snappedSecond, secLabel)
                                    val secLockDecision = if (secMutCategory != null) {
                                        idempotencyLock.checkExecution(
                                            packageName = midBatchScreen.packageName,
                                            targetUidOrLabel = secKey,
                                            actionSignature = secSig,
                                            currentDigest = midDigest,
                                            nowMs = clockMs(),
                                        )
                                    } else {
                                        IdempotencyDecision.Allow
                                    }
                                    if (secLockDecision is IdempotencyDecision.Blocked) {
                                        if (!secLockDecision.uiUnchanged) {
                                            idempotencyLock.releaseOnExplicitConfirm(midBatchScreen.packageName, secKey, secSig)
                                        } else {
                                            reflectionHint = secLockDecision.reason
                                            continue
                                        }
                                    }

                                    val t4bStart = clockMs()
                                    val secondResult = try {
                                        driver.executeAction(snappedSecond)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (t: Throwable) {
                                        if (gen == generationCounter.get()) {
                                            recoverFromError(
                                                command = goal,
                                                routeBadge = "$routeBadge·BATCH",
                                                throwable = t,
                                            )
                                        }
                                        return
                                    }
                                    val t4bMs = if (secondResult.dispatchMs > 0L) secondResult.dispatchMs else (clockMs() - t4bStart).coerceAtLeast(0L)
                                    if (gen != generationCounter.get()) return
                                    if (secondResult.interruptedByUser) {
                                        hardStop("Interrupted by user touch")
                                        return
                                    }
                                    if (secMutCategory != null && secondResult.succeeded) {
                                        idempotencyLock.recordAccepted(
                                            packageName = midBatchScreen.packageName,
                                            targetUidOrLabel = secKey,
                                            actionSignature = secSig,
                                            preActionDigest = midDigest,
                                            category = secMutCategory,
                                            nowMs = clockMs(),
                                        )
                                    }
                                    try {
                                        driver.waitForUiSettle(snappedSecond)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Throwable) {
                                    }
                                    if (gen != generationCounter.get()) return

                                    val secSummary = snappedSecond.intentReason.ifBlank { secondResult.message }
                                    val secStatus = if (secondResult.succeeded) "ok" else "failed: ${secondResult.message}"
                                    goalHistory.add("Step $stepIndex.2: $secSummary ($secStatus)")
                                    infoPool.recordStep(stepIndex, secSummary, secStatus, midBatchScreen.packageName)
                                    recordStepAndMetrics(
                                        command = goal,
                                        routeBadge = "$routeBadge·BATCH",
                                        summary = secSummary,
                                        t0Ms = 0L,
                                        t1Ms = 0L,
                                        t2Ms = 0L,
                                        t3Ms = 0L,
                                        t4Ms = t4bMs,
                                        t5Ms = 0L,
                                        costUsd = 0.0,
                                        succeeded = secondResult.succeeded,
                                    )
                                    batchSecondExecuted = true
                                    batchSecondSucceeded = secondResult.succeeded
                                    lastToolName = toolNameForAction(snappedSecond)
                                    lastActionError = if (secondResult.succeeded) "" else secondResult.message
                                }
                            }
                        }
                    }

                    // Post-action structural settle check + 1350ms stale re-observe.
                    val (afterScreen, afterDigest) = observePostActionWithStaleReobserve(beforeDigest, gen)
                    if (gen != generationCounter.get()) return

                    val repeatedStateAction = !visitedStateActions.add(beforeDigest to sig)
                    val isNoOp = afterDigest != null && afterDigest == beforeDigest
                    val stepSucceeded = result.succeeded && (!batchSecondExecuted || batchSecondSucceeded)

                    if (!stepSucceeded || isNoOp || repeatedStateAction) {
                        val errorContext = if (!stepSucceeded) {
                            "${lastActionError.ifBlank { "failed" }}:${afterDigest.orEmpty().take(12)}"
                        } else {
                            "noop:${afterDigest.orEmpty().take(12)}"
                        }
                        val advice = failureStreakBreaker.recordOutcome(
                            toolName = lastToolName,
                            errorOrScreenDigest = errorContext,
                            succeeded = false,
                        )
                        if (advice.forceSwitch) {
                            failureStreakDirective = advice.promptDirective
                        }
                        if (advice.escalateToFrontierVlm) {
                            escalatedModelId = resolveEscalatedModel(
                                currentModelId = escalatedModelId ?: _snapshot.value.activeModelId,
                                streakCount = advice.streakCount,
                            )
                            explicitVisionRequested = true
                        }

                        if (isNoOp || repeatedStateAction) {
                            consecutiveNoOpCount++
                            if (consecutiveNoOpCount >= MAX_CONSECUTIVE_NO_OPS) {
                                driver.speakFeedback(STUCK_LOOP_MESSAGE)
                                clearGoalAndSetState(AgentState.Listening(STUCK_LOOP_MESSAGE, isMicActive = false))
                                return
                            }
                            val baseHint = buildNoOpReflectionHint(stepIndex, stepSummary, stepSucceeded)
                            reflectionHint = if (advice.forceSwitch) {
                                "$baseHint ${advice.promptDirective}"
                            } else {
                                baseHint
                            }
                        } else {
                            // Action failed but screen changed slightly; inject directive if streak triggered.
                            reflectionHint = if (advice.forceSwitch) advice.promptDirective else "Step $stepIndex failed: $lastActionError"
                        }
                    } else if (afterScreen != null) {
                        consecutiveNoOpCount = 0
                        reflectionHint = null
                        failureStreakDirective = null
                        escalatedModelId = null
                        explicitVisionRequested = false
                        failureStreakBreaker.recordOutcome(lastToolName, "", succeeded = true)
                    }
                }
            }
        }

        // Loop hit MAX_AUTONOMOUS_STEPS without a terminal finish_task/ask_user/speak_only.
        if (gen == generationCounter.get()) {
            val wrapUp = "Reached the $maxSteps-step limit for this task."
            driver.speakFeedback(wrapUp)
            clearGoalAndSetState(AgentState.Listening(wrapUp, isMicActive = false))
        }
    }

    private suspend fun observePostActionWithStaleReobserve(
        beforeDigest: String,
        gen: Long,
    ): Pair<ScreenSnapshot?, String?> {
        var afterScreen = captureLightweightOrNull()
        if (gen != generationCounter.get()) return null to null
        var afterDigest = afterScreen?.let { structuralUiSettle.structuralDigest(it) }

        if (afterScreen != null && afterDigest == beforeDigest && staleReobserveDelayMs > 0L) {
            delay(staleReobserveDelayMs)
            if (gen != generationCounter.get()) return null to null
            val reobserved = captureLightweightOrNull()
            if (reobserved != null) {
                afterScreen = reobserved
                afterDigest = structuralUiSettle.structuralDigest(reobserved)
            }
        }
        return afterScreen to afterDigest
    }

    private suspend fun captureLightweightOrNull(): ScreenSnapshot? = try {
        driver.captureSnapshot(includeScreenshot = false)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    private fun snapActionToLiveTree(action: UiAction, snapshot: ScreenSnapshot): UiAction {
        if (snapshot.nodes.isEmpty()) return action
        return when (action) {
            is UiAction.Tap -> {
                // Never snap a point away from an overlay exclusion zone (preserve SafetyGate self-click check).
                if (snapshot.overlayExclusionBounds.any { it.contains(action.x, action.y) }) {
                    return action
                }
                if (action.nodeId != null) {
                    val exactNode = snapshot.nodes.firstOrNull { it.id == action.nodeId }
                    if (exactNode != null) {
                        return action.copy(
                            x = exactNode.bounds.centerX,
                            y = exactNode.bounds.centerY,
                            label = action.label.ifBlank { exactNode.displayLabel },
                        )
                    }
                }
                val (nx, ny) = AccessibilityTraversalGuard.toNormalizedPoint(
                    x = action.x,
                    y = action.y,
                    screenWidth = snapshot.screenWidth,
                    screenHeight = snapshot.screenHeight,
                )
                val resolved = targetResolver.resolve(
                    snapshot = snapshot,
                    spec = TargetSpec(
                        nodeId = action.nodeId,
                        label = action.label.ifBlank { null },
                        normX = nx,
                        normY = ny,
                    ),
                )
                if (resolved != null) {
                    action.copy(
                        x = resolved.pixelCenterX,
                        y = resolved.pixelCenterY,
                        nodeId = resolved.node.id,
                        label = action.label.ifBlank { resolved.node.displayLabel },
                    )
                } else {
                    action
                }
            }

            is UiAction.ClickNode -> {
                if (snapshot.nodes.any { it.id == action.nodeId }) {
                    return action
                }
                val resolved = if (action.label.isNotBlank()) {
                    targetResolver.resolve(snapshot, TargetSpec(label = action.label))
                } else {
                    null
                }
                if (resolved != null) {
                    action.copy(
                        nodeId = resolved.node.id,
                        label = action.label.ifBlank { resolved.node.displayLabel },
                    )
                } else {
                    action
                }
            }

            is UiAction.TypeText -> {
                if (action.targetNodeId != null && snapshot.nodes.none { it.id == action.targetNodeId }) {
                    val focusedEditable = snapshot.nodes.firstOrNull { it.editable && it.focused }
                        ?: snapshot.nodes.firstOrNull { it.editable }
                    if (focusedEditable != null) {
                        action.copy(targetNodeId = focusedEditable.id)
                    } else {
                        action
                    }
                } else {
                    action
                }
            }

            else -> action
        }
    }

    private fun resolveExpectedBatchTargetUid(
        firstAction: UiAction,
        secondAction: UiAction,
        beforeScreen: ScreenSnapshot,
    ): String? {
        val fromSecond = when (secondAction) {
            is UiAction.TypeText -> secondAction.targetNodeId?.let { id ->
                beforeScreen.nodes.firstOrNull { it.id == id }?.uid?.takeIf { it.isNotBlank() }
            }
            is UiAction.Tap -> secondAction.nodeId?.let { id ->
                beforeScreen.nodes.firstOrNull { it.id == id }?.uid?.takeIf { it.isNotBlank() }
            }
            is UiAction.ClickNode -> beforeScreen.nodes.firstOrNull { it.id == secondAction.nodeId }
                ?.uid?.takeIf { it.isNotBlank() }
            is UiAction.ScrollNode -> beforeScreen.nodes.firstOrNull { it.id == secondAction.nodeId }
                ?.uid?.takeIf { it.isNotBlank() }
            else -> null
        }
        if (fromSecond != null) return fromSecond

        // For Tap/ClickNode + TypeText without explicit targetNodeId, expect the tapped input node UID to persist.
        if (secondAction is UiAction.TypeText) {
            val firstNodeId = when (firstAction) {
                is UiAction.Tap -> firstAction.nodeId
                is UiAction.ClickNode -> firstAction.nodeId
                else -> null
            }
            if (firstNodeId != null) {
                return beforeScreen.nodes.firstOrNull { it.id == firstNodeId }?.uid?.takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun resolveNodeForAction(action: UiAction, snapshot: ScreenSnapshot): UiNode? = when (action) {
        is UiAction.Tap -> action.nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
            ?: snapshot.nodes.firstOrNull { it.bounds.contains(action.x, action.y) }
        is UiAction.ClickNode -> snapshot.nodes.firstOrNull { it.id == action.nodeId }
        is UiAction.ScrollNode -> snapshot.nodes.firstOrNull { it.id == action.nodeId }
        is UiAction.TypeText -> action.targetNodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
        else -> null
    }

    private fun resolveTargetLabel(action: UiAction, node: UiNode?): String = when (action) {
        is UiAction.Tap -> action.label.ifBlank { node?.displayLabel.orEmpty() }
        is UiAction.ClickNode -> action.label.ifBlank { node?.displayLabel.orEmpty() }
        is UiAction.TypeText -> action.text.ifBlank { node?.displayLabel.orEmpty() }
        else -> node?.displayLabel.orEmpty()
    }

    private fun resolveTargetKey(action: UiAction, node: UiNode?): String {
        val uid = node?.uid?.takeIf { it.isNotBlank() }
        if (uid != null) return uid
        val label = resolveTargetLabel(action, node)
        if (label.isNotBlank()) return label
        return actionSignature(action)
    }

    private fun resolveEscalatedModel(currentModelId: String, streakCount: Int): String = when {
        currentModelId == OpenCodeGoModels.DEFAULT_VISION_MODEL && streakCount < 3 ->
            OpenCodeGoModels.QWEN_VISION_MODEL
        else -> OpenCodeGoModels.GPT_VISION_MODEL
    }

    private fun toolNameForAction(action: UiAction): String = when (action) {
        is UiAction.Tap -> "tap"
        is UiAction.ClickNode -> "click_node"
        is UiAction.LongPress -> "long_press"
        is UiAction.Swipe -> "swipe"
        is UiAction.Scroll -> "scroll"
        is UiAction.ScrollNode -> "scroll_node"
        is UiAction.TypeText -> "type_text"
        is UiAction.HideKeyboard -> "hide_keyboard"
        is UiAction.RefreshWebView -> "refresh_webview"
        is UiAction.Remember -> "remember"
        is UiAction.OpenApp -> "open_app"
        is UiAction.GoBack -> "go_back"
        is UiAction.GoHome -> "go_home"
        is UiAction.GuideHighlight -> "guide_highlight"
        is UiAction.Wait -> "wait"
        is UiAction.AskUser -> "ask_user"
        is UiAction.FinishTask -> "finish_task"
        is UiAction.SpeakOnly -> "speak_only"
        is UiAction.Stop -> "stop"
    }

    private fun isImmediateStopCommand(trimmed: String): Boolean {
        val normalizedStop = trimmed
            .lowercase(Locale.ROOT)
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .trim()
        return normalizedStop in IMMEDIATE_STOP_WORDS
    }

    private fun handleDryRunDecision(
        decision: SafetyDecision,
        effectiveAction: UiAction,
        screen: ScreenSnapshot,
        matchedBounds: UiRect?,
        command: String,
        routeBadge: String,
        t0Ms: Long,
        t1Ms: Long,
        t2Ms: Long,
        t3Ms: Long,
        costUsd: Double,
    ) {
        when (decision) {
            is SafetyDecision.PauseSecure -> {
                driver.clearOverlays()
                clearGoalAndSetState(AgentState.SecurePaused(decision.packageName, decision.reason))
            }

            is SafetyDecision.Block -> {
                driver.speakFeedback(decision.reason)
                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·BLOCKED",
                    summary = decision.reason,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = 0L,
                    costUsd = costUsd,
                    succeeded = false,
                )
                clearGoalAndSetState(AgentState.Listening(decision.reason, isMicActive = false))
            }

            is SafetyDecision.Allow,
            is SafetyDecision.RequireConfirm,
            -> {
                val previewBounds = resolvePreviewBounds(effectiveAction, screen, matchedBounds)
                val previewLabel = "[DRY RUN] ${effectiveAction.intentReason}"
                driver.showDryRunPreview(previewBounds, previewLabel)
                val t5Start = clockMs()
                driver.speakFeedback("Dry run: ${effectiveAction.intentReason}")
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·DRY_RUN",
                    summary = previewLabel,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = true,
                )
                clearGoalAndSetState(AgentState.Listening(previewLabel, isMicActive = false))
            }
        }
    }

    private suspend fun dispatchSingleStepAllowedAction(
        action: UiAction,
        command: String,
        routeBadge: String,
        spokenReply: String,
        t0Ms: Long,
        t1Ms: Long,
        t2Ms: Long,
        t3Ms: Long,
        costUsd: Double,
        gen: Long,
    ) {
        when (action) {
            is UiAction.Stop -> {
                hardStop(action.reason)
            }

            is UiAction.GuideHighlight -> {
                driver.showGuideHighlight(action.bounds, action.label, action.spokenHint)
                val t5Start = clockMs()
                driver.speakFeedback(action.spokenHint)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordHistory("$command -> Guide: ${action.label}")
                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·GUIDE",
                    summary = action.label,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = true,
                )
                clearGoalAndSetState(AgentState.Guiding(action.label, action.bounds, action.spokenHint))
            }

            is UiAction.SpeakOnly -> {
                val t5Start = clockMs()
                driver.speakFeedback(action.message)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordHistory("$command -> ${action.message}")
                recordStepAndMetrics(
                    command = command,
                    routeBadge = routeBadge,
                    summary = action.message,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = true,
                )
                clearGoalAndSetState(AgentState.Listening(action.message, isMicActive = false))
            }

            is UiAction.FinishTask -> {
                val t5Start = clockMs()
                driver.speakFeedback(action.summary)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordHistory("$command -> Done: ${action.summary}")
                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·DONE",
                    summary = action.summary,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = true,
                )
                clearGoalAndSetState(AgentState.Listening(action.summary, isMicActive = false))
            }

            is UiAction.AskUser -> {
                val t5Start = clockMs()
                driver.speakFeedback(action.question)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordHistory("$command -> Asked: ${action.question}")
                recordStepAndMetrics(
                    command = command,
                    routeBadge = "$routeBadge·ASK",
                    summary = action.question,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = true,
                )
                clearGoalAndSetState(AgentState.Listening(action.question, isMicActive = false))
            }

            else -> {
                if (gen != generationCounter.get()) return
                val stepNum = _snapshot.value.steps.size + 1
                _snapshot.update {
                    it.copy(state = AgentState.Acting(action.intentReason, stepNum, gen, maxSteps = 1))
                }

                // T4: Dispatch to device driver.
                val t4Start = clockMs()
                val result = try {
                    driver.executeAction(action)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (gen == generationCounter.get()) {
                        recoverFromError(
                            command = command,
                            routeBadge = routeBadge,
                            throwable = t,
                            t0Ms = t0Ms,
                            t1Ms = t1Ms,
                            t2Ms = t2Ms,
                            t3Ms = t3Ms,
                            costUsd = costUsd,
                        )
                    }
                    return
                }
                val t4Ms = if (result.dispatchMs > 0L) result.dispatchMs else (clockMs() - t4Start).coerceAtLeast(0L)

                if (gen != generationCounter.get()) return
                if (result.interruptedByUser) {
                    hardStop("Interrupted by user touch")
                    return
                }

                // T5: Spoken & visual feedback.
                val t5Start = clockMs()
                val feedback = spokenReply.ifBlank { result.message }.ifBlank { action.intentReason }
                driver.speakFeedback(feedback)
                val t5Ms = (clockMs() - t5Start).coerceAtLeast(0L)

                recordHistory("$command -> ${action.intentReason} (${if (result.succeeded) "ok" else "failed"})")
                recordStepAndMetrics(
                    command = command,
                    routeBadge = routeBadge,
                    summary = feedback,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = t4Ms,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = result.succeeded,
                )
                clearGoalAndSetState(AgentState.Listening(feedback, isMicActive = false))
            }
        }
    }

    private fun clearGoalAndSetState(newState: AgentState) {
        _snapshot.update {
            it.copy(
                activeGoal = null,
                currentStepIndex = 0,
                maxSteps = 0,
                state = newState,
            )
        }
    }

    private fun buildNoOpReflectionHint(stepIndex: Int, intentReason: String, succeeded: Boolean): String {
        val prefix = if (succeeded) {
            "Step $stepIndex ($intentReason) produced no visible UI change."
        } else {
            "Step $stepIndex ($intentReason) failed and produced no visible UI change."
        }
        return "$prefix Do not repeat the same action; try another element, coordinates, scroll, or finish_task if already done."
    }

    private fun actionSignature(action: UiAction): String = when (action) {
        is UiAction.Tap -> "tap:${action.nodeId ?: "${action.x / 24},${action.y / 24}"}"
        is UiAction.ClickNode -> "click_node:${action.nodeId}"
        is UiAction.LongPress -> "long_press:${action.x / 24},${action.y / 24}"
        is UiAction.Swipe -> "swipe:${action.startX / 32},${action.startY / 32}->${action.endX / 32},${action.endY / 32}"
        is UiAction.Scroll -> "scroll:${action.direction.name}"
        is UiAction.ScrollNode -> "scroll_node:${action.nodeId}:${action.direction.name}"
        is UiAction.TypeText -> "type:${action.targetNodeId}:${action.text}"
        is UiAction.HideKeyboard -> "hide_keyboard"
        is UiAction.RefreshWebView -> "refresh_webview"
        is UiAction.Remember -> "remember:${action.note.take(32)}"
        is UiAction.OpenApp -> "open:${action.appName.lowercase(Locale.ROOT)}:${action.deepLinkUri.orEmpty()}"
        is UiAction.GoBack -> "back"
        is UiAction.GoHome -> "home"
        is UiAction.Wait -> "wait"
        is UiAction.GuideHighlight -> "guide:${action.label}"
        is UiAction.AskUser -> "ask:${action.question}"
        is UiAction.FinishTask -> "finish:${action.summary}"
        is UiAction.SpeakOnly -> "speak:${action.message}"
        is UiAction.Stop -> "stop"
    }

    private fun toGuideHighlightIfPointTarget(
        action: UiAction,
        snapshot: ScreenSnapshot,
        matchedBounds: UiRect?,
    ): UiAction = when (action) {
        is UiAction.Tap -> {
            val bounds = matchedBounds
                ?: action.nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id }?.bounds }
                ?: UiRect(
                    left = (action.x - 48).coerceAtLeast(0),
                    top = (action.y - 48).coerceAtLeast(0),
                    right = (action.x + 48).coerceAtMost(snapshot.screenWidth.coerceAtLeast(action.x + 48)),
                    bottom = (action.y + 48).coerceAtMost(snapshot.screenHeight.coerceAtLeast(action.y + 48)),
                )
            val label = action.label.ifBlank { "here" }
            UiAction.GuideHighlight(
                bounds = bounds,
                label = "Tap $label",
                spokenHint = "Tap $label here.",
                intentReason = "Highlight $label",
            )
        }
        is UiAction.ClickNode -> {
            val node = snapshot.nodes.firstOrNull { it.id == action.nodeId }
            val bounds = matchedBounds ?: node?.bounds ?: UiRect(100, 300, 500, 420)
            val label = action.label.ifBlank { node?.displayLabel.orEmpty().ifBlank { "here" } }
            UiAction.GuideHighlight(
                bounds = bounds,
                label = "Tap $label",
                spokenHint = "Tap $label here.",
                intentReason = "Highlight $label",
            )
        }
        else -> action
    }

    private fun resolvePreviewBounds(
        action: UiAction,
        snapshot: ScreenSnapshot,
        matchedBounds: UiRect?,
    ): UiRect {
        if (matchedBounds != null) return matchedBounds
        return when (action) {
            is UiAction.GuideHighlight -> action.bounds
            is UiAction.Tap -> {
                action.nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id }?.bounds }
                    ?: UiRect(
                        left = (action.x - 48).coerceAtLeast(0),
                        top = (action.y - 48).coerceAtLeast(0),
                        right = (action.x + 48).coerceAtMost(snapshot.screenWidth.coerceAtLeast(action.x + 48)),
                        bottom = (action.y + 48).coerceAtMost(snapshot.screenHeight.coerceAtLeast(action.y + 48)),
                    )
            }
            is UiAction.ClickNode -> {
                snapshot.nodes.firstOrNull { it.id == action.nodeId }?.bounds
                    ?: UiRect(100, 300, 500, 420)
            }
            is UiAction.LongPress -> UiRect(
                left = (action.x - 48).coerceAtLeast(0),
                top = (action.y - 48).coerceAtLeast(0),
                right = (action.x + 48).coerceAtMost(snapshot.screenWidth.coerceAtLeast(action.x + 48)),
                bottom = (action.y + 48).coerceAtMost(snapshot.screenHeight.coerceAtLeast(action.y + 48)),
            )
            else -> {
                val w = snapshot.screenWidth.coerceAtLeast(100)
                val h = snapshot.screenHeight.coerceAtLeast(100)
                UiRect(w / 6, h / 3, w * 5 / 6, h * 2 / 3)
            }
        }
    }

    private fun recordStepAndMetrics(
        command: String,
        routeBadge: String,
        summary: String,
        t0Ms: Long,
        t1Ms: Long,
        t2Ms: Long,
        t3Ms: Long,
        t4Ms: Long,
        t5Ms: Long,
        costUsd: Double,
        succeeded: Boolean,
    ) {
        val now = clockMs()
        val metrics = SixClockMetrics(
            command = command,
            route = routeBadge,
            t0ObserveMs = t0Ms,
            t1TransportMs = t1Ms,
            t2InferenceMs = t2Ms,
            t3SafetyMs = t3Ms,
            t4DispatchMs = t4Ms,
            t5FeedbackMs = t5Ms,
            estimatedCostUsd = costUsd,
            recordedAtEpochMs = now,
        )
        val entry = StepLogEntry(
            id = stepIdCounter.incrementAndGet(),
            timestampMs = now,
            summary = summary,
            routeBadge = routeBadge,
            latencyMs = metrics.totalMs,
            estimatedCostUsd = costUsd,
            succeeded = succeeded,
        )

        totalSessionCostUsd += costUsd
        completedStepsCount += 1
        val hourlyEstimate = if (completedStepsCount > 0) {
            (totalSessionCostUsd / completedStepsCount) * ESTIMATED_STEPS_PER_HOUR
        } else {
            0.0
        }

        _snapshot.update { current ->
            val updatedSteps = (current.steps + entry).takeLast(MAX_STEP_LOG_ENTRIES)
            current.copy(
                steps = updatedSteps,
                lastMetrics = metrics,
                estimatedHourlyCostUsd = hourlyEstimate,
            )
        }
    }

    private fun recoverFromError(
        command: String,
        routeBadge: String,
        throwable: Throwable,
        t0Ms: Long = 0L,
        t1Ms: Long = 0L,
        t2Ms: Long = 0L,
        t3Ms: Long = 0L,
        costUsd: Double = 0.0,
    ) {
        val detail = throwable.message?.takeIf { it.isNotBlank() }
            ?: throwable::class.java.simpleName.ifBlank { "unknown error" }
        val message = "Recovered from error: $detail"
        runCatching { driver.clearOverlays() }
        recordStepAndMetrics(
            command = command,
            routeBadge = "$routeBadge·ERROR",
            summary = message,
            t0Ms = t0Ms,
            t1Ms = t1Ms,
            t2Ms = t2Ms,
            t3Ms = t3Ms,
            t4Ms = 0L,
            t5Ms = 0L,
            costUsd = costUsd,
            succeeded = false,
        )
        clearGoalAndSetState(AgentState.Listening(message, isMicActive = false))
    }

    private fun recordHistory(item: String) {
        recentHistory.addLast(item)
        while (recentHistory.size > MAX_HISTORY_ENTRIES) {
            recentHistory.removeFirst()
        }
    }

    private data class PendingAskUserMeta(
        val goalHistory: List<String>,
        val allowOwnPackage: Boolean,
        val modeOverride: ExecutionMode?,
        val goalStartedMs: Long,
        val pausedAtMs: Long,
        val maxSteps: Int,
    )

    private data class PendingConfirmContext(
        val request: ConfirmRequest,
        val command: String,
        val routeBadge: String,
        val t0Ms: Long,
        val t1Ms: Long,
        val t2Ms: Long,
        val t3Ms: Long,
        val costUsd: Double,
        val generation: Long,
        val isMultiStep: Boolean,
        val goal: String,
        val stepIndex: Int,
        val maxSteps: Int,
        val goalHistory: List<String>,
        val allowOwnPackage: Boolean,
        val modeOverride: ExecutionMode?,
        val goalStartedMs: Long,
        val pausedAtMs: Long,
        val beforeDigest: String?,
        val packageName: String,
        val targetKey: String,
        val targetLabel: String,
        val consecutiveNoOpCount: Int,
        val visitedStateActions: Set<Pair<String, String>>,
    )

    companion object {
        const val MAX_AUTONOMOUS_STEPS = 20
        const val MAX_STEPS = MAX_AUTONOMOUS_STEPS
        const val MAX_GOAL_WALL_MS = 60_000L
        const val STALE_REOBSERVE_DELAY_MS = 1_350L
        private const val MAX_CONSECUTIVE_NO_OPS = 3
        private const val MAX_SELF_CLICK_RETRIES = 2
        private const val MAX_CATALOG_APPS = 30
        private const val OWN_PACKAGE_NAME = "com.skydive.mobile"
        private const val SELF_CLICK_REFLECTION_HINT =
            "Blocked self-click on AERO app (com.skydive.mobile). NEVER tap AERO's own UI; " +
                "call open_app(app_name=...) or go_home() to open the requested app!"
        private const val MIN_WAIT_MS = 300L
        private const val MAX_WAIT_MS = 4000L
        private const val MAX_STEP_LOG_ENTRIES = 50
        private const val MAX_HISTORY_ENTRIES = 6
        private const val ESTIMATED_STEPS_PER_HOUR = 60.0
        private const val STUCK_LOOP_MESSAGE = "I couldn't make further progress on that screen."
        private val TRAILING_PUNCTUATION_REGEX = Regex("[.!?]+$")
        private val IMMEDIATE_STOP_WORDS = setOf("stop", "cancel", "halt", "abort", "stop now", "emergency stop")

        /**
         * Determines whether the current accessibility tree has a visual blind spot that warrants
         * on-demand screenshot capture (tree-first default saves vision calls on labeled screens).
         */
        fun detectVisualBlindSpot(
            snapshot: ScreenSnapshot,
            failureStreak: Int = 0,
            explicitVisionRequested: Boolean = false,
        ): String? {
            if (explicitVisionRequested) return "explicit_escalation"
            if (failureStreak >= FailureStreakBreaker.DEFAULT_THRESHOLD) return "failure_streak"
            val interactiveCount = snapshot.nodes.count {
                it.clickable || it.editable || it.scrollable || it.checkable
            }
            if (interactiveCount == 0) return "zero_interactive"
            if (snapshot.nodes.isNotEmpty() && interactiveCount < 2) return "canvas_flutter_webview_sparse"
            val unlabeledClickableCount = snapshot.nodes.count {
                it.clickable && it.text.isBlank() && it.contentDesc.isBlank() && it.hint.isBlank()
            }
            if (unlabeledClickableCount >= 3) return "unlabeled_controls"
            return null
        }
    }
}
