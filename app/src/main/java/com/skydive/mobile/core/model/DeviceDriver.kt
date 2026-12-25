package com.skydive.mobile.core.model

/**
 * Clean boundary between pure-Kotlin core orchestration and Android OS services.
 */
interface DeviceDriver {
    suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot
    suspend fun executeAction(
        action: UiAction,
        userConfirmed: Boolean = false,
        biometricVerified: Boolean = false,
    ): ActionResult
    suspend fun waitForUiSettle(action: UiAction) {}
    suspend fun hideKeyboard(): Boolean = false
    suspend fun refreshWebView(): Boolean = false
    suspend fun clickNode(nodeId: Int): ActionResult =
        ActionResult(succeeded = false, message = "clickNode not supported")
    suspend fun scrollNode(nodeId: Int, direction: ScrollDirection): ActionResult =
        ActionResult(succeeded = false, message = "scrollNode not supported")
    suspend fun captureOnDemandVisual(snapshot: ScreenSnapshot? = null): ByteArray? = null
    suspend fun captureOnDemandVisual(
        snapshot: ScreenSnapshot?,
        redactionRects: List<UiRect>,
    ): ByteArray? = captureOnDemandVisual(snapshot)
    fun listTopAppNames(limit: Int = 30): List<String> = emptyList()
    fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String)
    fun showDryRunPreview(bounds: UiRect, label: String)
    fun clearOverlays()
    fun speakFeedback(text: String)
    fun abortAllGestures()
}

data class ActionResult(
    val succeeded: Boolean,
    val message: String,
    val dispatchMs: Long = 0L,
    val interruptedByUser: Boolean = false,
)

data class CloudPlanContext(
    val infoPoolBlock: String = "",
    val installedApps: List<String> = emptyList(),
    val failureStreakDirective: String? = null,
    val preferredModelId: String? = null,
    val visionRequested: Boolean = false,
)

data class CloudPlanBatch(
    val actions: List<UiAction>,
    val spokenReply: String,
    val modelId: String,
    val transportMs: Long,
    val inferenceMs: Long,
    val estimatedCostUsd: Double,
    val rawError: String? = null,
    val retriedCount: Int = 0,
    val fellBackFromModel: String? = null,
) {
    val primaryAction: UiAction
        get() = actions.firstOrNull() ?: UiAction.SpeakOnly(spokenReply.ifBlank { "No action returned." })

    fun toSingleResult(): CloudPlanResult = CloudPlanResult(
        action = primaryAction,
        spokenReply = spokenReply,
        modelId = modelId,
        transportMs = transportMs,
        inferenceMs = inferenceMs,
        estimatedCostUsd = estimatedCostUsd,
        rawError = rawError,
    )
}

interface CloudPlanner {
    suspend fun planNextAction(
        userCommand: String,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        history: List<String> = emptyList(),
        stepIndex: Int = 1,
        maxSteps: Int = 1,
        reflectionHint: String? = null,
    ): CloudPlanResult

    suspend fun planNextActions(
        userCommand: String,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        history: List<String> = emptyList(),
        stepIndex: Int = 1,
        maxSteps: Int = 1,
        reflectionHint: String? = null,
        context: CloudPlanContext = CloudPlanContext(),
    ): CloudPlanBatch {
        val single = planNextAction(
            userCommand = userCommand,
            snapshot = snapshot,
            mode = mode,
            history = history,
            stepIndex = stepIndex,
            maxSteps = maxSteps,
            reflectionHint = reflectionHint,
        )
        return CloudPlanBatch(
            actions = listOf(single.action),
            spokenReply = single.spokenReply,
            modelId = single.modelId,
            transportMs = single.transportMs,
            inferenceMs = single.inferenceMs,
            estimatedCostUsd = single.estimatedCostUsd,
            rawError = single.rawError,
        )
    }

    fun cancelActiveRequest() {}
}

data class CloudPlanResult(
    val action: UiAction,
    val spokenReply: String,
    val modelId: String,
    val transportMs: Long,
    val inferenceMs: Long,
    val estimatedCostUsd: Double,
    val rawError: String? = null,
)
