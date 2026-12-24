package com.skydive.mobile.core.router

import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import java.util.Locale
import java.util.UUID

sealed interface SafetyDecision {
    data object Allow : SafetyDecision
    data class RequireConfirm(val request: ConfirmRequest) : SafetyDecision
    data class Block(val reason: String) : SafetyDecision
    data class PauseSecure(val packageName: String, val reason: String) : SafetyDecision
}

/**
 * Pure-Kotlin structural safety boundary enforced before every action dispatch.
 */
class SafetyGate {

    /**
     * Checks whether the current screen is sensitive/protected and must immediately pause automation.
     */
    fun checkSecureScreen(snapshot: ScreenSnapshot): SafetyDecision.PauseSecure? {
        if (snapshot.isSecureScreen) {
            return SafetyDecision.PauseSecure(
                packageName = snapshot.packageName,
                reason = "Protected screen detected. Pausing for your privacy.",
            )
        }
        if (snapshot.meanLuma != null && snapshot.meanLuma < MIN_VISIBLE_LUMA) {
            return SafetyDecision.PauseSecure(
                packageName = snapshot.packageName,
                reason = "Screen capture is blank or protected. Pausing for your privacy.",
            )
        }
        if (snapshot.nodes.any { it.isPassword || it.isSensitive }) {
            return SafetyDecision.PauseSecure(
                packageName = snapshot.packageName,
                reason = "Password or sensitive field is visible. Pausing for your privacy.",
            )
        }
        val pkgLower = snapshot.packageName.lowercase(Locale.ROOT)
        if (SECURE_PACKAGE_KEYWORDS.any { pkgLower.contains(it) }) {
            return SafetyDecision.PauseSecure(
                packageName = snapshot.packageName,
                reason = "Sensitive banking, wallet, or authentication app detected. Pausing for your privacy.",
            )
        }
        return null
    }

    /**
     * Evaluates an action against all structural safety rules.
     */
    fun evaluate(
        action: UiAction,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        userCommand: String = "",
        allowOwnPackage: Boolean = false,
    ): SafetyDecision {
        // Hard stop is always permitted so the user can never be locked out of stopping.
        if (action is UiAction.Stop) {
            return SafetyDecision.Allow
        }

        // 1. Secure Screen Guard.
        checkSecureScreen(snapshot)?.let { return it }

        // 2. Self-Click Rejection (assistant overlay bounds & own package guard).
        checkSelfClick(action, snapshot, allowOwnPackage)?.let { return it }

        // 3. Guide Mode Guard: never allow any mutating action in GUIDE mode.
        if (mode == ExecutionMode.GUIDE && isMutatingAction(action)) {
            return SafetyDecision.Block(
                reason = "Guide Mode only highlights targets and never taps or changes the screen.",
            )
        }

        // Non-mutating or pure navigation actions do not require confirmation.
        if (!requiresIrreversibleCheck(action)) {
            return SafetyDecision.Allow
        }

        // 4. Irreversible Action Confirmation (plain English, zero dev jargon).
        val matchedNode = resolveTargetNode(action, snapshot)
        val combinedContext = buildString {
            append(userCommand).append(' ')
            append(action.intentReason).append(' ')
            when (action) {
                is UiAction.Tap -> append(action.label).append(' ')
                is UiAction.TypeText -> append(action.text).append(' ')
                is UiAction.OpenApp -> append(action.appName).append(' ')
                else -> Unit
            }
            if (matchedNode != null) {
                append(matchedNode.displayLabel).append(' ')
            }
        }

        val triggerCategory = detectIrreversibleCategory(combinedContext)
        if (triggerCategory != null) {
            val request = buildPlainEnglishConfirmRequest(
                action = action,
                snapshot = snapshot,
                matchedNode = matchedNode,
                userCommand = userCommand,
                category = triggerCategory,
            )
            return SafetyDecision.RequireConfirm(request)
        }

        return SafetyDecision.Allow
    }

    /**
     * Dual Verifier Rule: ensures the exact approved action matches the action about to execute.
     * Approving a Tap can NEVER authorize a TypeText, a different coordinate, or a different target.
     */
    fun validateApprovalScope(approvedAction: UiAction, actualAction: UiAction): Boolean {
        if (approvedAction::class != actualAction::class) return false
        return when (approvedAction) {
            is UiAction.Tap -> {
                val other = actualAction as UiAction.Tap
                approvedAction.x == other.x &&
                    approvedAction.y == other.y &&
                    approvedAction.nodeId == other.nodeId &&
                    approvedAction.label == other.label
            }
            is UiAction.LongPress -> {
                val other = actualAction as UiAction.LongPress
                approvedAction.x == other.x &&
                    approvedAction.y == other.y &&
                    approvedAction.durationMs == other.durationMs
            }
            is UiAction.Swipe -> {
                val other = actualAction as UiAction.Swipe
                approvedAction.startX == other.startX &&
                    approvedAction.startY == other.startY &&
                    approvedAction.endX == other.endX &&
                    approvedAction.endY == other.endY
            }
            is UiAction.Scroll -> {
                val other = actualAction as UiAction.Scroll
                approvedAction.direction == other.direction &&
                    approvedAction.amountFraction == other.amountFraction
            }
            is UiAction.TypeText -> {
                val other = actualAction as UiAction.TypeText
                approvedAction.text == other.text &&
                    approvedAction.submit == other.submit &&
                    approvedAction.targetNodeId == other.targetNodeId
            }
            is UiAction.OpenApp -> {
                val other = actualAction as UiAction.OpenApp
                approvedAction.appName == other.appName &&
                    approvedAction.deepLinkUri == other.deepLinkUri
            }
            is UiAction.GuideHighlight -> {
                val other = actualAction as UiAction.GuideHighlight
                approvedAction.bounds == other.bounds &&
                    approvedAction.label == other.label
            }
            is UiAction.SpeakOnly -> {
                val other = actualAction as UiAction.SpeakOnly
                approvedAction.message == other.message
            }
            is UiAction.GoBack,
            is UiAction.GoHome,
            is UiAction.Stop,
            -> true
        }
    }

    private fun checkSelfClick(
        action: UiAction,
        snapshot: ScreenSnapshot,
        allowOwnPackage: Boolean,
    ): SafetyDecision.Block? {
        val hitPoint: Pair<Int, Int>? = when (action) {
            is UiAction.Tap -> action.x to action.y
            is UiAction.LongPress -> action.x to action.y
            is UiAction.Swipe -> action.startX to action.startY
            else -> null
        }

        if (hitPoint != null) {
            val (x, y) = hitPoint
            if (snapshot.overlayExclusionBounds.any { it.contains(x, y) }) {
                return SafetyDecision.Block("Blocked self-click inside assistant overlay")
            }
            if (!allowOwnPackage && snapshot.packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true)) {
                return SafetyDecision.Block("Blocked self-click on assistant app")
            }
        }
        return null
    }

    private fun isMutatingAction(action: UiAction): Boolean = when (action) {
        is UiAction.GuideHighlight,
        is UiAction.SpeakOnly,
        is UiAction.Stop,
        -> false
        is UiAction.Tap,
        is UiAction.LongPress,
        is UiAction.Swipe,
        is UiAction.Scroll,
        is UiAction.TypeText,
        is UiAction.OpenApp,
        is UiAction.GoBack,
        is UiAction.GoHome,
        -> true
    }

    private fun requiresIrreversibleCheck(action: UiAction): Boolean = when (action) {
        is UiAction.Tap,
        is UiAction.LongPress,
        is UiAction.TypeText,
        is UiAction.Swipe,
        -> true
        else -> false
    }

    private fun resolveTargetNode(action: UiAction, snapshot: ScreenSnapshot): UiNode? = when (action) {
        is UiAction.Tap -> {
            if (action.nodeId != null) {
                snapshot.nodes.firstOrNull { it.id == action.nodeId }
            } else {
                snapshot.nodes.firstOrNull { it.bounds.contains(action.x, action.y) }
            }
        }
        is UiAction.LongPress -> snapshot.nodes.firstOrNull { it.bounds.contains(action.x, action.y) }
        is UiAction.TypeText -> action.targetNodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
        else -> null
    }

    private fun detectIrreversibleCategory(text: String): IrreversibleCategory? {
        val lower = text.lowercase(Locale.ROOT)
        if (CURRENCY_SYMBOLS.any { lower.contains(it) } || PAYMENT_REGEX.containsMatchIn(lower)) {
            return IrreversibleCategory.PAYMENT
        }
        if (DELETE_REGEX.containsMatchIn(lower)) {
            return IrreversibleCategory.DELETE
        }
        if (SEND_PUBLISH_REGEX.containsMatchIn(lower)) {
            return IrreversibleCategory.SEND_OR_PUBLISH
        }
        if (INSTALL_CONFIRM_REGEX.containsMatchIn(lower)) {
            return IrreversibleCategory.INSTALL_OR_CONFIRM
        }
        return null
    }

    private fun buildPlainEnglishConfirmRequest(
        action: UiAction,
        snapshot: ScreenSnapshot,
        matchedNode: UiNode?,
        userCommand: String,
        category: IrreversibleCategory,
    ): ConfirmRequest {
        val appLabel = formatAppLabel(snapshot.packageName)
        val summaryTitle = when (category) {
            IrreversibleCategory.PAYMENT -> "Confirm payment or purchase"
            IrreversibleCategory.DELETE -> "Confirm removal"
            IrreversibleCategory.SEND_OR_PUBLISH -> "Confirm before sending"
            IrreversibleCategory.INSTALL_OR_CONFIRM -> "Confirm important action"
        }

        val actionDescription = when (action) {
            is UiAction.Tap -> "Tap button"
            is UiAction.LongPress -> "Press and hold"
            is UiAction.TypeText -> if (action.submit) "Enter and submit text" else "Enter text"
            is UiAction.Swipe -> "Swipe item"
            else -> "Continue"
        }

        val targetDescription = when (action) {
            is UiAction.Tap -> action.label.ifBlank {
                matchedNode?.displayLabel.orEmpty().ifBlank {
                    userCommand.trim().ifBlank { "Selected button" }
                }
            }
            is UiAction.TypeText -> action.text.trim().take(60).ifBlank { "Text field" }
            else -> matchedNode?.displayLabel.orEmpty().ifBlank {
                userCommand.trim().ifBlank { "Selected item" }
            }
        }

        val note = when (category) {
            IrreversibleCategory.PAYMENT -> "This may spend money or complete a purchase."
            IrreversibleCategory.DELETE -> "This may permanently delete or remove an item."
            IrreversibleCategory.SEND_OR_PUBLISH -> "This will send or share information immediately."
            IrreversibleCategory.INSTALL_OR_CONFIRM -> "This action cannot be easily undone."
        }

        return ConfirmRequest(
            id = "confirm_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            appLabel = appLabel,
            summaryTitle = summaryTitle,
            fields = listOf(
                "App" to appLabel,
                "Action" to actionDescription,
                "Target" to targetDescription,
                "Note" to note,
            ),
            pendingAction = action,
            requiresBiometric = true,
        )
    }

    private fun formatAppLabel(packageName: String): String {
        if (packageName.isBlank()) return "Current App"
        if (packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true)) return "SkyDive Test Lab"
        val segment = packageName
            .split('.')
            .lastOrNull { it.isNotBlank() && it !in GENERIC_PACKAGE_SEGMENTS }
            ?: packageName.substringAfterLast('.')
        return segment
            .replace('_', ' ')
            .replace('-', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { ch -> ch.titlecase(Locale.ROOT) }
            }
            .ifBlank { "Current App" }
    }

    private enum class IrreversibleCategory {
        PAYMENT,
        DELETE,
        SEND_OR_PUBLISH,
        INSTALL_OR_CONFIRM,
    }

    companion object {
        private const val MIN_VISIBLE_LUMA = 2.0
        private const val OWN_PACKAGE_NAME = "com.skydive.mobile"

        private val SECURE_PACKAGE_KEYWORDS = listOf(
            "bank",
            "wallet",
            "vaultbank",
            "authenticator",
            "keepass",
            "bitwarden",
            "1password",
            "lastpass",
            "dashlane",
            "authy",
        )

        private val CURRENCY_SYMBOLS = listOf("$", "€", "£", "₹")

        private val PAYMENT_REGEX = Regex(
            "\\b(pay|payment|transfer|buy|purchase|checkout|order|wire|withdraw)\\b",
        )
        private val DELETE_REGEX = Regex(
            "\\b(delete|remove|erase|uninstall|discard|clear all)\\b",
        )
        private val SEND_PUBLISH_REGEX = Regex(
            "\\b(send|publish|post|submit|tweet|reply)\\b",
        )
        private val INSTALL_CONFIRM_REGEX = Regex(
            "\\b(install|confirm|approve|authorize)\\b",
        )

        private val GENERIC_PACKAGE_SEGMENTS = setOf("com", "org", "net", "io", "android", "apps", "app", "mobile")
    }
}
