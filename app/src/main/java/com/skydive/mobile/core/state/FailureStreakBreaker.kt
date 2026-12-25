package com.skydive.mobile.core.state

import java.util.Locale

/**
 * Escalation and strategy-switch advice emitted by [FailureStreakBreaker].
 */
data class StrategyAdvice(
    val streakCount: Int,
    val forceSwitch: Boolean,
    val escalateToFrontierVlm: Boolean,
    val promptDirective: String,
)

/**
 * Normalized `(toolName, errorOrScreenDigest)` failure-streak tracker.
 *
 * When the same normalized `(toolName, errorOrScreenDigest)` fails `>= threshold` times
 * consecutively (default `2`), emits a mandatory strategy-switch directive and triggers
 * frontier VLM escalation so the agent breaks out of blind retry loops.
 */
class FailureStreakBreaker(
    private val escalationThreshold: Int = DEFAULT_THRESHOLD,
) {

    private var lastFailureKey: Pair<String, String>? = null
    private var sameKeyStreak: Int = 0
    private var totalConsecutiveFailures: Int = 0

    @Synchronized
    fun recordOutcome(
        toolName: String,
        errorOrScreenDigest: String,
        succeeded: Boolean,
    ): StrategyAdvice {
        if (succeeded) {
            reset()
            return StrategyAdvice(
                streakCount = 0,
                forceSwitch = false,
                escalateToFrontierVlm = false,
                promptDirective = "",
            )
        }

        val normTool = toolName.trim().lowercase(Locale.ROOT)
        val normContext = normalizeErrorOrDigest(errorOrScreenDigest)
        val key = normTool to normContext

        totalConsecutiveFailures++
        sameKeyStreak = if (key == lastFailureKey) {
            sameKeyStreak + 1
        } else {
            lastFailureKey = key
            1
        }

        val triggered = sameKeyStreak >= escalationThreshold ||
            totalConsecutiveFailures >= (escalationThreshold + 1)

        if (!triggered) {
            return StrategyAdvice(
                streakCount = sameKeyStreak,
                forceSwitch = false,
                escalateToFrontierVlm = false,
                promptDirective = "",
            )
        }

        val directive = "STRATEGY SWITCH REQUIRED: '$normTool' failed $sameKeyStreak times on the same state " +
            "(total consecutive failures=$totalConsecutiveFailures). Do NOT repeat the exact same action. " +
            "Try an alternative control, scroll, navigate back, or rely on visual inspection."

        return StrategyAdvice(
            streakCount = maxOf(sameKeyStreak, totalConsecutiveFailures),
            forceSwitch = true,
            escalateToFrontierVlm = true,
            promptDirective = directive,
        )
    }

    @Synchronized
    fun currentStreak(): Int = sameKeyStreak

    @Synchronized
    fun totalFailureStreak(): Int = totalConsecutiveFailures

    @Synchronized
    fun reset() {
        lastFailureKey = null
        sameKeyStreak = 0
        totalConsecutiveFailures = 0
    }

    private fun normalizeErrorOrDigest(raw: String): String {
        val collapsed = WHITESPACE_REGEX.replace(raw.trim().lowercase(Locale.ROOT), " ")
        // Strip transient millisecond durations or timestamps so equivalent errors normalize identically.
        return TRANSIENT_MS_REGEX.replace(collapsed, "<ms>")
    }

    companion object {
        const val DEFAULT_THRESHOLD = 2
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TRANSIENT_MS_REGEX = Regex("\\b\\d+\\s*ms\\b")
    }
}
