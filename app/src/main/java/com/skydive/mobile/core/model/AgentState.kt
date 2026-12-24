package com.skydive.mobile.core.model

enum class ExecutionMode {
    DRY_RUN,
    GUIDE,
    ACT,
}

sealed interface AgentState {
    data object Idle : AgentState
    data class Listening(
        val caption: String = "Listening...",
        val isMicActive: Boolean = false,
    ) : AgentState
    data class Thinking(
        val caption: String,
        val routeLabel: String,
        val stepIndex: Int = 1,
        val maxSteps: Int = 1,
    ) : AgentState
    data class Acting(
        val caption: String,
        val stepIndex: Int,
        val generation: Long,
        val maxSteps: Int = 1,
    ) : AgentState
    data class Guiding(val label: String, val targetBounds: UiRect, val caption: String) : AgentState
    data class AwaitingConfirm(val request: ConfirmRequest) : AgentState
    data class SecurePaused(val packageName: String, val reason: String) : AgentState
    data class UserOverride(val reason: String) : AgentState
}

data class ConfirmRequest(
    val id: String,
    val appLabel: String,
    val summaryTitle: String,
    val fields: List<Pair<String, String>>,
    val pendingAction: UiAction,
    val requiresBiometric: Boolean = true,
)

data class StepLogEntry(
    val id: Long,
    val timestampMs: Long,
    val summary: String,
    val routeBadge: String,
    val latencyMs: Long,
    val estimatedCostUsd: Double,
    val succeeded: Boolean,
)

data class SessionSnapshot(
    val state: AgentState = AgentState.Idle,
    val mode: ExecutionMode = ExecutionMode.ACT,
    val activeModelId: String = OpenCodeGoModels.DEFAULT_VISION_MODEL,
    val activeSttLabel: String = "Cloud Voice AI",
    val wakeWordEnabled: Boolean = false,
    val wakeWordName: String = "Aero",
    val activeGoal: String? = null,
    val currentStepIndex: Int = 0,
    val maxSteps: Int = 0,
    val steps: List<StepLogEntry> = emptyList(),
    val lastMetrics: SixClockMetrics? = null,
    val estimatedHourlyCostUsd: Double = 0.0,
    val accessibilityConnected: Boolean = false,
    val screenCaptureActive: Boolean = false,
    val imeEnabled: Boolean = false,
    val speakerHalfDuplex: Boolean = true,
)
