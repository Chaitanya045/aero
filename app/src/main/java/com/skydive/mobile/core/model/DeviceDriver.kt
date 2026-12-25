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
    suspend fun captureOnDemandVisual(snapshot: ScreenSnapshot? = null): ByteArray? = null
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
