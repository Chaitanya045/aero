package com.skydive.mobile.system

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.safety.PiiRedactor
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

sealed interface DeepLinkValidationResult {
    data class Allowed(
        val normalizedUri: String,
        val isSettingsAction: Boolean,
    ) : DeepLinkValidationResult

    data class Blocked(
        val reason: String,
    ) : DeepLinkValidationResult
}

/**
 * ToolCUA-style fast Android Intent launcher that bypasses multi-step launcher navigation,
 * supports YouTube search, Chrome/web URLs, Android Settings panels, fuzzy installed-app matching,
 * user-confirmed sensitive deep links (`upi:`, `tel:`, `sms:`, `mailto:`), and installed-app
 * vocabulary extraction for STT biasing.
 */
class IntentShortcutRunner(
    private val context: Context,
    private val deepLinkDispatcher: ((uriOrAction: String, isSettingsAction: Boolean, preferredPackage: String?) -> Boolean)? = null,
) {
    @Volatile
    private var cachedAppNames: List<String> = emptyList()

    @Volatile
    private var cachedAppNamesAtMs: Long = 0L

    fun openApp(
        appName: String,
        deepLinkUri: String? = null,
        userConfirmed: Boolean = false,
        biometricVerified: Boolean = false,
    ): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val raw = appName.trim()
        val normalized = raw.lowercase(Locale.US)

        if (!deepLinkUri.isNullOrBlank()) {
            val validation = validateDeepLink(
                uriOrAction = deepLinkUri,
                userConfirmed = userConfirmed,
                biometricVerified = biometricVerified,
            )
            val allowed = when (validation) {
                is DeepLinkValidationResult.Allowed -> validation
                is DeepLinkValidationResult.Blocked -> {
                    return ActionResult(
                        succeeded = false,
                        message = validation.reason,
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }

            val trimmed = allowed.normalizedUri
            val lower = trimmed.lowercase(Locale.US)
            val preferYoutube = normalized.contains("youtube") || lower.contains("youtube.com")
            val preferChrome = normalized.contains("chrome")

            if (deepLinkDispatcher != null) {
                val preferredPkg = when {
                    !allowed.isSettingsAction && (lower.startsWith("http://") || lower.startsWith("https://")) && preferYoutube -> YOUTUBE_PACKAGE
                    !allowed.isSettingsAction && (lower.startsWith("http://") || lower.startsWith("https://")) && preferChrome -> CHROME_PACKAGE
                    else -> null
                }
                val ok = deepLinkDispatcher.invoke(trimmed, allowed.isSettingsAction, preferredPkg)
                return ActionResult(
                    succeeded = ok,
                    message = if (ok) "Opened deep link $trimmed" else "Unable to launch deep link $trimmed",
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            if (!allowed.isSettingsAction && (lower.startsWith("http://") || lower.startsWith("https://"))) {
                if (preferYoutube) {
                    val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                        setPackage(YOUTUBE_PACKAGE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (tryStart(ytIntent)) {
                        return ActionResult(true, "Opened YouTube", elapsedSince(startedAt))
                    }
                }
                if (preferChrome) {
                    val chromeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                        setPackage(CHROME_PACKAGE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (tryStart(chromeIntent)) {
                        return ActionResult(true, "Opened in Chrome", elapsedSince(startedAt))
                    }
                }
            }

            val uriIntent = if (allowed.isSettingsAction) {
                Intent(trimmed)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(trimmed))
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(uriIntent)) {
                return ActionResult(
                    succeeded = true,
                    message = "Opened deep link $trimmed",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }

        if (normalized.isEmpty()) {
            return ActionResult(
                succeeded = false,
                message = "App name is empty",
                dispatchMs = elapsedSince(startedAt),
            )
        }

        // Fast-path: Test Lab / FixtureActivity
        if (normalized == "test lab" || normalized == "fixture" || normalized == "aero test lab" || normalized == "skydive test lab") {
            val fixtureIntent = Intent().apply {
                setClassName(context.packageName, FIXTURE_ACTIVITY_CLASS)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (tryStart(fixtureIntent)) {
                ActionResult(true, "Opened AERO Test Lab", elapsedSince(startedAt))
            } else {
                ActionResult(false, "Unable to launch AERO Test Lab", elapsedSince(startedAt))
            }
        }

        // Fast-path: Android Settings panels (validated through strict deep-link/settings gate).
        resolveSettingsPanel(normalized)?.let { (action, label) ->
            val validation = validateDeepLink(
                uriOrAction = action,
                userConfirmed = userConfirmed,
                biometricVerified = biometricVerified,
            )
            val allowed = when (validation) {
                is DeepLinkValidationResult.Allowed -> validation
                is DeepLinkValidationResult.Blocked -> {
                    return ActionResult(
                        succeeded = false,
                        message = validation.reason,
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }
            if (deepLinkDispatcher != null) {
                val ok = deepLinkDispatcher.invoke(allowed.normalizedUri, true, null)
                return ActionResult(
                    succeeded = ok,
                    message = if (ok) "Opened $label" else "Unable to launch $label",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
            val settingsIntent = Intent(allowed.normalizedUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(settingsIntent)) {
                return ActionResult(true, "Opened $label", elapsedSince(startedAt))
            }
            if (allowed.normalizedUri != Settings.ACTION_SETTINGS) {
                val fallbackSettings = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStart(fallbackSettings)) {
                    return ActionResult(true, "Opened Settings", elapsedSince(startedAt))
                }
            }
            return ActionResult(false, "Unable to launch $label", elapsedSince(startedAt))
        }

        // Fast-path: YouTube / YouTube search deep link
        extractYoutubeQuery(raw, normalized)?.let { query ->
            if (query.isNotBlank()) {
                val searchUri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                val ytAppIntent = Intent(Intent.ACTION_VIEW, searchUri).apply {
                    setPackage(YOUTUBE_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStart(ytAppIntent)) {
                    return ActionResult(true, "Opened YouTube search for \"$query\"", elapsedSince(startedAt))
                }
                val browserFallback = Intent(Intent.ACTION_VIEW, searchUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStart(browserFallback)) {
                    return ActionResult(true, "Opened YouTube search for \"$query\"", elapsedSince(startedAt))
                }
            } else {
                val ytLaunch = context.packageManager.getLaunchIntentForPackage(YOUTUBE_PACKAGE)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (ytLaunch != null && tryStart(ytLaunch)) {
                    return ActionResult(true, "Opened YouTube", elapsedSince(startedAt))
                }
            }
        }

        // Fast-path: Chrome / Browser URLs
        extractBrowserUrl(raw, normalized)?.let { (url, preferChrome) ->
            val parsedUri = Uri.parse(url)
            if (preferChrome) {
                val chromeIntent = Intent(Intent.ACTION_VIEW, parsedUri).apply {
                    setPackage(CHROME_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStart(chromeIntent)) {
                    return ActionResult(true, "Opened $url in Chrome", elapsedSince(startedAt))
                }
            }
            val viewIntent = Intent(Intent.ACTION_VIEW, parsedUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(viewIntent)) {
                return ActionResult(true, "Opened $url", elapsedSince(startedAt))
            }
        }

        // Fast-path: Maps / Google Maps (with optional inline query like "maps coffee near me")
        val mapsQuery = extractMapsQuery(raw, normalized)
        if (mapsQuery != null) {
            val uri = if (mapsQuery.isNotBlank()) {
                Uri.parse("geo:0,0?q=${Uri.encode(mapsQuery)}")
            } else {
                Uri.parse("geo:0,0")
            }
            val googleMapsIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(GOOGLE_MAPS_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(googleMapsIntent)) {
                return ActionResult(
                    succeeded = true,
                    message = if (mapsQuery.isNotBlank()) "Opened Google Maps for \"$mapsQuery\"" else "Opened Google Maps",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
            val genericMapsIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(genericMapsIntent)) {
                return ActionResult(
                    succeeded = true,
                    message = if (mapsQuery.isNotBlank()) "Opened Maps for \"$mapsQuery\"" else "Opened Maps",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }

        // Generic installed app resolution via launcher activities (with fuzzy matching).
        val match = findLauncherActivity(normalized)
        if (match != null) {
            val pkg = match.activityInfo.packageName
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(pkg, match.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val label = match.loadLabel(context.packageManager)?.toString().orEmpty().ifBlank { pkg }
            return if (tryStart(launchIntent)) {
                ActionResult(true, "Opened $label", elapsedSince(startedAt))
            } else {
                ActionResult(false, "Failed to start $label ($pkg)", elapsedSince(startedAt))
            }
        }

        return ActionResult(
            succeeded = false,
            message = "No installed app matched \"$raw\"",
            dispatchMs = elapsedSince(startedAt),
        )
    }

    /**
     * Returns up to [limit] distinct launcher app display names for STT vocabulary biasing.
     * Results are cached briefly to avoid repeated PackageManager queries on every utterance.
     */
    fun listTopAppNames(limit: Int = 30): List<String> {
        val safeLimit = limit.coerceIn(1, 60)
        val nowMs = SystemClock.elapsedRealtime()
        val cached = cachedAppNames
        if (cached.isNotEmpty() && (nowMs - cachedAppNamesAtMs) < APP_LIST_CACHE_TTL_MS) {
            return cached.take(safeLimit)
        }

        val resolved = runCatching {
            val pm = context.packageManager
            val candidates = queryLauncherActivities(pm)
            val seen = LinkedHashSet<String>()
            for (info in candidates) {
                val pkg = info.activityInfo?.packageName.orEmpty()
                if (pkg == context.packageName) continue
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.length in 2..32) {
                    seen.add(label)
                }
            }
            seen.sortedWith(
                compareByDescending<String> { it.lowercase(Locale.US) in PRIORITY_STT_APPS }
                    .thenBy { it.lowercase(Locale.US) },
            )
        }.getOrDefault(emptyList())

        if (resolved.isNotEmpty()) {
            cachedAppNames = resolved
            cachedAppNamesAtMs = nowMs
        }
        return resolved.take(safeLimit)
    }

    private fun resolveSettingsPanel(normalized: String): Pair<String, String>? = when {
        normalized == "display settings" || (normalized.contains("display") && normalized.contains("settings")) ->
            Settings.ACTION_DISPLAY_SETTINGS to "Display Settings"
        normalized == "wifi" || normalized == "wi-fi" || normalized == "wifi settings" || normalized == "wi-fi settings" ->
            Settings.ACTION_WIFI_SETTINGS to "Wi-Fi Settings"
        normalized == "bluetooth" || normalized == "bluetooth settings" ->
            Settings.ACTION_BLUETOOTH_SETTINGS to "Bluetooth Settings"
        normalized == "sound settings" || normalized == "volume settings" || (normalized.contains("sound") && normalized.contains("settings")) ->
            Settings.ACTION_SOUND_SETTINGS to "Sound Settings"
        normalized == "battery settings" || (normalized.contains("battery") && normalized.contains("settings")) ->
            Settings.ACTION_BATTERY_SAVER_SETTINGS to "Battery Settings"
        normalized == "accessibility settings" || (normalized.contains("accessibility") && normalized.contains("settings")) ->
            Settings.ACTION_ACCESSIBILITY_SETTINGS to "Accessibility Settings"
        normalized == "storage settings" || (normalized.contains("storage") && normalized.contains("settings")) ->
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS to "Storage Settings"
        normalized == "location settings" || (normalized.contains("location") && normalized.contains("settings")) ->
            Settings.ACTION_LOCATION_SOURCE_SETTINGS to "Location Settings"
        normalized == "privacy settings" || (normalized.contains("privacy") && normalized.contains("settings")) ->
            Settings.ACTION_PRIVACY_SETTINGS to "Privacy Settings"
        normalized == "security settings" || (normalized.contains("security") && normalized.contains("settings")) ->
            Settings.ACTION_SECURITY_SETTINGS to "Security Settings"
        normalized == "app settings" || normalized == "apps settings" || normalized == "application settings" ->
            Settings.ACTION_APPLICATION_SETTINGS to "App Settings"
        normalized == "developer options" || normalized == "developer settings" || (normalized.contains("developer") && normalized.contains("settings")) ->
            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to "Developer Options"
        normalized == "device admin" || normalized == "device admin settings" || normalized == "device administrator" ->
            "android.settings.DEVICE_ADMIN_SETTINGS" to "Device Admin Settings"
        normalized == "settings" || normalized == "system settings" ->
            Settings.ACTION_SETTINGS to "Settings"
        else -> null
    }

    private fun extractYoutubeQuery(raw: String, normalized: String): String? = when {
        normalized == "youtube" || normalized == "you tube" -> ""
        normalized.startsWith("youtube search ") -> raw.substring("youtube search ".length).trim()
        normalized.startsWith("youtube search:") -> raw.substring("youtube search:".length).trim()
        normalized.startsWith("youtube ") -> raw.substring("youtube ".length).trim()
        normalized.startsWith("youtube:") -> raw.substring("youtube:".length).trim()
        normalized.startsWith("search youtube for ") -> raw.substring("search youtube for ".length).trim()
        normalized.startsWith("search youtube ") -> raw.substring("search youtube ".length).trim()
        else -> null
    }

    private fun extractBrowserUrl(raw: String, normalized: String): Pair<String, Boolean>? {
        val preferChrome = normalized.startsWith("chrome ") || normalized.startsWith("chrome:")
        val candidate = when {
            normalized.startsWith("chrome ") -> raw.substring("chrome ".length).trim()
            normalized.startsWith("chrome:") -> raw.substring("chrome:".length).trim()
            else -> raw
        }
        val lower = candidate.lowercase(Locale.US)
        return when {
            lower.startsWith("https://") || lower.startsWith("http://") -> candidate to preferChrome
            lower.startsWith("www.") && !lower.contains(' ') -> "https://$candidate" to preferChrome
            preferChrome && DOMAIN_PATTERN.matches(lower) -> "https://$candidate" to true
            !preferChrome && DOMAIN_PATTERN.matches(lower) -> "https://$candidate" to false
            else -> null
        }
    }

    private fun extractMapsQuery(raw: String, normalized: String): String? = when {
        normalized == "maps" || normalized == "google maps" -> ""
        normalized.startsWith("google maps ") -> raw.substring("google maps ".length).trim()
        normalized.startsWith("google maps:") -> raw.substring("google maps:".length).trim()
        normalized.startsWith("maps ") -> raw.substring("maps ".length).trim()
        normalized.startsWith("maps:") -> raw.substring("maps:".length).trim()
        else -> null
    }

    private fun findLauncherActivity(queryLower: String): ResolveInfo? {
        val pm = context.packageManager
        val candidates = queryLauncherActivities(pm)
        val compactQuery = compactKey(queryLower)
        val queryTokens = queryLower.split(TOKEN_SPLIT_REGEX).filter { it.isNotBlank() }

        var bestInfo: ResolveInfo? = null
        var bestScore = Int.MAX_VALUE

        for (info in candidates) {
            val labelLower = info.loadLabel(pm)?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val pkgLower = info.activityInfo?.packageName?.lowercase(Locale.US).orEmpty()
            val compactLabel = compactKey(labelLower)

            val score = when {
                labelLower == queryLower || pkgLower == queryLower -> 0
                compactQuery.isNotEmpty() && compactLabel == compactQuery -> 1
                labelLower.startsWith(queryLower) -> 10 + (labelLower.length - queryLower.length).coerceAtLeast(0)
                compactQuery.isNotEmpty() && compactLabel.startsWith(compactQuery) ->
                    20 + (compactLabel.length - compactQuery.length).coerceAtLeast(0)
                queryTokens.size > 1 && queryTokens.all { tok -> labelLower.contains(tok) || pkgLower.contains(tok) } ->
                    30 + labelLower.length
                labelLower.contains(queryLower) -> 40 + labelLower.length
                pkgLower.contains(compactQuery.ifEmpty { queryLower }) -> 50 + pkgLower.length
                compactQuery.length >= 4 && compactLabel.isNotEmpty() -> {
                    val maxDist = if (compactQuery.length >= 7) 2 else 1
                    val dist = boundedLevenshtein(compactQuery, compactLabel, maxDist)
                    if (dist <= maxDist) 70 + dist * 10 + abs(compactLabel.length - compactQuery.length) else Int.MAX_VALUE
                }
                else -> Int.MAX_VALUE
            }

            if (score < bestScore) {
                bestScore = score
                bestInfo = info
                if (bestScore == 0) return bestInfo
            }
        }
        return bestInfo
    }

    private fun queryLauncherActivities(pm: PackageManager): List<ResolveInfo> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }
    }

    private fun compactKey(input: String): String =
        input.filter { it.isLetterOrDigit() }

    private fun boundedLevenshtein(a: String, b: String, maxDistance: Int): Int {
        if (abs(a.length - b.length) > maxDistance) return maxDistance + 1
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                val cell = min(
                    min(prev[j] + 1, curr[j - 1] + 1),
                    prev[j - 1] + cost,
                )
                curr[j] = cell
                if (cell < rowMin) rowMin = cell
            }
            if (rowMin > maxDistance) return maxDistance + 1
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[b.length]
    }

    private fun tryStart(intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun elapsedSince(startedAtMs: Long): Long =
        (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)

    companion object {
        private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        private const val CHROME_PACKAGE = "com.android.chrome"
        private const val FIXTURE_ACTIVITY_CLASS = "com.skydive.mobile.ui.FixtureActivity"
        private const val APP_LIST_CACHE_TTL_MS = 60_000L

        private val TOKEN_SPLIT_REGEX = Regex("[\\s._-]+")
        private val DOMAIN_PATTERN = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+(/\\S*)?$")
        private val STRICT_SETTINGS_ACTION_PATTERN = Regex("^android\\.settings\\.[A-Z0-9_]+$")

        private val SAFE_SETTINGS_ACTIONS = setOf(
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

        /**
         * Validates a deep-link URI or Android Settings action with strict injection defense:
         * - Rejects control characters, whitespace, invisible/BiDi chars, `;reboot`, and
         *   always-dangerous schemes (`intent:`, `javascript:`, `file:`, `content:`, `android.intent.action.*`).
         * - Enforces strict `^android\.settings\.[A-Z0-9_]+$` regex on settings actions.
         * - Allows benign `https://`, `http://`, `geo:`, and safe `android.settings.*` actions directly.
         * - Allows sensitive `tel:`, `sms:`, `smsto:`, `mailto:` ONLY when [userConfirmed] is `true`.
         * - Allows `upi:` and privileged `android.settings.*` actions ONLY when both
         *   [userConfirmed] and [biometricVerified] are `true`.
         */
        fun validateDeepLink(
            uriOrAction: String,
            userConfirmed: Boolean = false,
            biometricVerified: Boolean = false,
        ): DeepLinkValidationResult {
            if (uriOrAction.any { it.isISOControl() }) {
                return DeepLinkValidationResult.Blocked("Blocked control characters in URI")
            }
            val trimmed = uriOrAction.trim()
            if (trimmed.isEmpty()) {
                return DeepLinkValidationResult.Blocked("Empty deep link URI")
            }
            if (trimmed.any { it.isWhitespace() }) {
                return DeepLinkValidationResult.Blocked("Blocked whitespace in URI")
            }
            if (PiiRedactor.stripInvisibleChars(trimmed) != trimmed) {
                return DeepLinkValidationResult.Blocked("Blocked invisible obfuscation characters in URI")
            }

            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("intent:") ||
                lower.startsWith("javascript:") ||
                lower.startsWith("file:") ||
                lower.startsWith("content:") ||
                lower.startsWith("android.intent.")
            ) {
                return DeepLinkValidationResult.Blocked("Blocked unsafe URI scheme")
            }

            if (lower.startsWith("https://") || lower.startsWith("http://")) {
                return if (hasValidHttpHost(trimmed)) {
                    DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = false)
                } else {
                    DeepLinkValidationResult.Blocked("Blocked malformed HTTP URL")
                }
            }

            if (lower.startsWith("geo:")) {
                return if (trimmed.length > 4) {
                    DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = false)
                } else {
                    DeepLinkValidationResult.Blocked("Blocked empty geo URI")
                }
            }

            if (lower.startsWith("android.settings.")) {
                if (!STRICT_SETTINGS_ACTION_PATTERN.matches(trimmed)) {
                    return DeepLinkValidationResult.Blocked("Blocked malformed or injected Android settings action")
                }
                val suffix = trimmed.removePrefix("android.settings.")
                if (suffix in SAFE_SETTINGS_ACTIONS) {
                    return DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = true)
                }
                return if (userConfirmed && biometricVerified) {
                    DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = true)
                } else {
                    DeepLinkValidationResult.Blocked("Confirmation required for privileged Android settings action")
                }
            }

            if (lower.startsWith("upi:")) {
                if (trimmed.length <= 4 || trimmed.contains(';')) {
                    return DeepLinkValidationResult.Blocked("Blocked malformed UPI URI")
                }
                return if (userConfirmed && biometricVerified) {
                    DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = false)
                } else {
                    DeepLinkValidationResult.Blocked("Biometric confirmation required for payment URI")
                }
            }

            if (lower.startsWith("tel:") ||
                lower.startsWith("sms:") ||
                lower.startsWith("smsto:") ||
                lower.startsWith("mailto:")
            ) {
                val payload = trimmed.substringAfter(':', "")
                if (payload.isEmpty() || payload.contains(';')) {
                    return DeepLinkValidationResult.Blocked("Blocked malformed sensitive URI")
                }
                return if (userConfirmed) {
                    DeepLinkValidationResult.Allowed(trimmed, isSettingsAction = false)
                } else {
                    DeepLinkValidationResult.Blocked("User confirmation required for sensitive URI scheme")
                }
            }

            return DeepLinkValidationResult.Blocked("Blocked unsafe URI scheme")
        }

        /**
         * Allowlist check for deepLinkUri before firing ACTION_VIEW or settings Intent actions.
         */
        fun isSafeDeepLink(
            uriOrAction: String,
            userConfirmed: Boolean = false,
            biometricVerified: Boolean = false,
        ): Boolean = validateDeepLink(uriOrAction, userConfirmed, biometricVerified) is DeepLinkValidationResult.Allowed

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

        private val PRIORITY_STT_APPS = setOf(
            "youtube", "chrome", "gmail", "maps", "google maps", "whatsapp", "spotify",
            "instagram", "messages", "phone", "settings", "camera", "photos", "calendar",
            "clock", "calculator", "uber", "slack", "telegram", "discord", "netflix",
            "amazon", "drive", "docs", "contacts",
        )
    }
}
