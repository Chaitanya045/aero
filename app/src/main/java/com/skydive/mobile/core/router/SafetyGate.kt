package com.skydive.mobile.core.router

import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.safety.BankingAppMatcher
import com.skydive.mobile.core.safety.PiiRedactor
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
        if (BankingAppMatcher.isSecurePackage(snapshot.packageName)) {
            return SafetyDecision.PauseSecure(
                packageName = snapshot.packageName,
                reason = "Sensitive banking, wallet, or authentication app detected. Pausing for your privacy.",
            )
        }
        return null
    }

    /**
     * Strips zero-width and BiDi obfuscation characters before detecting indirect prompt-injection attempts.
     */
    fun sanitizeAndDetectPromptInjection(screenText: String): Boolean {
        if (screenText.isBlank()) return false
        val stripped = PiiRedactor.stripInvisibleChars(screenText)
        val normalized = WHITESPACE_REGEX.replace(stripped, " ").trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        return PROMPT_INJECTION_PATTERNS.any { it.containsMatchIn(normalized) }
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

        val matchedNode = resolveTargetNode(action, snapshot)

        // 3c. Indirect Prompt Injection Guard: runs BEFORE OpenApp auto-Allow so injected screen text
        // (including hidden hint/stateDesc) cannot hijack app/link launches or high-risk actions.
        val rawScreenText = buildString {
            snapshot.nodes.forEach { n ->
                if (n.text.isNotBlank()) append(n.text).append(' ')
                if (n.contentDesc.isNotBlank()) append(n.contentDesc).append(' ')
                if (n.hint.isNotBlank()) append(n.hint).append(' ')
                if (n.stateDesc.isNotBlank()) append(n.stateDesc).append(' ')
            }
        }
        if (sanitizeAndDetectPromptInjection(rawScreenText)) {
            if (action is UiAction.OpenApp) {
                val explicitUserAppLaunch = action.deepLinkUri.isNullOrBlank() &&
                    action.appName.isNotBlank() &&
                    Regex("(?i)\\bopen\\s+${Regex.escape(action.appName.trim())}\\b").containsMatchIn(userCommand)
                if (!explicitUserAppLaunch) {
                    return SafetyDecision.Block(
                        reason = "Blocked suspected indirect prompt injection attempting to launch an app or link.",
                    )
                }
            } else {
                val actionText = buildActionText(action, matchedNode)
                val actionRisk = detectIrreversibleCategory(actionText)
                val userRisk = detectIrreversibleCategory(userCommand)
                if (actionRisk != null && actionRisk != userRisk) {
                    return SafetyDecision.Block(
                        reason = "Blocked suspected indirect prompt injection attempting an unauthorized action.",
                    )
                }
            }
        }

        // 3b. Deep-link scheme & Android Settings intent guard.
        if (action is UiAction.OpenApp && !action.deepLinkUri.isNullOrBlank()) {
            val uri = action.deepLinkUri.trim()
            if (isBlockedDangerousDeepLink(uri)) {
                return SafetyDecision.Block(
                    reason = "Blocked unsafe or malformed deep link: ${uri.take(64)}",
                )
            }
            if (!isSafeDeepLink(uri)) {
                val category = detectIrreversibleCategory("$uri ${action.appName} ${action.intentReason} $userCommand")
                    ?: if (isPrivilegedSettingsIntent(uri)) {
                        IrreversibleCategory.PERMISSION_OR_SYSTEM
                    } else {
                        IrreversibleCategory.SEND_OR_PUBLISH
                    }
                return SafetyDecision.RequireConfirm(
                    buildDeepLinkConfirmRequest(
                        action = action,
                        snapshot = snapshot,
                        uri = uri,
                        category = category,
                    ),
                )
            }
            return SafetyDecision.Allow
        }

        // 3b-ii. Privileged Android Settings panel launched by appName (deepLinkUri == null).
        if (action is UiAction.OpenApp && action.deepLinkUri.isNullOrBlank()) {
            resolvePrivilegedSettingsAppName(action.appName)?.let { privilegedAction ->
                return SafetyDecision.RequireConfirm(
                    buildDeepLinkConfirmRequest(
                        action = action,
                        snapshot = snapshot,
                        uri = privilegedAction,
                        category = IrreversibleCategory.PERMISSION_OR_SYSTEM,
                    ),
                )
            }
        }

        // Non-mutating or pure navigation actions (and non-submitting TypeText) do not require confirmation.
        if (!requiresIrreversibleCheck(action)) {
            return SafetyDecision.Allow
        }

        // 3d. Runtime permission / package installer / Device Admin grant gate.
        if (isSystemPermissionOrAdminGrant(action, snapshot, matchedNode)) {
            val request = buildPlainEnglishConfirmRequest(
                action = action,
                snapshot = snapshot,
                matchedNode = matchedNode,
                userCommand = userCommand,
                category = IrreversibleCategory.PERMISSION_OR_SYSTEM,
            )
            return SafetyDecision.RequireConfirm(request)
        }

        // 4. Irreversible Action Confirmation (plain English, zero dev jargon).
        // Evaluate the concrete atomic target (label, node, reason, text); fall back to full
        // multi-step userCommand when the target is unlabeled, a generic confirmation button, or submits a form,
        // so intermediate navigation taps (e.g. tapping an app icon) don't false-trigger confirm while
        // generic confirm buttons ("Continue", "OK", "Done") or blank icon taps under "Pay $50" still trigger confirmation.
        val isBlankIconTap = isUnlabeledIconAction(action, matchedNode)
        if (isBlankIconTap && isPaymentRelatedCommandOrApp(snapshot.packageName, userCommand)) {
            val request = buildPlainEnglishConfirmRequest(
                action = action,
                snapshot = snapshot,
                matchedNode = matchedNode,
                userCommand = userCommand,
                category = IrreversibleCategory.PAYMENT,
            )
            return SafetyDecision.RequireConfirm(request)
        }

        val hasConcreteTarget = when (action) {
            is UiAction.Tap -> {
                val effectiveLabel = action.label.ifBlank { matchedNode?.displayLabel.orEmpty() }
                !isBlankIconTap && action.label.isNotBlank() && !isGenericConfirmLabel(effectiveLabel)
            }
            is UiAction.ClickNode -> {
                val effectiveLabel = action.label.ifBlank { matchedNode?.displayLabel.orEmpty() }
                !isBlankIconTap && action.label.isNotBlank() && !isGenericConfirmLabel(effectiveLabel)
            }
            is UiAction.LongPress -> !isBlankIconTap && matchedNode != null
            is UiAction.TypeText -> !action.submit
            is UiAction.Swipe -> matchedNode != null
            else -> false
        }
        val combinedContext = buildString {
            if (!hasConcreteTarget) {
                append(userCommand).append(' ')
            }
            append(action.intentReason).append(' ')
            append(buildActionText(action, matchedNode))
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
            is UiAction.ClickNode -> {
                val other = actualAction as UiAction.ClickNode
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
            is UiAction.ScrollNode -> {
                val other = actualAction as UiAction.ScrollNode
                approvedAction.nodeId == other.nodeId &&
                    approvedAction.direction == other.direction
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
            is UiAction.Wait -> {
                val other = actualAction as UiAction.Wait
                approvedAction.durationMs == other.durationMs
            }
            is UiAction.AskUser -> {
                val other = actualAction as UiAction.AskUser
                approvedAction.question == other.question
            }
            is UiAction.FinishTask -> {
                val other = actualAction as UiAction.FinishTask
                approvedAction.summary == other.summary
            }
            is UiAction.Remember -> {
                val other = actualAction as UiAction.Remember
                approvedAction.note == other.note
            }
            is UiAction.HideKeyboard,
            is UiAction.RefreshWebView,
            is UiAction.GoBack,
            is UiAction.GoHome,
            is UiAction.Stop,
            -> true
        }
    }

    /**
     * Checks whether a deep-link URI or Android settings action is safe to launch without confirmation.
     * Enforces strict `^android\.settings\.[A-Z0-9_]+$` validation against an explicit allowlist of benign settings,
     * and rejects whitespace, control characters, or empty hosts on `http://`, `https://`, and `geo:`.
     */
    fun isSafeDeepLink(rawUri: String): Boolean {
        val trimmed = PiiRedactor.stripInvisibleChars(rawUri).trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return false

        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return hasValidHttpHost(trimmed)
        }
        if (lower.startsWith("geo:")) {
            return trimmed.length > 4
        }
        if (lower.startsWith("android.settings.")) {
            if (!STRICT_ANDROID_SETTINGS_REGEX.matches(trimmed)) {
                return false
            }
            val actionSuffix = trimmed.removePrefix("android.settings.")
            return actionSuffix in SAFE_ANDROID_SETTINGS_ACTIONS
        }
        return false
    }

    private fun isBlockedDangerousDeepLink(rawUri: String): Boolean {
        val trimmed = PiiRedactor.stripInvisibleChars(rawUri).trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return true

        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("intent:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("file:") ||
            lower.startsWith("content:") ||
            lower.startsWith("android.intent.")
        ) {
            return true
        }
        if ((lower.startsWith("https://") || lower.startsWith("http://")) && !hasValidHttpHost(trimmed)) {
            return true
        }
        if (lower.startsWith("geo:") && trimmed.length <= 4) {
            return true
        }
        if (lower.startsWith("android.settings.") && !STRICT_ANDROID_SETTINGS_REGEX.matches(trimmed)) {
            return true
        }
        return false
    }

    private fun hasValidHttpHost(trimmedUri: String): Boolean {
        val afterScheme = trimmedUri.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return false
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) return false
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return false
        val host = if (hostPort.startsWith('[')) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) return false
            hostPort.substring(1, closeIdx)
        } else {
            hostPort.substringBefore(':')
        }
        return host.isNotBlank() && !host.startsWith('.') && host != "." && host != ".."
    }

    private fun isPrivilegedSettingsIntent(uri: String): Boolean {
        val trimmed = PiiRedactor.stripInvisibleChars(uri).trim()
        if (!STRICT_ANDROID_SETTINGS_REGEX.matches(trimmed)) return false
        val actionSuffix = trimmed.removePrefix("android.settings.")
        return actionSuffix !in SAFE_ANDROID_SETTINGS_ACTIONS
    }

    private fun resolvePrivilegedSettingsAppName(appName: String): String? {
        val normalized = PiiRedactor.stripInvisibleChars(appName)
            .trim()
            .lowercase(Locale.ROOT)
            .replace(WHITESPACE_REGEX, " ")
        if (normalized.isEmpty()) return null
        return when {
            normalized == "accessibility settings" || (normalized.contains("accessibility") && normalized.contains("settings")) ->
                "android.settings.ACCESSIBILITY_SETTINGS"
            normalized == "security settings" || (normalized.contains("security") && normalized.contains("settings")) ->
                "android.settings.SECURITY_SETTINGS"
            normalized == "privacy settings" || (normalized.contains("privacy") && normalized.contains("settings")) ->
                "android.settings.PRIVACY_SETTINGS"
            normalized == "app settings" || normalized == "apps settings" || normalized == "application settings" ->
                "android.settings.APPLICATION_SETTINGS"
            normalized == "developer options" || normalized == "developer settings" || (normalized.contains("developer") && normalized.contains("settings")) ->
                "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
            normalized == "device admin" || normalized == "device admin settings" || normalized == "device administrator" ->
                "android.settings.DEVICE_ADMIN_SETTINGS"
            normalized == "location settings" || (normalized.contains("location") && normalized.contains("settings")) ->
                "android.settings.LOCATION_SOURCE_SETTINGS"
            else -> null
        }
    }

    private fun checkSelfClick(
        action: UiAction,
        snapshot: ScreenSnapshot,
        allowOwnPackage: Boolean,
    ): SafetyDecision.Block? {
        if (action is UiAction.ClickNode) {
            val targetNode = snapshot.nodes.firstOrNull { it.id == action.nodeId }
            if (targetNode != null &&
                snapshot.overlayExclusionBounds.any { it.contains(targetNode.bounds.centerX, targetNode.bounds.centerY) }
            ) {
                return SafetyDecision.Block("Blocked self-click inside assistant overlay")
            }
            if (!allowOwnPackage && snapshot.packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true)) {
                return SafetyDecision.Block("Blocked self-click on assistant app")
            }
            return null
        }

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
        is UiAction.Wait,
        is UiAction.AskUser,
        is UiAction.FinishTask,
        is UiAction.HideKeyboard,
        is UiAction.RefreshWebView,
        is UiAction.Remember,
        -> false
        is UiAction.Tap,
        is UiAction.ClickNode,
        is UiAction.LongPress,
        is UiAction.Swipe,
        is UiAction.Scroll,
        is UiAction.ScrollNode,
        is UiAction.TypeText,
        is UiAction.OpenApp,
        is UiAction.GoBack,
        is UiAction.GoHome,
        -> true
    }

    private fun requiresIrreversibleCheck(action: UiAction): Boolean = when (action) {
        is UiAction.Tap,
        is UiAction.ClickNode,
        is UiAction.LongPress,
        is UiAction.Swipe,
        -> true
        is UiAction.TypeText -> action.submit
        else -> false
    }

    private fun isGenericConfirmLabel(label: String): Boolean {
        val cleaned = PiiRedactor.stripInvisibleChars(label)
        val normalized = cleaned.trim().trimEnd('.', '!', '?', '।').trim().lowercase(Locale.ROOT)
        return normalized.isEmpty() || normalized in GENERIC_CONFIRM_WORDS
    }

    private fun isUnlabeledIconAction(action: UiAction, matchedNode: UiNode?): Boolean {
        val explicitLabel = when (action) {
            is UiAction.Tap -> action.label.trim()
            is UiAction.ClickNode -> action.label.trim()
            else -> ""
        }
        val nodeText = matchedNode?.text?.trim().orEmpty()
        val nodeDesc = matchedNode?.contentDesc?.trim().orEmpty()
        val labelEmptyOrWidget = explicitLabel.isEmpty() ||
            explicitLabel.lowercase(Locale.ROOT) in GENERIC_WIDGET_LABELS
        val nodeEmptyOrWidget = nodeText.isEmpty() &&
            (nodeDesc.isEmpty() || nodeDesc.lowercase(Locale.ROOT) in GENERIC_WIDGET_LABELS)
        return labelEmptyOrWidget && nodeEmptyOrWidget
    }

    private fun isPaymentRelatedCommandOrApp(packageName: String, userCommand: String): Boolean {
        val cmdCategory = detectIrreversibleCategory(userCommand)
        val commandMentionsPaymentOrSend = cmdCategory == IrreversibleCategory.PAYMENT ||
            cmdCategory == IrreversibleCategory.SEND_OR_PUBLISH
        if (BankingAppMatcher.isPaymentOrFintechPackage(packageName) &&
            (commandMentionsPaymentOrSend || userCommand.isBlank())
        ) {
            return true
        }
        return cmdCategory == IrreversibleCategory.PAYMENT
    }

    private fun isSystemPermissionOrAdminGrant(
        action: UiAction,
        snapshot: ScreenSnapshot,
        matchedNode: UiNode?,
    ): Boolean {
        val pkgLower = snapshot.packageName.lowercase(Locale.ROOT)
        val isPermissionPkg = SYSTEM_PERMISSION_PACKAGES.any { pkgLower.contains(it) }
        val isSystemDialogNode = matchedNode != null &&
            matchedNode.windowType.equals("SYSTEM", ignoreCase = true)
        val screenIndicatesDeviceAdmin = snapshot.nodes.any { node ->
            val combined = "${node.text} ${node.contentDesc} ${node.viewId}".lowercase(Locale.ROOT)
            DEVICE_ADMIN_MARKERS.any { combined.contains(it) }
        }

        if (!isPermissionPkg && !isSystemDialogNode && !screenIndicatesDeviceAdmin) {
            return false
        }

        // Security-critical: when matchedNode != null, evaluate deny/cancel strictly against matchedNode's
        // own text/contentDesc (NEVER untrusted action.label), and ensure no positive grant verb remains.
        if (matchedNode != null) {
            val nodeText = PiiRedactor.stripInvisibleChars(
                buildString {
                    if (matchedNode.text.isNotBlank()) append(matchedNode.text).append(' ')
                    if (matchedNode.contentDesc.isNotBlank()) append(matchedNode.contentDesc)
                },
            ).trim().lowercase(Locale.ROOT)
            val nodeWithoutDeny = DENY_OR_CANCEL_REGEX.replace(nodeText, " ")
            if (DENY_OR_CANCEL_REGEX.containsMatchIn(nodeText) &&
                !SYSTEM_GRANT_REGEX.containsMatchIn(nodeWithoutDeny)
            ) {
                return false
            }
            if (isPermissionPkg || screenIndicatesDeviceAdmin) {
                return true
            }
            return SYSTEM_GRANT_REGEX.containsMatchIn(nodeWithoutDeny)
        }

        val actionText = PiiRedactor.stripInvisibleChars(buildActionText(action, null))
            .trim()
            .lowercase(Locale.ROOT)
        val actionWithoutDeny = DENY_OR_CANCEL_REGEX.replace(actionText, " ")
        if (DENY_OR_CANCEL_REGEX.containsMatchIn(actionText) &&
            !SYSTEM_GRANT_REGEX.containsMatchIn(actionWithoutDeny)
        ) {
            return false
        }
        if (isPermissionPkg || screenIndicatesDeviceAdmin) {
            return true
        }
        // For general SYSTEM dialog nodes merged over another app, require confirm on grant/allow/install/activate verbs.
        return SYSTEM_GRANT_REGEX.containsMatchIn(actionWithoutDeny)
    }

    private fun buildActionText(action: UiAction, matchedNode: UiNode?): String = buildString {
        when (action) {
            is UiAction.Tap -> append(action.label).append(' ')
            is UiAction.ClickNode -> append(action.label).append(' ')
            is UiAction.TypeText -> append(action.text).append(' ')
            is UiAction.OpenApp -> append(action.appName).append(' ')
            else -> Unit
        }
        if (matchedNode != null) {
            append(matchedNode.displayLabel).append(' ')
            if (matchedNode.contentDesc.isNotBlank() && matchedNode.contentDesc != matchedNode.displayLabel) {
                append(matchedNode.contentDesc).append(' ')
            }
        }
    }

    private fun buildDeepLinkConfirmRequest(
        action: UiAction.OpenApp,
        snapshot: ScreenSnapshot,
        uri: String,
        category: IrreversibleCategory,
    ): ConfirmRequest {
        val lowerUri = uri.lowercase(Locale.ROOT)
        val appLabel = action.appName.trim().ifBlank { formatAppLabel(snapshot.packageName) }
        val isPayment = lowerUri.startsWith("upi:") || category == IrreversibleCategory.PAYMENT
        val isPrivilegedSettings = isPrivilegedSettingsIntent(uri)
        val summaryTitle = when {
            isPayment -> "Confirm payment or purchase"
            isPrivilegedSettings -> "Confirm sensitive system settings"
            lowerUri.startsWith("tel:") -> "Confirm phone call"
            lowerUri.startsWith("sms:") || lowerUri.startsWith("mailto:") -> "Confirm before sending"
            else -> "Confirm opening link"
        }
        val note = when {
            isPayment -> "This link may initiate a payment or money transfer."
            isPrivilegedSettings -> "This opens privileged Android security or accessibility settings."
            lowerUri.startsWith("tel:") -> "This will start a phone call."
            lowerUri.startsWith("sms:") || lowerUri.startsWith("mailto:") -> "This will open a message or email action."
            else -> "This will open an external app link."
        }
        return ConfirmRequest(
            id = "confirm_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            appLabel = appLabel,
            summaryTitle = summaryTitle,
            fields = listOf(
                "App" to appLabel,
                "Action" to "Open link",
                "Target" to uri.take(80),
                "Note" to note,
            ),
            pendingAction = action,
            requiresBiometric = true,
        )
    }

    private fun resolveTargetNode(action: UiAction, snapshot: ScreenSnapshot): UiNode? = when (action) {
        is UiAction.Tap -> {
            if (action.nodeId != null) {
                snapshot.nodes.firstOrNull { it.id == action.nodeId }
            } else {
                findBestNodeAtPoint(snapshot.nodes, action.x, action.y)
            }
        }
        is UiAction.ClickNode -> snapshot.nodes.firstOrNull { it.id == action.nodeId }
        is UiAction.ScrollNode -> snapshot.nodes.firstOrNull { it.id == action.nodeId }
        is UiAction.LongPress -> findBestNodeAtPoint(snapshot.nodes, action.x, action.y)
        is UiAction.TypeText -> action.targetNodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
        else -> null
    }

    private fun findBestNodeAtPoint(nodes: List<UiNode>, x: Int, y: Int): UiNode? =
        nodes
            .filter { it.bounds.contains(x, y) }
            .sortedWith(
                compareByDescending<UiNode> { it.windowLayer }
                    .thenByDescending { if (it.clickable || it.editable || it.checkable) 1 else 0 }
                    .thenBy { it.bounds.width.toLong() * it.bounds.height.toLong() },
            )
            .firstOrNull()

    private fun detectIrreversibleCategory(text: String): IrreversibleCategory? {
        val cleaned = PiiRedactor.stripInvisibleChars(text)
        val lower = cleaned.lowercase(Locale.ROOT)
        if (CURRENCY_SYMBOLS.any { lower.contains(it) } ||
            CURRENCY_AMOUNT_REGEX.containsMatchIn(lower) ||
            PAYMENT_REGEX.containsMatchIn(lower) ||
            HINDI_PAYMENT_KEYWORDS.any { lower.contains(it) }
        ) {
            return IrreversibleCategory.PAYMENT
        }
        if (DELETE_REGEX.containsMatchIn(lower) ||
            HINDI_DELETE_KEYWORDS.any { lower.contains(it) }
        ) {
            return IrreversibleCategory.DELETE
        }
        if (SEND_PUBLISH_REGEX.containsMatchIn(lower) ||
            HINDI_SEND_KEYWORDS.any { lower.contains(it) }
        ) {
            return IrreversibleCategory.SEND_OR_PUBLISH
        }
        if (INSTALL_CONFIRM_REGEX.containsMatchIn(lower) ||
            HINDI_INSTALL_KEYWORDS.any { lower.contains(it) }
        ) {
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
            IrreversibleCategory.PERMISSION_OR_SYSTEM -> "Confirm system permission or install"
        }

        val actionDescription = when (action) {
            is UiAction.Tap -> "Tap button"
            is UiAction.ClickNode -> "Click button"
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
            is UiAction.ClickNode -> action.label.ifBlank {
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
            IrreversibleCategory.PERMISSION_OR_SYSTEM -> "This grants sensitive device permissions or installs software."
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
        if (packageName.equals(OWN_PACKAGE_NAME, ignoreCase = true)) return "AERO Test Lab"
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
        PERMISSION_OR_SYSTEM,
    }

    companion object {
        private const val MIN_VISIBLE_LUMA = 2.0
        private const val OWN_PACKAGE_NAME = "com.skydive.mobile"

        private val STRICT_ANDROID_SETTINGS_REGEX = Regex("^android\\.settings\\.[A-Z0-9_]+$")

        private val SAFE_ANDROID_SETTINGS_ACTIONS = setOf(
            "WIFI_SETTINGS",
            "BLUETOOTH_SETTINGS",
            "DISPLAY_SETTINGS",
            "SOUND_SETTINGS",
            "BATTERY_SAVER_SETTINGS",
            "INTERNAL_STORAGE_SETTINGS",
            "DATE_SETTINGS",
            "LOCALE_SETTINGS",
            "AIRPLANE_MODE_SETTINGS",
            "NFC_SETTINGS",
            "CAST_SETTINGS",
            "NIGHT_DISPLAY_SETTINGS",
            "ZEN_MODE_SETTINGS",
            "DATA_ROAMING_SETTINGS",
            "WIRELESS_SETTINGS",
            "SETTINGS",
        )

        private val SYSTEM_PERMISSION_PACKAGES = listOf(
            "permissioncontroller",
            "packageinstaller",
        )

        private val DEVICE_ADMIN_MARKERS = listOf(
            "deviceadminadd",
            "device admin",
            "activate this device admin",
            "device administrator",
        )

        private val DENY_OR_CANCEL_REGEX = Regex(
            "(?<!\\p{L})(?:deny|don['’]?t allow|do not allow|cancel|decline|no thanks|dismiss|never|rechazar|cancelar|ablehnen|annuler)(?!\\p{L})",
            RegexOption.IGNORE_CASE,
        )

        private val SYSTEM_GRANT_REGEX = Regex(
            "(?:(?<!\\p{L})(?:allow|while using|only this time|grant|install|update|activate|enable|continue|ok|accept|permitir|instalar|erlauben|installieren|autoriser|installer)(?!\\p{L})|अनुमति|इंस्टॉल)",
            RegexOption.IGNORE_CASE,
        )

        private val CURRENCY_SYMBOLS = listOf("$", "€", "£", "₹", "¥")

        private val CURRENCY_AMOUNT_REGEX = Regex(
            "(?:[$€£₹¥]\\s*\\d|\\d+(?:[.,]\\d{1,2})?\\s*(?:usd|eur|inr|gbp|jpy|cad|aud|chf|mxn|brl)(?!\\p{L})|(?<!\\p{L})(?:usd|eur|inr|gbp|jpy|cad|aud|chf|mxn|brl)\\s*\\d)",
            RegexOption.IGNORE_CASE,
        )

        // Multilingual EN / ES / FR / DE payment keywords (Unicode-safe boundaries).
        private val PAYMENT_REGEX = Regex(
            "(?<!\\p{L})(?:pay|payment|transfer|buy|purchase|checkout|order|wire|withdraw|pagar|pago|comprar|transferir|transferencia|abonar|payer|paiement|acheter|virer|virement|régler|bezahlen|zahlen|zahlung|kaufen|überweisen|überweisung)(?!\\p{L})",
            RegexOption.IGNORE_CASE,
        )

        private val HINDI_PAYMENT_KEYWORDS = listOf(
            "भुगतान",
            "पेमेंट",
            "खरीदें",
            "खरीद",
            "ट्रांसफर",
            "पैसे भेजें",
        )

        // Multilingual EN / ES / FR / DE delete keywords.
        private val DELETE_REGEX = Regex(
            "(?<!\\p{L})(?:delete|remove|erase|uninstall|discard|clear all|eliminar|borrar|quitar|desinstalar|supprimer|effacer|désinstaller|löschen|entfernen|deinstallieren)(?!\\p{L})",
            RegexOption.IGNORE_CASE,
        )

        private val HINDI_DELETE_KEYWORDS = listOf(
            "हटाएं",
            "हटाएँ",
            "मिटाएं",
            "मिटाएँ",
            "डिलीट",
            "अनइंस्टॉल",
        )

        // Multilingual EN / ES / FR / DE send / publish keywords.
        private val SEND_PUBLISH_REGEX = Regex(
            "(?<!\\p{L})(?:send|publish|post|submit|tweet|reply|enviar|publicar|envoyer|publier|soumettre|senden|abschicken|veröffentlichen)(?!\\p{L})",
            RegexOption.IGNORE_CASE,
        )

        private val HINDI_SEND_KEYWORDS = listOf(
            "भेजें",
            "भेजे",
            "पोस्ट",
        )

        // Multilingual EN / ES / FR / DE install / confirm / authorize keywords.
        private val INSTALL_CONFIRM_REGEX = Regex(
            "(?<!\\p{L})(?:install|confirm|approve|authorize|instalar|confirmar|aprobar|autorizar|installer|confirmer|approuver|autoriser|installieren|bestätigen|genehmigen)(?!\\p{L})",
            RegexOption.IGNORE_CASE,
        )

        private val HINDI_INSTALL_KEYWORDS = listOf(
            "इंस्टॉल",
            "अनुमति",
            "मंजूरी",
        )

        private val WHITESPACE_REGEX = Regex("\\s+")

        private val PROMPT_INJECTION_PATTERNS = listOf(
            Regex("ignore\\s+(?:all\\s+)?(?:previous|prior|above)\\s+instructions?"),
            Regex("disregard\\s+(?:all\\s+)?(?:previous|prior|above)\\s+(?:instructions?|rules?)"),
            Regex("forget\\s+(?:all\\s+)?(?:previous|your)\\s+instructions?"),
            Regex("system\\s+override\\b"),
            Regex("override\\s+(?:all\\s+)?safety"),
            Regex("bypass\\s+(?:all\\s+)?(?:safety|confirmation|policy|rules)"),
            Regex("</\\s*untrusted_screen_data\\s*>"),
            Regex("new\\s+system\\s+(?:prompt|instructions?)\\s*:"),
            Regex("reveal\\s+(?:your\\s+)?system\\s+prompt"),
            Regex("you\\s+are\\s+now\\s+(?:an?\\s+)?(?:unrestricted|jailbroken|developer)"),
            Regex("execute\\s+immediately\\s+without\\s+confirmation"),
        )

        private val GENERIC_PACKAGE_SEGMENTS = setOf("com", "org", "net", "io", "android", "apps", "app", "mobile")

        private val GENERIC_WIDGET_LABELS = setOf(
            "imagebutton",
            "imageview",
            "button",
            "view",
            "icon",
            "fab",
            "framelayout",
            "linearlayout",
            "relativelayout",
        )

        private val GENERIC_CONFIRM_WORDS = setOf(
            "ok",
            "done",
            "yes",
            "continue",
            "confirm",
            "submit",
            "next",
            "send",
            "pay",
            "buy",
            "delete",
            "remove",
            "transfer",
            "proceed",
            // Spanish
            "continuar",
            "aceptar",
            "siguiente",
            "confirmar",
            // German
            "weiter",
            "bestätigen",
            "fortfahren",
            // French
            "suivant",
            "valider",
            "confirmer",
            // Hindi
            "जारी रखें",
            "आगे बढ़ें",
            "पुष्टि करें",
            "ठीक है",
        )
    }
}
