package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.SixClockMetrics
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.router.LocalCommandRouter
import com.skydive.mobile.core.router.SafetyDecision
import com.skydive.mobile.core.router.SafetyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-owner pure-Kotlin state controller coordinating observation, Tier-0/Tier-1 routing,
 * structural safety gates, Dry-Run/Guide/Act execution, Hard Stop, and Six-Clock telemetry.
 */
class AgentSessionController(
    private val driver: DeviceDriver,
    private val cloudPlanner: CloudPlanner,
    private val router: LocalCommandRouter = LocalCommandRouter(),
    private val safetyGate: SafetyGate = SafetyGate(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val pipelineMutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val stepIdCounter = AtomicLong(0L)

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var pendingConfirmContext: PendingConfirmContext? = null

    private val recentHistory = ArrayDeque<String>()
    private var totalSessionCostUsd: Double = 0.0
    private var completedStepsCount: Int = 0

    fun setMode(mode: ExecutionMode) {
        _snapshot.update { it.copy(mode = mode) }
    }

    fun setActiveModel(modelId: String) {
        _snapshot.update { it.copy(activeModelId = modelId) }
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

    fun wakeListening(caption: String = "Listening...") {
        pendingConfirmContext = null
        _snapshot.update {
            it.copy(state = AgentState.Listening(caption.ifBlank { "Listening..." }))
        }
    }

    fun collapseToIdle() {
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext = null
        driver.clearOverlays()
        _snapshot.update { it.copy(state = AgentState.Idle) }
    }

    fun hardStop(reason: String = "Stopped by user") {
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext = null
        driver.abortAllGestures()
        driver.clearOverlays()
        _snapshot.update { it.copy(state = AgentState.UserOverride(reason)) }
    }

    fun handleSecureScreen(packageName: String, reason: String) {
        generationCounter.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        pendingConfirmContext = null
        driver.clearOverlays()
        _snapshot.update { it.copy(state = AgentState.SecurePaused(packageName, reason)) }
    }

    fun cancelPendingConfirm() {
        pendingConfirmContext = null
        driver.clearOverlays()
        driver.speakFeedback("Cancelled.")
        _snapshot.update { it.copy(state = AgentState.Listening("Action cancelled")) }
    }

    /**
     * Submits a natural-language command through the serialized pipeline:
     * Observe (t0) -> Secure Guard -> Tier-0 Local Router / Tier-1 Cloud Planner -> Safety Gate (t3)
     * -> Dry-Run / Guide / Confirm / Act (t4) -> Feedback & Six-Clock telemetry (t5).
     */
    fun submitUserCommand(command: String, allowOwnPackage: Boolean = false): Job {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return Job().apply { complete() }
        }

        // Immediate out-of-band hard stop bypasses queue and snapshot latency.
        if (trimmed.lowercase(Locale.ROOT) in IMMEDIATE_STOP_WORDS) {
            hardStop("User said '$trimmed'")
            return Job().apply { complete() }
        }

        generationCounter.incrementAndGet()
        activeJob?.cancel()
        val job = scope.launch {
            pipelineMutex.withLock {
                processUserCommandLocked(trimmed, allowOwnPackage)
            }
        }
        activeJob = job
        return job
    }

    /**
     * Executes the exact pending confirmation action after passing the Dual Verifier scope check.
     */
    fun approvePendingConfirm(overrideAction: UiAction? = null): Job {
        val job = scope.launch {
            pipelineMutex.withLock {
                val ctx = pendingConfirmContext ?: return@withLock
                val actualAction = overrideAction ?: ctx.request.pendingAction

                if (!safetyGate.validateApprovalScope(ctx.request.pendingAction, actualAction)) {
                    pendingConfirmContext = null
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
                    _snapshot.update { it.copy(state = AgentState.Listening(msg)) }
                    return@withLock
                }

                pendingConfirmContext = null
                val gen = generationCounter.incrementAndGet()
                val stepNum = _snapshot.value.steps.size + 1
                _snapshot.update {
                    it.copy(state = AgentState.Acting(actualAction.intentReason, stepNum, gen))
                }

                val t4Start = clockMs()
                val result = try {
                    driver.executeAction(actualAction)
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

                val t5Start = clockMs()
                val feedback = result.message.ifBlank { actualAction.intentReason }
                if (feedback.isNotBlank()) {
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
                _snapshot.update { it.copy(state = AgentState.Listening(feedback)) }
            }
        }
        activeJob = job
        return job
    }

    private suspend fun processUserCommandLocked(command: String, allowOwnPackage: Boolean) {
        val gen = generationCounter.incrementAndGet()
        pendingConfirmContext = null
        driver.clearOverlays()
        val mode = _snapshot.value.mode

        _snapshot.update {
            it.copy(state = AgentState.Thinking(caption = command, routeLabel = "OBSERVE"))
        }

        // T0: Observe lightweight accessibility tree first.
        val t0Start = clockMs()
        var screen = try {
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
        var t0Ms = (clockMs() - t0Start).coerceAtLeast(0L)
        if (gen != generationCounter.get()) return

        // Secure screen guard BEFORE routing or cloud transmission.
        safetyGate.checkSecureScreen(screen)?.let { pause ->
            driver.clearOverlays()
            _snapshot.update {
                it.copy(state = AgentState.SecurePaused(pause.packageName, pause.reason))
            }
            return
        }

        // Tier 0: Local deterministic fast-path router ($0).
        val localMatch = router.route(command, screen)
        var action: UiAction
        var routeBadge: String
        var t1Ms = 0L
        var t2Ms = 0L
        var costUsd = 0.0
        var spokenReply: String
        var matchedBounds: UiRect? = null

        if (localMatch != null) {
            if (localMatch.action is UiAction.Stop) {
                hardStop(localMatch.action.reason)
                return
            }
            action = localMatch.action
            routeBadge = localMatch.routeLabel
            matchedBounds = localMatch.matchedNodeBounds
            spokenReply = action.intentReason
        } else {
            // Tier 1: Cloud multimodal planner.
            val activeModel = _snapshot.value.activeModelId
            _snapshot.update {
                it.copy(state = AgentState.Thinking(caption = command, routeLabel = "CLOUD:$activeModel"))
            }

            val t0ImgStart = clockMs()
            screen = try {
                driver.captureSnapshot(includeScreenshot = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                t0Ms += (clockMs() - t0ImgStart).coerceAtLeast(0L)
                if (gen == generationCounter.get()) {
                    recoverFromError(
                        command = command,
                        routeBadge = "OBSERVE",
                        throwable = t,
                        t0Ms = t0Ms,
                    )
                }
                return
            }
            t0Ms += (clockMs() - t0ImgStart).coerceAtLeast(0L)
            if (gen != generationCounter.get()) return

            // Re-verify secure screen on captured frame (e.g., FLAG_SECURE black frame luma < 2.0).
            safetyGate.checkSecureScreen(screen)?.let { pause ->
                driver.clearOverlays()
                _snapshot.update {
                    it.copy(state = AgentState.SecurePaused(pause.packageName, pause.reason))
                }
                return
            }

            val plan = cloudPlanner.planNextAction(
                userCommand = command,
                snapshot = screen,
                mode = mode,
                history = recentHistory.toList(),
            )
            if (gen != generationCounter.get()) return

            action = plan.action
            routeBadge = "CLOUD:${plan.modelId}"
            t1Ms = plan.transportMs
            t2Ms = plan.inferenceMs
            costUsd = plan.estimatedCostUsd
            spokenReply = plan.spokenReply
        }

        // In GUIDE mode, convert Tap/LongPress into a non-mutating GuideHighlight before safety evaluation.
        val effectiveAction = if (mode == ExecutionMode.GUIDE) {
            toGuideHighlightIfPointTarget(action, screen, matchedBounds)
        } else {
            action
        }

        // T3: Structural Safety Gate evaluation.
        val t3Start = clockMs()
        val decision = safetyGate.evaluate(
            action = effectiveAction,
            snapshot = screen,
            mode = mode,
            userCommand = command,
            allowOwnPackage = allowOwnPackage,
        )
        val t3Ms = (clockMs() - t3Start).coerceAtLeast(0L)
        if (gen != generationCounter.get()) return

        // Handle DRY_RUN mode: show preview overlay, NEVER execute mutating actions.
        if (mode == ExecutionMode.DRY_RUN) {
            when (decision) {
                is SafetyDecision.PauseSecure -> {
                    driver.clearOverlays()
                    _snapshot.update {
                        it.copy(state = AgentState.SecurePaused(decision.packageName, decision.reason))
                    }
                    return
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
                    _snapshot.update { it.copy(state = AgentState.Listening(decision.reason)) }
                    return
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
                    _snapshot.update { it.copy(state = AgentState.Listening(previewLabel)) }
                    return
                }
            }
        }

        // Handle GUIDE / ACT safety decisions.
        when (decision) {
            is SafetyDecision.PauseSecure -> {
                driver.clearOverlays()
                _snapshot.update {
                    it.copy(state = AgentState.SecurePaused(decision.packageName, decision.reason))
                }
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
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    t4Ms = 0L,
                    t5Ms = t5Ms,
                    costUsd = costUsd,
                    succeeded = false,
                )
                _snapshot.update { it.copy(state = AgentState.Listening(decision.reason)) }
            }

            is SafetyDecision.RequireConfirm -> {
                pendingConfirmContext = PendingConfirmContext(
                    request = decision.request,
                    command = command,
                    routeBadge = routeBadge,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    costUsd = costUsd,
                    generation = gen,
                )
                _snapshot.update { it.copy(state = AgentState.AwaitingConfirm(decision.request)) }
                driver.speakFeedback("${decision.request.summaryTitle}. Please confirm.")
            }

            is SafetyDecision.Allow -> {
                dispatchAllowedAction(
                    action = effectiveAction,
                    command = command,
                    routeBadge = routeBadge,
                    spokenReply = spokenReply,
                    t0Ms = t0Ms,
                    t1Ms = t1Ms,
                    t2Ms = t2Ms,
                    t3Ms = t3Ms,
                    costUsd = costUsd,
                    gen = gen,
                )
            }
        }
    }

    private suspend fun dispatchAllowedAction(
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
                _snapshot.update {
                    it.copy(state = AgentState.Guiding(action.label, action.bounds, action.spokenHint))
                }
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
                _snapshot.update { it.copy(state = AgentState.Listening(action.message)) }
            }

            else -> {
                if (gen != generationCounter.get()) return
                val stepNum = _snapshot.value.steps.size + 1
                _snapshot.update {
                    it.copy(state = AgentState.Acting(action.intentReason, stepNum, gen))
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
                _snapshot.update { it.copy(state = AgentState.Listening(feedback)) }
            }
        }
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
        _snapshot.update { it.copy(state = AgentState.Listening(message)) }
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
    )

    companion object {
        private const val MAX_STEP_LOG_ENTRIES = 50
        private const val MAX_HISTORY_ENTRIES = 6
        private const val ESTIMATED_STEPS_PER_HOUR = 60.0
        private val IMMEDIATE_STOP_WORDS = setOf("stop", "cancel", "halt", "abort", "stop now", "emergency stop")
    }
}
