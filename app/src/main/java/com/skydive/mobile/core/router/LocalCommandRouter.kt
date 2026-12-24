package com.skydive.mobile.core.router

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class LocalRouteMatch(
    val action: UiAction,
    val routeLabel: String,
    val matchedNodeBounds: UiRect? = null,
)

/**
 * Pure deterministic Tier-0 fast-path router ($0 cost, <5ms).
 * Returns null whenever cloud escalation is needed.
 */
class LocalCommandRouter {
    @Volatile
    private var lastScrollDirection: ScrollDirection = ScrollDirection.DOWN

    fun route(rawCommand: String, snapshot: ScreenSnapshot): LocalRouteMatch? {
        val baseCleaned = rawCommand
            .trim()
            .replace(WHITESPACE_REGEX, " ")
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .trim()
        if (baseCleaned.isEmpty()) return null
        val cleaned = if (!baseCleaned.lowercase(Locale.ROOT).startsWith("type ")) {
            baseCleaned.replace(TRAILING_POLITE_REGEX, "").trim()
        } else {
            baseCleaned
        }
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase(Locale.ROOT)

        // 1. Hard stop always wins immediately.
        if (lower in STOP_COMMANDS) {
            return LocalRouteMatch(
                action = UiAction.Stop(reason = "User requested stop"),
                routeLabel = "LOCAL_STOP",
            )
        }

        // Compound / multi-step / transactional commands MUST bypass Tier-0 single-shot routing
        // and enter the autonomous multi-step cloud loop.
        if (hasConjunctionOrCurrency(lower)) {
            return null
        }

        // 2. Navigation shortcuts.
        if (lower in BACK_COMMANDS) {
            return LocalRouteMatch(
                action = UiAction.GoBack(),
                routeLabel = "LOCAL_NAV_BACK",
            )
        }
        if (lower in HOME_COMMANDS) {
            return LocalRouteMatch(
                action = UiAction.GoHome(),
                routeLabel = "LOCAL_NAV_HOME",
            )
        }

        // 3. Scroll shortcuts & "a little more".
        routeScroll(lower)?.let { return it }

        // 4. Open app / Android Intent shortcuts.
        routeOpenApp(cleaned, lower)?.let { return it }

        // 5. Guide highlight shortcut ("show me <label>", "where is <label>", "guide <label>").
        routeGuide(cleaned, lower, snapshot)?.let { return it }

        // 6. Simple single-step toggle ("toggle <label>", "turn off <label>", "turn on <label>")
        // ONLY when a matching checkable/clickable node is visible right now.
        routeToggle(cleaned, lower, snapshot)?.let { return it }

        // 7. Direct tap against visible accessibility tree nodes.
        routeTap(cleaned, lower, snapshot)?.let { return it }

        // 8. Direct text typing ("type <text>").
        routeType(cleaned, lower)?.let { return it }

        // Everything else (including multi-step financial/messaging commands) escalates to cloud.
        return null
    }

    private fun routeScroll(lower: String): LocalRouteMatch? {
        if (lower in SCROLL_MORE_COMMANDS) {
            val dir = lastScrollDirection
            return LocalRouteMatch(
                action = UiAction.Scroll(
                    direction = dir,
                    amountFraction = 0.35f,
                    intentReason = "Scroll ${dir.name.lowercase(Locale.ROOT)} a little more",
                ),
                routeLabel = "LOCAL_SCROLL_MORE",
            )
        }

        if (isComplexMultiStep(lower)) return null

        val isLittle = lower.contains("little") || lower.contains("bit") || lower.contains("slightly")
        val fraction = if (isLittle) 0.35f else 0.55f

        val (direction, tail) = when {
            lower == "page down" -> ScrollDirection.DOWN to ""
            lower == "page up" -> ScrollDirection.UP to ""
            lower.startsWith("scroll down") -> ScrollDirection.DOWN to lower.removePrefix("scroll down").trim()
            lower.startsWith("scroll up") -> ScrollDirection.UP to lower.removePrefix("scroll up").trim()
            lower.startsWith("scroll left") -> ScrollDirection.LEFT to lower.removePrefix("scroll left").trim()
            lower.startsWith("scroll right") -> ScrollDirection.RIGHT to lower.removePrefix("scroll right").trim()
            else -> return null
        }
        if (tail !in ALLOWED_SCROLL_TAILS) return null

        lastScrollDirection = direction
        return LocalRouteMatch(
            action = UiAction.Scroll(
                direction = direction,
                amountFraction = fraction,
                intentReason = "Scroll ${direction.name.lowercase(Locale.ROOT)}",
            ),
            routeLabel = "LOCAL_SCROLL",
        )
    }

    private fun routeOpenApp(cleaned: String, lower: String): LocalRouteMatch? {
        val prefix = OPEN_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val targetRaw = cleaned.substring(prefix.length).trim()
        if (targetRaw.isEmpty()) return null
        val targetLower = targetRaw.lowercase(Locale.ROOT)

        // Multi-step or transactional intents should escalate to cloud planner.
        if (isComplexMultiStep(targetLower)) return null

        // Android system Settings intent shortcuts.
        SETTINGS_INTENTS[targetLower]?.let { (displayName, intentAction) ->
            return LocalRouteMatch(
                action = UiAction.OpenApp(
                    appName = displayName,
                    deepLinkUri = intentAction,
                    intentReason = "Open $displayName",
                ),
                routeLabel = "LOCAL_INTENT",
            )
        }

        // Maps & Maps search shortcut ("open maps", "open maps coffee", "open google maps pizza").
        val mapsPrefix = MAPS_PREFIXES.firstOrNull { targetLower == it || targetLower.startsWith("$it ") }
        if (mapsPrefix != null) {
            val queryRaw = targetRaw.substring(mapsPrefix.length).trim()
                .removePrefix("for ").removePrefix("For ")
                .removePrefix("to ").removePrefix("To ")
                .trim()
            val deepLink = if (queryRaw.isEmpty()) {
                "geo:0,0"
            } else {
                val encoded = URLEncoder.encode(queryRaw, StandardCharsets.UTF_8.name())
                "geo:0,0?q=$encoded"
            }
            val reason = if (queryRaw.isEmpty()) "Open Maps" else "Search Maps for $queryRaw"
            return LocalRouteMatch(
                action = UiAction.OpenApp(
                    appName = "Maps",
                    deepLinkUri = deepLink,
                    intentReason = reason,
                ),
                routeLabel = "LOCAL_INTENT",
            )
        }

        return LocalRouteMatch(
            action = UiAction.OpenApp(
                appName = targetRaw,
                deepLinkUri = null,
                intentReason = "Open $targetRaw",
            ),
            routeLabel = "LOCAL_OPEN_APP",
        )
    }

    private fun routeGuide(cleaned: String, lower: String, snapshot: ScreenSnapshot): LocalRouteMatch? {
        val prefix = GUIDE_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val query = stripArticles(cleaned.substring(prefix.length).trim())
        if (query.isEmpty() || isComplexMultiStep(query.lowercase(Locale.ROOT))) return null

        val matched = findBestNode(query, snapshot.nodes, requireInteractive = false) ?: return null
        val label = matched.displayLabel.ifBlank { "item ${matched.id}" }
        return LocalRouteMatch(
            action = UiAction.GuideHighlight(
                bounds = matched.bounds,
                label = "Tap $label",
                spokenHint = "Tap $label here.",
                intentReason = "Highlight $label",
            ),
            routeLabel = "LOCAL_GUIDE",
            matchedNodeBounds = matched.bounds,
        )
    }

    private fun routeToggle(cleaned: String, lower: String, snapshot: ScreenSnapshot): LocalRouteMatch? {
        val prefix = TOGGLE_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val rawTarget = cleaned.substring(prefix.length).trim()
        if (rawTarget.isEmpty() || isComplexMultiStep(rawTarget.lowercase(Locale.ROOT))) return null

        val target = stripArticles(rawTarget)
        if (target.isEmpty()) return null

        val matched = findBestNode(target, snapshot.nodes, requireInteractive = true) ?: return null
        val label = matched.displayLabel.ifBlank { "node ${matched.id}" }
        val verb = when (prefix) {
            "turn off " -> "Turn off"
            "turn on " -> "Turn on"
            else -> "Toggle"
        }
        return LocalRouteMatch(
            action = UiAction.Tap(
                x = matched.bounds.centerX,
                y = matched.bounds.centerY,
                nodeId = matched.id,
                label = label,
                intentReason = "$verb $label",
            ),
            routeLabel = "LOCAL_TOGGLE",
            matchedNodeBounds = matched.bounds,
        )
    }

    private fun routeTap(cleaned: String, lower: String, snapshot: ScreenSnapshot): LocalRouteMatch? {
        val prefix = TAP_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val rawTarget = cleaned.substring(prefix.length).trim()
        if (rawTarget.isEmpty() || isComplexMultiStep(rawTarget.lowercase(Locale.ROOT))) return null

        val target = stripArticles(rawTarget)
        if (target.isEmpty()) return null

        // Support "tap 5" or "tap #5" by exact node ID.
        val numericId = target.removePrefix("#").toIntOrNull()
        val matched = if (numericId != null) {
            snapshot.nodes.firstOrNull { it.id == numericId }
        } else {
            findBestNode(target, snapshot.nodes, requireInteractive = true)
        } ?: return null

        val label = matched.displayLabel.ifBlank { "node ${matched.id}" }
        return LocalRouteMatch(
            action = UiAction.Tap(
                x = matched.bounds.centerX,
                y = matched.bounds.centerY,
                nodeId = matched.id,
                label = label,
                intentReason = "Tap $label",
            ),
            routeLabel = "LOCAL_TAP",
            matchedNodeBounds = matched.bounds,
        )
    }

    private fun routeType(cleaned: String, lower: String): LocalRouteMatch? {
        if (!lower.startsWith("type ")) return null
        val text = cleaned.substring("type ".length).trim()
        if (text.isEmpty() || isComplexMultiStep(text.lowercase(Locale.ROOT))) return null
        return LocalRouteMatch(
            action = UiAction.TypeText(
                text = text,
                submit = false,
                intentReason = "Enter text",
            ),
            routeLabel = "LOCAL_TYPE",
        )
    }

    private fun findBestNode(
        query: String,
        nodes: List<UiNode>,
        requireInteractive: Boolean,
    ): UiNode? {
        val normalizedQuery = query.lowercase(Locale.ROOT).trim()
        if (normalizedQuery.isEmpty()) return null
        val queryTokens = normalizedQuery.split(TOKEN_SPLIT_REGEX).filter { it.isNotBlank() }

        val candidates = if (requireInteractive) {
            nodes.filter { it.clickable || it.checkable }
        } else {
            nodes
        }

        var bestNode: UiNode? = null
        var bestScore = 0

        for (node in candidates) {
            val label = node.displayLabel.lowercase(Locale.ROOT).trim()
            if (label.isEmpty()) continue

            val score = when {
                label == normalizedQuery -> 100
                label.startsWith(normalizedQuery) -> 85
                normalizedQuery.startsWith(label) && label.length >= 3 -> 75
                label.contains(normalizedQuery) -> 70
                queryTokens.isNotEmpty() && queryTokens.all { label.contains(it) } -> 60
                else -> 0
            }

            if (score > 0) {
                val interactiveBonus = if (node.clickable || node.checkable) 5 else 0
                val totalScore = score + interactiveBonus
                if (totalScore > bestScore) {
                    bestScore = totalScore
                    bestNode = node
                }
            }
        }
        return bestNode
    }

    private fun stripArticles(input: String): String {
        var result = input.trim()
        val leading = listOf("on the ", "the ", "on ", "a ", "an ", "button ", "item ", "number ")
        for (prefix in leading) {
            if (result.lowercase(Locale.ROOT).startsWith(prefix)) {
                result = result.substring(prefix.length).trim()
                break
            }
        }
        val trailing = listOf(" button", " icon", " tab")
        for (suffix in trailing) {
            if (result.lowercase(Locale.ROOT).endsWith(suffix) && result.length > suffix.length + 1) {
                result = result.substring(0, result.length - suffix.length).trim()
                break
            }
        }
        return result
    }

    private fun hasConjunctionOrCurrency(lowerText: String): Boolean {
        if (CURRENCY_SYMBOLS.any { lowerText.contains(it) }) return true
        if (CONJUNCTION_MARKERS.any { lowerText.contains(it) }) return true
        if (!lowerText.startsWith("type ") && COMMA_CLAUSE_REGEX.containsMatchIn(lowerText)) return true
        return false
    }

    private fun isComplexMultiStep(lowerText: String): Boolean {
        if (hasConjunctionOrCurrency(lowerText)) return true
        if (CHAINED_VERB_MARKERS.any { lowerText.contains(it) }) return true
        return false
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TRAILING_PUNCTUATION_REGEX = Regex("[.!?]+$")
        private val TRAILING_POLITE_REGEX = Regex("(?:,\\s*|\\s+)please$", RegexOption.IGNORE_CASE)
        private val COMMA_CLAUSE_REGEX = Regex(
            ",\\s*(?:open|launch|tap|click|press|scroll|turn|toggle|search|find|play|send|message|type|go|show|pay|delete|remove|close)\\b",
        )
        private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

        private val STOP_COMMANDS = setOf(
            "stop",
            "cancel",
            "halt",
            "abort",
            "stop now",
            "emergency stop",
        )

        private val BACK_COMMANDS = setOf(
            "go back",
            "back",
            "navigate back",
            "previous screen",
        )

        private val HOME_COMMANDS = setOf(
            "go home",
            "home",
            "home screen",
            "go to home",
            "go to home screen",
        )

        private val SCROLL_MORE_COMMANDS = setOf(
            "a little more",
            "scroll a little more",
            "a bit more",
            "scroll a bit more",
            "keep scrolling",
        )

        private val OPEN_PREFIXES = listOf("open ", "launch ")
        private val GUIDE_PREFIXES = listOf("show me ", "where is ", "guide me to ", "guide ")
        private val TOGGLE_PREFIXES = listOf("toggle ", "turn off ", "turn on ")
        private val TAP_PREFIXES = listOf("tap ", "click ", "press ")
        private val MAPS_PREFIXES = listOf("google maps", "maps")

        private val CURRENCY_SYMBOLS = listOf("$", "€", "£", "₹")
        private val CONJUNCTION_MARKERS = listOf(" and ", " then ", " after ", " & ", "; ")
        private val CHAINED_VERB_MARKERS = listOf(
            " search ",
            " find ",
            " play ",
            " send ",
            " message ",
            " turn off ",
            " turn on ",
            " toggle ",
        )
        private val ALLOWED_SCROLL_TAILS = setOf(
            "",
            "a little",
            "a bit",
            "slightly",
            "more",
            "a little bit",
            "a little more",
            "a bit more",
        )

        private val SETTINGS_INTENTS = mapOf(
            "settings" to ("Settings" to "android.settings.SETTINGS"),
            "display settings" to ("Display Settings" to "android.settings.DISPLAY_SETTINGS"),
            "brightness settings" to ("Display Settings" to "android.settings.DISPLAY_SETTINGS"),
            "wifi settings" to ("Wi-Fi Settings" to "android.settings.WIFI_SETTINGS"),
            "wi-fi settings" to ("Wi-Fi Settings" to "android.settings.WIFI_SETTINGS"),
            "bluetooth settings" to ("Bluetooth Settings" to "android.settings.BLUETOOTH_SETTINGS"),
            "sound settings" to ("Sound Settings" to "android.settings.SOUND_SETTINGS"),
            "accessibility settings" to ("Accessibility Settings" to "android.settings.ACCESSIBILITY_SETTINGS"),
        )
    }
}
