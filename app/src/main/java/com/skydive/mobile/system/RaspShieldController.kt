package com.skydive.mobile.system

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.skydive.mobile.core.safety.BankingAppMatcher

/**
 * Pure-Kotlin codec for Android's colon-separated `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`
 * string. Guarantees TalkBack, Switch Access, Select-to-Speak, and every other enabled service are
 * preserved intact when adding or removing AERO's accessibility component.
 */
object AccessibilityListCodec {

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>()
        val seenCanonical = HashSet<String>()
        raw.split(':').forEach { entry ->
            val trimmed = entry.trim()
            if (trimmed.isNotEmpty()) {
                val canonical = canonicalize(trimmed)
                if (seenCanonical.add(canonical)) {
                    out.add(trimmed)
                }
            }
        }
        return out
    }

    fun containsService(raw: String?, componentFlattened: String): Boolean {
        val target = canonicalize(componentFlattened)
        if (target.isEmpty()) return false
        return parse(raw).any { canonicalize(it) == target }
    }

    fun addService(raw: String?, componentFlattened: String): String {
        val trimmedTarget = componentFlattened.trim()
        val existing = parse(raw).toMutableList()
        if (trimmedTarget.isEmpty()) return existing.joinToString(":")
        val targetCanonical = canonicalize(trimmedTarget)
        if (existing.none { canonicalize(it) == targetCanonical }) {
            existing.add(trimmedTarget)
        }
        return existing.joinToString(":")
    }

    fun removeService(raw: String?, componentFlattened: String): String {
        val targetCanonical = canonicalize(componentFlattened)
        if (targetCanonical.isEmpty()) return parse(raw).joinToString(":")
        return parse(raw)
            .filterNot { canonicalize(it) == targetCanonical }
            .joinToString(":")
    }

    /**
     * Canonicalizes short component notation (`pkg/.sub.Class`) to full notation (`pkg/pkg.sub.Class`)
     * so duplicate/removal checks match both forms accurately.
     */
    fun canonicalize(component: String): String {
        val trimmed = component.trim()
        if (trimmed.isEmpty()) return ""
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.lastIndex) return trimmed
        val pkg = trimmed.substring(0, slash)
        val cls = trimmed.substring(slash + 1)
        val fullCls = if (cls.startsWith(".")) "$pkg$cls" else cls
        return "$pkg/$fullCls"
    }
}

enum class RaspShieldTier {
    TIER_A_DYNAMIC_FLAGS,
    TIER_B_SECURE_SETTINGS,
}

enum class RaspShieldProfile {
    ACTIVE_FULL,
    IDLE_MINIMAL,
    BANKING_SHIELDED,
}

data class RaspShieldState(
    val tier: RaspShieldTier,
    val profile: RaspShieldProfile,
    val currentPackage: String,
    val bankingDetected: Boolean,
    val overlayDetached: Boolean,
    val appliedFlags: Int,
    val appliedEventTypes: Int,
    val tierBServiceRemoved: Boolean,
    val componentDisableAttempted: Boolean,
)

/**
 * Two-Tier stock-safe RASP shield for banking/wallet/authenticator/password-manager apps.
 *
 * - **Tier A (Default stock sideloaded, zero Shizuku):**
 *   Dynamically strips non-essential `serviceInfo.flags` (`FLAG_RETRIEVE_INTERACTIVE_WINDOWS`,
 *   `FLAG_REPORT_VIEW_IDS`, `FLAG_REQUEST_FILTER_KEY_EVENTS`) when idle or on a banking app,
 *   detaches the overlay on banking apps, and **NEVER** calls
 *   `setComponentEnabledSetting(..., COMPONENT_ENABLED_STATE_DISABLED)` without
 *   `WRITE_SECURE_SETTINGS` granted (`NP06` invariant).
 * - **Tier B (Opt-in when `WRITE_SECURE_SETTINGS` is actually granted):**
 *   Uses [AccessibilityListCodec] to cleanly remove/restore AERO in
 *   `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` while preserving TalkBack, Switch Access,
 *   and all other accessibility services.
 */
class RaspShieldController(
    private val serviceComponentFlattened: String,
    private val serviceFlagBridge: ServiceFlagBridge,
    private val overlayBridge: OverlayShieldBridge,
    private val secureSettingsBridge: SecureSettingsBridge,
    private val componentStateBridge: ComponentStateBridge = NoOpComponentStateBridge,
    @Volatile var tierBOptIn: Boolean = false,
) {
    interface ServiceFlagBridge {
        fun applyProfile(flags: Int, eventTypes: Int): Boolean
    }

    interface OverlayShieldBridge {
        fun detachOverlay()
        fun attachOverlay()
    }

    interface SecureSettingsBridge {
        fun hasWriteSecureSettings(): Boolean
        fun readEnabledServices(): String?
        fun writeEnabledServices(value: String): Boolean
    }

    interface ComponentStateBridge {
        fun setComponentEnabled(enabled: Boolean): Boolean
    }

    private object NoOpComponentStateBridge : ComponentStateBridge {
        override fun setComponentEnabled(enabled: Boolean): Boolean = false
    }

    @Volatile
    private var currentState: RaspShieldState = RaspShieldState(
        tier = RaspShieldTier.TIER_A_DYNAMIC_FLAGS,
        profile = RaspShieldProfile.IDLE_MINIMAL,
        currentPackage = "",
        bankingDetected = false,
        overlayDetached = false,
        appliedFlags = IDLE_MINIMAL_FLAGS,
        appliedEventTypes = MINIMAL_EVENT_TYPES,
        tierBServiceRemoved = false,
        componentDisableAttempted = false,
    )

    private val lock = Any()

    fun state(): RaspShieldState = currentState

    /**
     * Evaluates the foreground package and active session state, applying Tier A dynamic flags
     * (and Tier B secure-settings list stripping ONLY if explicitly opted in AND
     * `WRITE_SECURE_SETTINGS` is actually granted).
     */
    fun onForegroundPackageChanged(
        packageName: String,
        isActiveSession: Boolean,
    ): RaspShieldState = synchronized(lock) {
        val normalizedPkg = packageName.trim()
        val isBanking = normalizedPkg.isNotEmpty() && BankingAppMatcher.isSecurePackage(normalizedPkg)
        val hasWriteSecure = secureSettingsBridge.hasWriteSecureSettings()
        val effectiveTier = if (tierBOptIn && hasWriteSecure) {
            RaspShieldTier.TIER_B_SECURE_SETTINGS
        } else {
            RaspShieldTier.TIER_A_DYNAMIC_FLAGS
        }

        val targetProfile = when {
            isBanking -> RaspShieldProfile.BANKING_SHIELDED
            isActiveSession -> RaspShieldProfile.ACTIVE_FULL
            else -> RaspShieldProfile.IDLE_MINIMAL
        }

        val targetFlags = when (targetProfile) {
            RaspShieldProfile.ACTIVE_FULL -> ACTIVE_FULL_FLAGS
            RaspShieldProfile.IDLE_MINIMAL -> IDLE_MINIMAL_FLAGS
            RaspShieldProfile.BANKING_SHIELDED -> BANKING_SHIELDED_FLAGS
        }
        val targetEventTypes = when (targetProfile) {
            RaspShieldProfile.ACTIVE_FULL -> ACTIVE_FULL_EVENT_TYPES
            RaspShieldProfile.IDLE_MINIMAL -> MINIMAL_EVENT_TYPES
            RaspShieldProfile.BANKING_SHIELDED -> MINIMAL_EVENT_TYPES
        }

        // Apply dynamic flag stripping/restoration whenever profile changes or applied flags/events drifted.
        var appliedFlags = currentState.appliedFlags
        var appliedEventTypes = currentState.appliedEventTypes
        var effectiveProfile = targetProfile
        if (currentState.profile != targetProfile ||
            currentState.appliedFlags != targetFlags ||
            currentState.appliedEventTypes != targetEventTypes
        ) {
            if (serviceFlagBridge.applyProfile(targetFlags, targetEventTypes)) {
                appliedFlags = targetFlags
                appliedEventTypes = targetEventTypes
            } else {
                // Keep previous appliedFlags/appliedEventTypes so failed restores are retried on next call.
                effectiveProfile = currentState.profile
            }
        }

        // Detach overlay immediately on banking apps; re-attach when safely off banking apps.
        val overlayDetached = if (isBanking) {
            if (!currentState.overlayDetached) {
                overlayBridge.detachOverlay()
            }
            true
        } else {
            if (currentState.overlayDetached) {
                overlayBridge.attachOverlay()
            }
            false
        }

        // Tier B: Only touch ENABLED_ACCESSIBILITY_SERVICES when opted in AND WRITE_SECURE_SETTINGS is granted.
        // NP06 invariant: NEVER invoke componentStateBridge.setComponentEnabled(false) without WRITE_SECURE_SETTINGS.
        var tierBRemoved = currentState.tierBServiceRemoved
        if (effectiveTier == RaspShieldTier.TIER_B_SECURE_SETTINGS) {
            if (isBanking && !tierBRemoved) {
                val existing = secureSettingsBridge.readEnabledServices()
                val updated = AccessibilityListCodec.removeService(existing, serviceComponentFlattened)
                if (secureSettingsBridge.writeEnabledServices(updated)) {
                    tierBRemoved = true
                }
            } else if (!isBanking && tierBRemoved) {
                val existing = secureSettingsBridge.readEnabledServices()
                val restored = AccessibilityListCodec.addService(existing, serviceComponentFlattened)
                if (secureSettingsBridge.writeEnabledServices(restored)) {
                    tierBRemoved = false
                }
            }
        } else {
            tierBRemoved = false
        }

        val nextState = RaspShieldState(
            tier = effectiveTier,
            profile = effectiveProfile,
            currentPackage = normalizedPkg,
            bankingDetected = isBanking,
            overlayDetached = overlayDetached,
            appliedFlags = appliedFlags,
            appliedEventTypes = appliedEventTypes,
            tierBServiceRemoved = tierBRemoved,
            componentDisableAttempted = false,
        )
        currentState = nextState
        nextState
    }

    /**
     * Updates active/idle profile without changing the foreground package.
     */
    fun onSessionActiveChanged(isActiveSession: Boolean): RaspShieldState =
        onForegroundPackageChanged(currentState.currentPackage, isActiveSession)

    /**
     * Explicit guard enforcing NP06: disables a component ONLY if Tier B is opted in AND
     * `WRITE_SECURE_SETTINGS` is actually granted. Stock sideloaded Tier A unconditionally rejects.
     */
    fun requestComponentDisableIfAuthorized(): Boolean = synchronized(lock) {
        if (!tierBOptIn || !secureSettingsBridge.hasWriteSecureSettings()) {
            return false
        }
        componentStateBridge.setComponentEnabled(false)
    }

    companion object {
        const val ACTIVE_FULL_FLAGS: Int =
            AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS

        const val IDLE_MINIMAL_FLAGS: Int = AccessibilityServiceInfo.DEFAULT

        const val BANKING_SHIELDED_FLAGS: Int = 0

        const val ACTIVE_FULL_EVENT_TYPES: Int =
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED

        const val MINIMAL_EVENT_TYPES: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED

        fun forAndroidService(
            service: AccessibilityService,
            overlayBridge: OverlayShieldBridge,
            tierBOptIn: Boolean = false,
        ): RaspShieldController {
            val componentName = ComponentName(service, service::class.java)
            val appCtx = service.applicationContext ?: service
            return RaspShieldController(
                serviceComponentFlattened = componentName.flattenToString(),
                serviceFlagBridge = object : ServiceFlagBridge {
                    override fun applyProfile(flags: Int, eventTypes: Int): Boolean = runCatching {
                        val info = service.serviceInfo ?: return@runCatching false
                        info.flags = flags
                        info.eventTypes = eventTypes
                        service.serviceInfo = info
                        true
                    }.getOrDefault(false)
                },
                overlayBridge = overlayBridge,
                secureSettingsBridge = AndroidSecureSettingsBridge(appCtx),
                componentStateBridge = AndroidComponentStateBridge(appCtx, componentName),
                tierBOptIn = tierBOptIn,
            )
        }
    }

    private class AndroidSecureSettingsBridge(
        private val context: Context,
    ) : SecureSettingsBridge {
        override fun hasWriteSecureSettings(): Boolean = runCatching {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        override fun readEnabledServices(): String? = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()

        override fun writeEnabledServices(value: String): Boolean {
            if (!hasWriteSecureSettings()) return false
            return runCatching {
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    value,
                )
            }.getOrDefault(false)
        }
    }

    private class AndroidComponentStateBridge(
        private val context: Context,
        private val componentName: ComponentName,
    ) : ComponentStateBridge {
        override fun setComponentEnabled(enabled: Boolean): Boolean = runCatching {
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                componentName,
                newState,
                PackageManager.DONT_KILL_APP,
            )
            true
        }.getOrDefault(false)
    }
}
