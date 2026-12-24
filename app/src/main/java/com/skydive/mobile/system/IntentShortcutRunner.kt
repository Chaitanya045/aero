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
import java.util.Locale

/**
 * ToolCUA-style fast Android Intent launcher that bypasses multi-step launcher navigation.
 */
class IntentShortcutRunner(
    private val context: Context,
) {
    fun openApp(appName: String, deepLinkUri: String? = null): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()

        if (!deepLinkUri.isNullOrBlank()) {
            val trimmed = deepLinkUri.trim()
            val uriIntent = if (trimmed.startsWith("android.") || !trimmed.contains(':')) {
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

        val raw = appName.trim()
        val normalized = raw.lowercase(Locale.US)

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

        // Fast-path: Display Settings
        if (normalized == "display settings" || (normalized.contains("display") && normalized.contains("settings"))) {
            val displayIntent = Intent(Settings.ACTION_DISPLAY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (tryStart(displayIntent)) {
                ActionResult(true, "Opened Display Settings", elapsedSince(startedAt))
            } else {
                ActionResult(false, "Unable to launch Display Settings", elapsedSince(startedAt))
            }
        }

        // Fast-path: System Settings
        if (normalized == "settings" || normalized == "system settings") {
            val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (tryStart(settingsIntent)) {
                ActionResult(true, "Opened Settings", elapsedSince(startedAt))
            } else {
                ActionResult(false, "Unable to launch Settings", elapsedSince(startedAt))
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

        // Generic installed app resolution via launcher activities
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
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }

        var startsWithMatch: ResolveInfo? = null
        var containsMatch: ResolveInfo? = null

        for (info in candidates) {
            val labelLower = info.loadLabel(pm)?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val pkgLower = info.activityInfo?.packageName?.lowercase(Locale.US).orEmpty()
            if (labelLower == queryLower || pkgLower == queryLower) {
                return info
            }
            if (startsWithMatch == null && labelLower.startsWith(queryLower)) {
                startsWithMatch = info
            }
            if (containsMatch == null && (labelLower.contains(queryLower) || pkgLower.contains(queryLower))) {
                containsMatch = info
            }
        }
        return startsWithMatch ?: containsMatch
    }

    private fun tryStart(intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun elapsedSince(startedAtMs: Long): Long =
        (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)

    companion object {
        private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val FIXTURE_ACTIVITY_CLASS = "com.skydive.mobile.ui.FixtureActivity"
    }
}
