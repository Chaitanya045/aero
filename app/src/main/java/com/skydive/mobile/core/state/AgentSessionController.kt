package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenFingerprint
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.SixClockMetrics
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.router.LocalCommandRouter
import com.skydive.mobile.core.router.LocalRouteMatch
import com.skydive.mobile.core.router.SafetyDecision
import com.skydive.mobile.core.router.SafetyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * Tier-1 autonomous multi-step agent loop with reflection & stuck-loop guards,
 * structural safety gates, confirmation-resume continuation, Dry-Run/Guide/Act execution,
 * Hard Stop, and Six-Clock telemetry.
 */
class AgentSessionController(
    private val driver: DeviceDriver,
    private val cloudPlanner: CloudPlanner,
    private val router: LocalCommandRouter = LocalCommandRouter(),
    private val safetyGate: SafetyGate = SafetyGate(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isOwnPackageAllowed: () -> Boolean = { false },
) {
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val pipelineMutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val stepIdCounter = AtomicLong(0L)

    @Volatile
    private var activeJob: Job? = null

    private val pendingConfirmContext = AtomicReference<PendingConfirmContext?>(null)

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
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext.set(null)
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
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext.set(null)
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.Idle)
    }

    fun hardStop(reason: String = "Stopped by user") {
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext.set(null)
        driver.abortAllGestures()
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.UserOverride(reason))
    }

    fun handleSecureScreen(packageName: String, reason: String) {
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext.set(null)
        driver.clearOverlays()
        clearGoalAndSetState(AgentState.SecurePaused(packageName, reason))
    }

    fun cancelPendingConfirm() {
        pendingConfirmContext.set(null)
        driver.clearOverlays()
        driver.speakFeedback("Cancelled.")
        clearGoalAndSetState(AgentState.Listening("Action cancelled", isMicActive = false))
    }

    /**
     * Submits a natural-language command through the serialized pipeline:
     * Step 0 Observe -> Secure Guard -> Tier-0 Single-Step Local Fast-Path (<20ms, $0)
     * OR Tier-1 Autonomous Multi-Step Goal Loop (Observe -> Plan -> Safety Gate -> Act -> Settle -> Reflect).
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

        // Immediate out-of-band hard stop bypasses queue and snapshot latency.
        val normalizedStop = trimmed
            .lowercase(Locale.ROOT)
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .trim()
        if (normalizedStop in IMMEDIATE_STOP_WORDS) {
            hardStop("User said '$trimmed'")
            return Job().apply { complete() }
        }

        generationCounter.incrementAndGet()
        activeJob?.cancel()
        val job = scope.launch {
            pipelineMutex.withLock {
                processUserCommandLocked(trimmed, allowOwnPackage, modeOverride)
            }
        }
        activeJob = job
        return job
    }

    /**
     * Executes the exact pending confirmation action after passing the Dual Verifier scope check.
     * If paused mid-goal in a multi-step loop, settles UI and resumes the loop from stepIndex + 1.
     */
    fun approvePendingConfirm(overrideAction: UiAction? = null): Job {
        // Atomically claim pending confirmation to prevent double-approval races.
        val ctx = pendingConfirmContext.getAndSet(null) ?: return Job().apply { complete() }
        activeJob?.cancel()
        val job = scope.launch {
            pipelineMutex.withLock {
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

                // Shift goalStartedMs forward by paused time so reading the card never eats the 60s budget.
                val pausedDurationMs = (clockMs() - ctx.pausedAtMs).coerceAtLeast(0L)
                val adjustedGoalStartedMs = ctx.goalStartedMs + pausedDurationMs

                val gen = generationCounter.incrementAndGet()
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

                // Multi-step continuation: inspect settled screen and resume from stepIndex + 1.
                val updatedHistory = ctx.goalHistory.toMutableList()
                updatedHistory.add(
                    "Step ${ctx.stepIndex}: ${actualAction.intentReason} (confirmed, ${if (result.succeeded) "ok" else "failed"})",
                )

                var nextNoOpCount = ctx.consecutiveNoOpCount
                var nextReflectionHint: String? = null
                val visitedStateActions = ctx.visitedStateActions.toMutableSet()
                val sig = actionSignature(actualAction)
                if (ctx.beforeFingerprint != null) {
                    visitedStateActions.add(ctx.beforeFingerprint to sig)
                    val afterScreen = try {
                        driver.captureSnapshot(includeScreenshot = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (gen != generationCounter.get()) return@withLock
                    if (afterScreen != null && afterScreen.fingerprint() == ctx.beforeFingerprint) {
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
        activeJob = job
        return job
    }

    private suspend fun processUserCommandLocked(
        command: String,
        allowOwnPackage: Boolean,
        modeOverride: ExecutionMode?,
    ) {
        val gen = generationCounter.incrementAndGet()
        pendingConfirmContext.set(null)
        driver.clearOverlays()
        val mode = modeOverride ?: _snapshot.value.mode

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

        // Tier 1: Autonomous Multi-Step Goal Loop.
        runMultiStepGoalLoop(
            goal = command,
            mode = mode,
            modeOverride = modeOverride,
            allowOwnPackage = allowOwnPackage,
            gen = gen,
            startStepIndex = 1,
            maxSteps = MAX_STEPS,
            goalStartedMs = clockMs(),
            goalHistory = mutableListOf(),
            initialNoOpCount = 0,
            initialReflectionHint = null,
            visitedStateActions = mutableSetOf(),
        )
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
                        beforeFingerprint = screen.fingerprint(),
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
        visitedStateActions: MutableSet<Pair<ScreenFingerprint, String>>,
    ) {
        var consecutiveNoOpCount = initialNoOpCount
        var selfClickRetryCount = 0
        var reflectionHint: String? = initialReflectionHint

        for (stepIndex in startStepIndex..maxSteps) {
            if (gen != generationCounter.get()) return

            // Wall-clock safety budget guard.
            if (stepIndex > 1 && (clockMs() - goalStartedMs) >= MAX_GOAL_WALL_MS) {
                val timeoutMsg = "Reached the time limit for this task."
                driver.speakFeedback(timeoutMsg)
                clearGoalAndSetState(AgentState.Listening(timeoutMsg, isMicActive = false))
                return
            }

            val activeModel = _snapshot.value.activeModelId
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

            // Observe screen with screenshot for multimodal Set-of-Mark vision planning.
            val t0Start = clockMs()
            val screen = try {
                driver.captureSnapshot(includeScreenshot = true)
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
            val t0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
            if (gen != generationCounter.get()) return

            // Re-verify secure screen on captured frame (e.g., FLAG_SECURE black frame luma < 2.0).
            safetyGate.checkSecureScreen(screen)?.let { pause ->
                driver.clearOverlays()
                clearGoalAndSetState(AgentState.SecurePaused(pause.packageName, pause.reason))
                return
            }

            val beforeFingerprint = screen.fingerprint()

            val plan = try {
                cloudPlanner.planNextAction(
                    userCommand = goal,
                    snapshot = screen,
                    mode = mode,
                    history = goalHistory.toList(),
                    stepIndex = stepIndex,
                    maxSteps = maxSteps,
                    reflectionHint = reflectionHint,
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

            val action = plan.action
            val routeBadge = "CLOUD:${plan.modelId}"
            val t1Ms = plan.transportMs
            val t2Ms = plan.inferenceMs
            val costUsd = plan.estimatedCostUsd

            // Handle terminal tools immediately.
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

                    val afterWaitScreen = try {
                        driver.captureSnapshot(includeScreenshot = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (gen != generationCounter.get()) return
                    if (afterWaitScreen != null && afterWaitScreen.fingerprint() == beforeFingerprint) {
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

            // In GUIDE mode, convert Tap into non-mutating GuideHighlight before safety evaluation.
            val effectiveAction = if (mode == ExecutionMode.GUIDE) {
                toGuideHighlightIfPointTarget(action, screen, matchedBounds = null)
            } else {
                action
            }

            val effectiveAllowOwn = allowOwnPackage || isOwnPackageAllowed()
            val t3Start = clockMs()
            val decision = safetyGate.evaluate(
                action = effectiveAction,
                snapshot = screen,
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
                    screen = screen,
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

            when (decision) {
                is SafetyDecision.PauseSecure -> {
                    driver.clearOverlays()
                    clearGoalAndSetState(AgentState.SecurePaused(decision.packageName, decision.reason))
                    return
                }

                is SafetyDecision.Block -> {
                    val isOwnScreenSelfClick =
                        mode != ExecutionMode.GUIDE &&
                            screen.packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true) &&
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
                            beforeFingerprint = beforeFingerprint,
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

                    // ACT mode: execute atomic action, settle UI, and verify visible progress.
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

                    // Stuck-loop & no-op detection via lightweight post-action fingerprint.
                    val afterScreen = try {
                        driver.captureSnapshot(includeScreenshot = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (gen != generationCounter.get()) return

                    val sig = actionSignature(effectiveAction)
                    val repeatedStateAction = !visitedStateActions.add(beforeFingerprint to sig)
                    val isNoOp = afterScreen != null && afterScreen.fingerprint() == beforeFingerprint

                    if (isNoOp || repeatedStateAction) {
                        consecutiveNoOpCount++
                        if (consecutiveNoOpCount >= MAX_CONSECUTIVE_NO_OPS) {
                            driver.speakFeedback(STUCK_LOOP_MESSAGE)
                            clearGoalAndSetState(AgentState.Listening(STUCK_LOOP_MESSAGE, isMicActive = false))
                            return
                        }
                        reflectionHint = buildNoOpReflectionHint(stepIndex, stepSummary, result.succeeded)
                    } else if (afterScreen != null) {
                        consecutiveNoOpCount = 0
                        reflectionHint = null
                    }
                }
            }
        }

        // Loop hit MAX_STEPS without a terminal finish_task/ask_user/speak_only.
        if (gen == generationCounter.get()) {
            val wrapUp = "Reached the $maxSteps-step limit for this task."
            driver.speakFeedback(wrapUp)
            clearGoalAndSetState(AgentState.Listening(wrapUp, isMicActive = false))
        }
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
        is UiAction.LongPress -> "long_press:${action.x / 24},${action.y / 24}"
        is UiAction.Swipe -> "swipe:${action.startX / 32},${action.startY / 32}->${action.endX / 32},${action.endY / 32}"
        is UiAction.Scroll -> "scroll:${action.direction.name}"
        is UiAction.TypeText -> "type:${action.targetNodeId}:${action.text}"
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
        val beforeFingerprint: ScreenFingerprint?,
        val consecutiveNoOpCount: Int,
        val visitedStateActions: Set<Pair<ScreenFingerprint, String>>,
    )

    companion object {
        const val MAX_STEPS = 10
        const val MAX_GOAL_WALL_MS = 60_000L
        private const val MAX_CONSECUTIVE_NO_OPS = 3
        private const val MAX_SELF_CLICK_RETRIES = 2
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
    }
}
