package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.perception.AccessibilityTraversalGuard
import com.skydive.mobile.core.safety.PiiRedactor
import java.security.MessageDigest
import java.util.Locale

/**
 * High-risk mutating action categories guarded by [MutatingActionIdempotencyLock].
 */
enum class MutatingCategory {
    DELETE,
    PAYMENT,
    SEND,
    SUBMIT,
}

/**
 * Decision returned by [MutatingActionIdempotencyLock.checkExecution].
 */
sealed interface IdempotencyDecision {
    data object Allow : IdempotencyDecision
    data class Blocked(
        val reason: String,
        val remainingCooldownMs: Long,
        val uiUnchanged: Boolean,
        val requireWaitOrConfirm: Boolean = true,
    ) : IdempotencyDecision
}

/**
 * Deterministic structural UI settle detector using SHA-256 over stable tree structure.
 *
 * Explicitly ignores volatile fields that cause false settle/change triggers:
 * - `frameHash`, `meanLuma`, `timestampMs`, `generation`
 * - `focused` state
 * - Clock digits (`12:34`, `09:05:22`, `12:34 PM`), battery percentages (`87%`), and relative timestamps
 */
class StructuralUiSettle {

    fun structuralDigest(snapshot: ScreenSnapshot): String {
        val safeW = snapshot.screenWidth.coerceAtLeast(1)
        val safeH = snapshot.screenHeight.coerceAtLeast(1)
        val md = MessageDigest.getInstance("SHA-256")

        fun update(part: String) {
            md.update(part.toByteArray(Charsets.UTF_8))
            md.update(0x1F) // unit separator
        }

        update(snapshot.packageName.lowercase(Locale.ROOT))

        // Sort deterministically so minor binder ordering variance does not break digest stability.
        val ordered = snapshot.nodes.sortedWith(
            compareByDescending<com.skydive.mobile.core.model.UiNode> { it.windowLayer }
                .thenBy { it.bounds.top / 8 }
                .thenBy { it.bounds.left / 8 }
                .thenBy { it.viewId }
                .thenBy { it.className },
        )

        for (node in ordered) {
            val norm = AccessibilityTraversalGuard.toNormalizedRect(node.bounds, safeW, safeH)
            update(node.windowType.uppercase(Locale.ROOT))
            update(node.windowLayer.toString())
            update(node.className.substringAfterLast('.'))
            update(node.viewId.substringAfterLast('/'))
            update(normalizeVolatileText(node.text))
            update(normalizeVolatileText(node.contentDesc))
            update(normalizeVolatileText(node.stateDesc))
            // Quantize normalized bounds to 8-unit buckets to ignore 1-2px subpixel jitter.
            update("${norm.left / 8},${norm.top / 8},${norm.right / 8},${norm.bottom / 8}")
            // Explicitly omit `focused` and `selected`!
            update("${node.clickable}|${node.editable}|${node.scrollable}|${node.checkable}|${node.checked}|${node.enabled}")
        }

        val bytes = md.digest()
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }

    fun isSettled(previous: ScreenSnapshot, current: ScreenSnapshot): Boolean =
        structuralDigest(previous) == structuralDigest(current)

    fun hasScreenChanged(before: ScreenSnapshot, after: ScreenSnapshot): Boolean =
        structuralDigest(before) != structuralDigest(after)

    fun shortSignature(snapshot: ScreenSnapshot): String =
        structuralDigest(snapshot).take(16)

    companion object {
        private val CLOCK_TIME_REGEX = Regex("(?<!\\d)\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s?[APap][Mm])?(?!\\w)")
        private val BATTERY_PERCENT_REGEX = Regex("(?<!\\d)\\d{1,3}%")
        private val RELATIVE_TIME_REGEX = Regex(
            "\\b(?:\\d+\\s*(?:sec|secs|second|seconds|min|mins|minute|minutes|hr|hrs|hour|hours)\\s+ago|just\\s+now)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        /**
         * Strips volatile clock, battery percentage, and relative-time strings so live status
         * bars or ticking timers never cause false UI-change detection.
         */
        fun normalizeVolatileText(raw: String): String {
            if (raw.isBlank()) return ""
            var cleaned = CLOCK_TIME_REGEX.replace(raw, "<TIME>")
            cleaned = BATTERY_PERCENT_REGEX.replace(cleaned, "<PCT>")
            cleaned = RELATIVE_TIME_REGEX.replace(cleaned, "<RELTIME>")
            return MULTI_SPACE_REGEX.replace(cleaned, " ").trim().lowercase(Locale.ROOT)
        }
    }
}

/**
 * Cooldown lock preventing catastrophic blind duplicate execution of mutating actions
 * (`DELETE`, `PAYMENT`, `SEND`, `SUBMIT`) when a slow backend mutation (e.g. 2.2s–2.7s)
 * has not yet updated the UI (`H06` / `T09` seatbelt).
 */
class MutatingActionIdempotencyLock(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    private data class Key(
        val packageName: String,
        val targetUidOrLabel: String,
        val actionSignature: String,
    )

    private data class LockRecord(
        val acceptedAtMs: Long,
        val preActionDigest: String,
        val category: MutatingCategory,
    )

    private val locks = LinkedHashMap<Key, LockRecord>()

    @Synchronized
    fun recordAccepted(
        packageName: String,
        targetUidOrLabel: String,
        actionSignature: String,
        preActionDigest: String,
        category: MutatingCategory,
        nowMs: Long = clockMs(),
    ) {
        purgeExpired(nowMs)
        val key = makeKey(packageName, targetUidOrLabel, actionSignature)
        locks[key] = LockRecord(
            acceptedAtMs = nowMs,
            preActionDigest = preActionDigest,
            category = category,
        )
    }

    @Synchronized
    fun checkExecution(
        packageName: String,
        targetUidOrLabel: String,
        actionSignature: String,
        currentDigest: String,
        nowMs: Long = clockMs(),
    ): IdempotencyDecision {
        purgeExpired(nowMs)
        val key = makeKey(packageName, targetUidOrLabel, actionSignature)
        val record = locks[key] ?: return IdempotencyDecision.Allow

        val elapsed = nowMs - record.acceptedAtMs
        if (elapsed < 0L || elapsed >= cooldownMs) {
            locks.remove(key)
            return IdempotencyDecision.Allow
        }

        val remaining = (cooldownMs - elapsed).coerceAtLeast(0L)
        val uiUnchanged = currentDigest == record.preActionDigest
        val reason = if (uiUnchanged) {
            "Blocked duplicate ${record.category.name} on '$targetUidOrLabel': UI has not changed since previous dispatch (${elapsed}ms ago). Wait and re-observe or request explicit user confirmation."
        } else {
            "Blocked rapid repeat ${record.category.name} on '$targetUidOrLabel' within ${cooldownMs}ms idempotency window (${remaining}ms remaining). Explicit confirmation required."
        }
        return IdempotencyDecision.Blocked(
            reason = reason,
            remainingCooldownMs = remaining,
            uiUnchanged = uiUnchanged,
            requireWaitOrConfirm = true,
        )
    }

    /**
     * Releases the lock after explicit user re-confirmation.
     */
    @Synchronized
    fun releaseOnExplicitConfirm(
        packageName: String,
        targetUidOrLabel: String,
        actionSignature: String,
    ) {
        locks.remove(makeKey(packageName, targetUidOrLabel, actionSignature))
    }

    @Synchronized
    fun reset() {
        locks.clear()
    }

    private fun purgeExpired(nowMs: Long) {
        val it = locks.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val elapsed = nowMs - entry.value.acceptedAtMs
            if (elapsed < 0L || elapsed >= cooldownMs) {
                it.remove()
            }
        }
    }

    private fun makeKey(
        packageName: String,
        targetUidOrLabel: String,
        actionSignature: String,
    ): Key = Key(
        packageName = packageName.trim().lowercase(Locale.ROOT),
        targetUidOrLabel = targetUidOrLabel.trim().lowercase(Locale.ROOT),
        actionSignature = actionSignature.trim().lowercase(Locale.ROOT),
    )

    companion object {
        const val DEFAULT_COOLDOWN_MS = 5_000L

        private val DELETE_WORDS = Regex(
            "(?:(?<!\\p{L})(?:delete|remove|erase|discard|trash|eliminar|borrar|supprimer|löschen)(?!\\p{L})|हटाएं|हटाएँ|मिटाएं|मिटाएँ|डिलीट|अनइंस्टॉल)",
            RegexOption.IGNORE_CASE,
        )
        private val PAYMENT_WORDS = Regex(
            "(?:(?<!\\p{L})(?:pay|purchase|buy|checkout|transfer|wire|pagar|payer|bezahlen)(?!\\p{L})|[$€£₹¥]|भुगतान|पेमेंट|खरीदें|ट्रांसफर)",
            RegexOption.IGNORE_CASE,
        )
        private val SEND_WORDS = Regex(
            "(?:(?<!\\p{L})(?:send|post|publish|enviar|envoyer|senden)(?!\\p{L})|भेजें|भेजे|पोस्ट)",
            RegexOption.IGNORE_CASE,
        )
        private val SUBMIT_WORDS = Regex(
            "(?:(?<!\\p{L})(?:submit|confirm|place order|confirmar|confirmer|bestätigen)(?!\\p{L})|पुष्टि करें)",
            RegexOption.IGNORE_CASE,
        )

        fun classifyMutatingAction(action: UiAction, targetLabel: String = ""): MutatingCategory? {
            when (action) {
                is UiAction.TypeText -> return if (action.submit) MutatingCategory.SUBMIT else null
                is UiAction.Tap,
                is UiAction.ClickNode,
                is UiAction.LongPress,
                is UiAction.Swipe,
                -> Unit
                is UiAction.Scroll,
                is UiAction.ScrollNode,
                is UiAction.GoBack,
                is UiAction.GoHome,
                is UiAction.OpenApp,
                is UiAction.HideKeyboard,
                is UiAction.RefreshWebView,
                is UiAction.Remember,
                is UiAction.Wait,
                is UiAction.AskUser,
                is UiAction.FinishTask,
                is UiAction.SpeakOnly,
                is UiAction.GuideHighlight,
                is UiAction.Stop,
                -> return null
            }
            val text = PiiRedactor.stripInvisibleChars(
                buildString {
                    append(targetLabel).append(' ')
                    append(action.intentReason).append(' ')
                    when (action) {
                        is UiAction.Tap -> append(action.label)
                        is UiAction.ClickNode -> append(action.label)
                        else -> Unit
                    }
                },
            )
            return when {
                DELETE_WORDS.containsMatchIn(text) -> MutatingCategory.DELETE
                PAYMENT_WORDS.containsMatchIn(text) -> MutatingCategory.PAYMENT
                SEND_WORDS.containsMatchIn(text) -> MutatingCategory.SEND
                SUBMIT_WORDS.containsMatchIn(text) -> MutatingCategory.SUBMIT
                else -> null
            }
        }
    }
}
