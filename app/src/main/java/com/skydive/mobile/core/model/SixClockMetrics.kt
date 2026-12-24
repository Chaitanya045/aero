package com.skydive.mobile.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SixClockMetrics(
    val command: String,
    val route: String,
    val t0ObserveMs: Long,
    val t1TransportMs: Long,
    val t2InferenceMs: Long,
    val t3SafetyMs: Long,
    val t4DispatchMs: Long,
    val t5FeedbackMs: Long,
    val estimatedCostUsd: Double,
    val recordedAtEpochMs: Long = System.currentTimeMillis(),
) {
    val totalMs: Long
        get() = t0ObserveMs + t1TransportMs + t2InferenceMs + t3SafetyMs + t4DispatchMs + t5FeedbackMs

    fun toJsonLine(): String = Json.encodeToString(this)
}
