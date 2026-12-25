package com.skydive.mobile.core.state

/**
 * Saved context when the agent asks the user a clarifying question (`AskUser`),
 * ensuring the original multi-step goal and plan are preserved cleanly on resume.
 */
data class PendingAskUserContext(
    val originalGoal: String,
    val question: String,
    val stepIndex: Int,
    val packageName: String,
    val planSteps: List<String> = emptyList(),
    val createdAtMs: Long = 0L,
)

/**
 * Result of resuming a paused `AskUser` interaction with the user's answer.
 */
data class ResumedAskUserContext(
    val restoredGoal: String,
    val question: String,
    val userAnswer: String,
    val resumedFromStepIndex: Int,
    val packageName: String,
)

/**
 * Entry in the installed app catalog exposed to the planner.
 */
data class AppCatalogEntry(
    val appName: String,
    val packageName: String,
    val deepLinks: List<String> = emptyList(),
)

/**
 * Compact record of a completed step in working memory.
 */
data class StepSummary(
    val stepIndex: Int,
    val actionSummary: String,
    val outcome: String,
    val packageName: String,
)

/**
 * Structured per-task working memory (`InfoPool`) inspired by Mobile-Agent-E/v3 and Minitap:
 * - Tracks current `goal`, `planSteps`, bounded `stepSummaries`, `importantNotes`,
 *   `installedAppCatalog`, and resumable `pendingAskUser`.
 * - Provides O(1) sliding image-context retention (`retainLatestImageIndices`) so multi-turn
 *   vision conversations never accumulate stale screenshots.
 */
class InfoPool(
    private val maxStepSummaries: Int = DEFAULT_MAX_STEP_SUMMARIES,
    private val maxImportantNotes: Int = DEFAULT_MAX_NOTES,
) {
    private val lock = Any()

    private var _goal: String = ""
    val goal: String get() = synchronized(lock) { _goal }

    private val _planSteps = mutableListOf<String>()
    val planSteps: List<String> get() = synchronized(lock) { _planSteps.toList() }

    private val _stepSummaries = mutableListOf<StepSummary>()
    val stepSummaries: List<StepSummary> get() = synchronized(lock) { _stepSummaries.toList() }

    private val _importantNotes = mutableListOf<String>()
    val importantNotes: List<String> get() = synchronized(lock) { _importantNotes.toList() }

    private val _installedAppCatalog = mutableListOf<AppCatalogEntry>()
    val installedAppCatalog: List<AppCatalogEntry> get() = synchronized(lock) { _installedAppCatalog.toList() }

    private var _pendingAskUser: PendingAskUserContext? = null
    val pendingAskUser: PendingAskUserContext? get() = synchronized(lock) { _pendingAskUser }

    fun startTask(goal: String, planSteps: List<String> = emptyList()) = synchronized(lock) {
        _goal = goal.trim()
        _planSteps.clear()
        _planSteps.addAll(planSteps.map { it.trim() }.filter { it.isNotEmpty() })
        _stepSummaries.clear()
        _importantNotes.clear()
        _pendingAskUser = null
    }

    fun updatePlan(steps: List<String>) = synchronized(lock) {
        _planSteps.clear()
        _planSteps.addAll(steps.map { it.trim() }.filter { it.isNotEmpty() })
    }

    fun recordStep(
        stepIndex: Int,
        actionSummary: String,
        outcome: String,
        packageName: String,
    ) = synchronized(lock) {
        _stepSummaries.add(
            StepSummary(
                stepIndex = stepIndex,
                actionSummary = actionSummary.trim(),
                outcome = outcome.trim(),
                packageName = packageName.trim(),
            ),
        )
        while (_stepSummaries.size > maxStepSummaries) {
            _stepSummaries.removeAt(0)
        }
    }

    fun addNote(note: String) = synchronized(lock) {
        val cleaned = note.trim()
        if (cleaned.isEmpty()) return@synchronized
        if (cleaned !in _importantNotes) {
            _importantNotes.add(cleaned)
            while (_importantNotes.size > maxImportantNotes) {
                _importantNotes.removeAt(0)
            }
        }
    }

    fun setInstalledAppCatalog(entries: List<AppCatalogEntry>) = synchronized(lock) {
        _installedAppCatalog.clear()
        _installedAppCatalog.addAll(entries)
    }

    /**
     * Suspends the active task to ask the user a clarifying question without losing [goal] or [planSteps].
     */
    fun pauseForUserQuestion(
        question: String,
        stepIndex: Int,
        packageName: String,
        nowMs: Long = 0L,
    ): PendingAskUserContext = synchronized(lock) {
        val ctx = PendingAskUserContext(
            originalGoal = _goal,
            question = question.trim(),
            stepIndex = stepIndex,
            packageName = packageName,
            planSteps = _planSteps.toList(),
            createdAtMs = nowMs,
        )
        _pendingAskUser = ctx
        ctx
    }

    @Synchronized
    fun clearPendingAskUser() = synchronized(lock) {
        _pendingAskUser = null
    }

    /**
     * Atomically consumes [pendingAskUser] only if its age relative to [nowMs] is within [maxAgeMs].
     * Always clears [pendingAskUser] when expired (or consumed) and returns `null` if expired.
     */
    @Synchronized
    fun consumePendingAskUserIfFresh(
        nowMs: Long,
        maxAgeMs: Long = DEFAULT_PENDING_ASK_USER_TTL_MS,
    ): PendingAskUserContext? = synchronized(lock) {
        val pending = _pendingAskUser ?: return@synchronized null
        val ageMs = nowMs - pending.createdAtMs
        _pendingAskUser = null
        if (ageMs < 0L || ageMs > maxAgeMs.coerceAtLeast(0L)) {
            return@synchronized null
        }
        pending
    }

    /**
     * Resumes a previously consumed [PendingAskUserContext] using the user's answer, preserving
     * [PendingAskUserContext.originalGoal] and recording the answer in [importantNotes].
     */
    fun resumeFromUserAnswer(
        pending: PendingAskUserContext,
        userAnswer: String,
    ): ResumedAskUserContext = synchronized(lock) {
        val answerClean = userAnswer.trim()
        _goal = pending.originalGoal
        if (_planSteps.isEmpty() && pending.planSteps.isNotEmpty()) {
            _planSteps.addAll(pending.planSteps)
        }
        addNote("User answered '${pending.question}': $answerClean")
        _pendingAskUser = null
        ResumedAskUserContext(
            restoredGoal = pending.originalGoal,
            question = pending.question,
            userAnswer = answerClean,
            resumedFromStepIndex = pending.stepIndex,
            packageName = pending.packageName,
        )
    }

    /**
     * Resumes the suspended task using the user's answer, preserving [PendingAskUserContext.originalGoal]
     * and recording the answer in [importantNotes].
     */
    fun resumeFromUserAnswer(userAnswer: String): ResumedAskUserContext? = synchronized(lock) {
        val pending = _pendingAskUser ?: return@synchronized null
        resumeFromUserAnswer(pending, userAnswer)
    }

    /**
     * Renders a compact structured memory block suitable for LLM user/context turns.
     */
    fun toPromptBlock(
        maxRecentSteps: Int = 8,
        maxNotes: Int = 8,
        maxApps: Int = 20,
    ): String = synchronized(lock) {
        buildString {
            if (_goal.isNotBlank()) {
                append("Goal: ").append(_goal).append('\n')
            }
            if (_planSteps.isNotEmpty()) {
                append("Plan:\n")
                _planSteps.forEachIndexed { idx, step ->
                    append("  ").append(idx + 1).append(". ").append(step).append('\n')
                }
            }
            if (_stepSummaries.isNotEmpty()) {
                append("Recent Steps:\n")
                _stepSummaries.takeLast(maxRecentSteps).forEach { s ->
                    append("  #").append(s.stepIndex)
                        .append(" [").append(s.packageName).append("] ")
                        .append(s.actionSummary).append(" -> ").append(s.outcome).append('\n')
                }
            }
            if (_importantNotes.isNotEmpty()) {
                append("Notes:\n")
                _importantNotes.takeLast(maxNotes).forEach { note ->
                    append("  - ").append(note).append('\n')
                }
            }
            if (_installedAppCatalog.isNotEmpty()) {
                append("Installed Apps: ")
                append(
                    _installedAppCatalog.take(maxApps).joinToString(", ") { entry ->
                        if (entry.deepLinks.isEmpty()) {
                            "${entry.appName}(${entry.packageName})"
                        } else {
                            "${entry.appName}(${entry.packageName}; links=${entry.deepLinks.take(2).joinToString("|")})"
                        }
                    },
                )
                append('\n')
            }
        }
    }

    fun reset() = synchronized(lock) {
        _goal = ""
        _planSteps.clear()
        _stepSummaries.clear()
        _importantNotes.clear()
        _pendingAskUser = null
    }

    /**
     * O(1)-window sliding image helper: given message indices that contain screenshots,
     * returns the set of indices to retain (keeping only the latest [maxRetainedImages] images).
     */
    fun retainLatestImageIndices(
        imageMessageIndices: List<Int>,
        maxRetainedImages: Int = 1,
    ): Set<Int> = Companion.retainLatestImageIndices(imageMessageIndices, maxRetainedImages)

    companion object {
        const val DEFAULT_MAX_STEP_SUMMARIES = 30
        const val DEFAULT_MAX_NOTES = 20
        const val DEFAULT_PENDING_ASK_USER_TTL_MS = 180_000L

        fun retainLatestImageIndices(
            imageMessageIndices: List<Int>,
            maxRetainedImages: Int = 1,
        ): Set<Int> {
            val cap = maxRetainedImages.coerceAtLeast(0)
            if (cap == 0 || imageMessageIndices.isEmpty()) return emptySet()
            return imageMessageIndices.sorted().takeLast(cap).toSet()
        }
    }
}
