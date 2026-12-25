package com.skydive.mobile.core.perception

import com.skydive.mobile.core.model.UiRect
import java.util.Locale

/**
 * Pure-Kotlin mirror of an Android AccessibilityNodeInfo tree for deterministic
 * unit testing and zero-Android-import perception logic.
 */
data class RawUiNode(
    val identityHash: Long,
    val text: String = "",
    val contentDesc: String = "",
    val hint: String = "",
    val stateDesc: String = "",
    val viewId: String = "",
    val className: String = "",
    val packageName: String = "",
    val bounds: UiRect,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val visibleToUser: Boolean = true,
    val isPassword: Boolean = false,
    val isSensitive: Boolean = false,
    val children: List<RawUiNode> = emptyList(),
)

/**
 * Pure-Kotlin snapshot of a single AccessibilityWindowInfo.
 */
data class RawWindowSnapshot(
    val windowId: Int,
    val packageName: String,
    val windowType: String = AccessibilityRootResolver.WINDOW_TYPE_APPLICATION,
    val layer: Int = 0,
    val isActive: Boolean = false,
    val isFocused: Boolean = false,
    val root: RawUiNode? = null,
    val bounds: UiRect? = null,
)

/**
 * Multi-window resolution output in top-to-bottom z-order.
 */
data class ResolvedWindows(
    val windows: List<RawWindowSnapshot>,
    val activeAppPackageName: String,
    val topWindowPackageName: String,
    val imeVisible: Boolean,
    val imeBounds: UiRect?,
    val highestNonImeLayer: Int,
    val hasHigherLayerPopup: Boolean = false,
)

/**
 * Resolves Android multi-window snapshots into a z-ordered list of relevant windows:
 * - Keeps the active APPLICATION window.
 * - Keeps higher-layer APPLICATION popups/dialogs above the active app.
 * - Keeps relevant SYSTEM dialogs (permissioncontroller, packageinstaller, alert dialogs).
 * - Strips INPUT_METHOD (Gboard / soft keyboard) windows while tracking [imeVisible] and [imeBounds].
 * - Drops ACCESSIBILITY_OVERLAY windows so assistant overlays never pollute perception.
 */
class AccessibilityRootResolver {

    fun resolve(windows: List<RawWindowSnapshot>): ResolvedWindows {
        if (windows.isEmpty()) {
            return ResolvedWindows(
                windows = emptyList(),
                activeAppPackageName = "",
                topWindowPackageName = "",
                imeVisible = false,
                imeBounds = null,
                highestNonImeLayer = 0,
                hasHigherLayerPopup = false,
            )
        }

        var imeVisible = false
        var imeBounds: UiRect? = null

        val nonImeWindows = mutableListOf<RawWindowSnapshot>()
        for (window in windows) {
            val normalizedType = window.windowType.trim().uppercase(Locale.ROOT)
            if (isImeWindow(window, normalizedType)) {
                imeVisible = true
                val candidateBounds = window.bounds ?: window.root?.bounds
                if (candidateBounds != null && candidateBounds.width > 0 && candidateBounds.height > 0) {
                    imeBounds = candidateBounds
                }
                continue
            }
            if (normalizedType == WINDOW_TYPE_ACCESSIBILITY_OVERLAY ||
                normalizedType == WINDOW_TYPE_SPLIT_SCREEN_DIVIDER
            ) {
                continue
            }
            if (window.root == null) {
                continue
            }
            nonImeWindows.add(window)
        }

        if (nonImeWindows.isEmpty()) {
            return ResolvedWindows(
                windows = emptyList(),
                activeAppPackageName = "",
                topWindowPackageName = "",
                imeVisible = imeVisible,
                imeBounds = imeBounds,
                highestNonImeLayer = 0,
                hasHigherLayerPopup = false,
            )
        }

        val appWindows = nonImeWindows.filter {
            it.windowType.trim().uppercase(Locale.ROOT) == WINDOW_TYPE_APPLICATION
        }
        val activeAppWindow = appWindows.firstOrNull { it.isActive && it.isFocused }
            ?: appWindows.firstOrNull { it.isActive }
            ?: appWindows.maxByOrNull { it.layer }

        val activeLayer = activeAppWindow?.layer ?: Int.MIN_VALUE

        val kept = mutableListOf<RawWindowSnapshot>()
        for (window in nonImeWindows) {
            val normalizedType = window.windowType.trim().uppercase(Locale.ROOT)
            when (normalizedType) {
                WINDOW_TYPE_APPLICATION -> {
                    val isActiveWindow = activeAppWindow != null && window.windowId == activeAppWindow.windowId
                    val isHigherPopup = window.layer > activeLayer
                    val isSameLayerFocusedDialog = window.layer == activeLayer &&
                        (window.isFocused || window.isActive)
                    if (isActiveWindow || isHigherPopup || isSameLayerFocusedDialog) {
                        kept.add(window)
                    }
                }
                WINDOW_TYPE_SYSTEM -> {
                    if (isRelevantSystemDialog(window)) {
                        kept.add(window)
                    }
                }
                else -> {
                    if (window.layer >= activeLayer) {
                        kept.add(window)
                    }
                }
            }
        }

        // Top-to-bottom z-order: highest layer first, then SYSTEM dialogs ahead of same-layer app,
        // then focused, active, and finally windowId for determinism.
        val sorted = kept.sortedWith(
            compareByDescending<RawWindowSnapshot> { it.layer }
                .thenByDescending {
                    if (it.windowType.trim().uppercase(Locale.ROOT) == WINDOW_TYPE_SYSTEM) 1 else 0
                }
                .thenByDescending { if (it.isFocused) 1 else 0 }
                .thenByDescending { if (it.isActive) 1 else 0 }
                .thenByDescending { it.windowId },
        )

        val highestNonImeLayer = sorted.maxOfOrNull { it.layer } ?: 0
        val topWindow = sorted.firstOrNull()
        val hasHigherLayerPopup = activeAppWindow != null && sorted.any { w ->
            w.windowId != activeAppWindow.windowId &&
                (w.layer > activeAppWindow.layer ||
                    w.windowType.trim().uppercase(Locale.ROOT) == WINDOW_TYPE_SYSTEM)
        }

        return ResolvedWindows(
            windows = sorted,
            activeAppPackageName = activeAppWindow?.packageName ?: topWindow?.packageName.orEmpty(),
            topWindowPackageName = topWindow?.packageName.orEmpty(),
            imeVisible = imeVisible,
            imeBounds = imeBounds,
            highestNonImeLayer = highestNonImeLayer,
            hasHigherLayerPopup = hasHigherLayerPopup,
        )
    }

    private fun isImeWindow(window: RawWindowSnapshot, normalizedType: String): Boolean {
        if (normalizedType == WINDOW_TYPE_INPUT_METHOD) return true
        val pkgLower = window.packageName.lowercase(Locale.ROOT)
        return IME_PACKAGE_MARKERS.any { pkgLower.contains(it) }
    }

    private fun isRelevantSystemDialog(window: RawWindowSnapshot): Boolean {
        val pkgLower = window.packageName.lowercase(Locale.ROOT)
        if (pkgLower == "android" || ALWAYS_KEEP_SYSTEM_PACKAGES.any { pkgLower.contains(it) }) {
            return true
        }
        val root = window.root ?: return false
        if (pkgLower == "com.android.systemui" && isPureSystemBarChrome(root)) {
            return false
        }
        return hasMeaningfulContent(root)
    }

    private fun isPureSystemBarChrome(root: RawUiNode): Boolean {
        val queue = ArrayDeque<RawUiNode>()
        val seen = HashSet<Long>()
        queue.add(root)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 64) {
            val node = queue.removeFirst()
            if (!seen.add(node.identityHash)) continue
            inspected++
            val viewIdLower = node.viewId.lowercase(Locale.ROOT)
            val clsLower = node.className.lowercase(Locale.ROOT)
            if (clsLower.contains("dialog") || clsLower.contains("alert")) return false
            if (node.clickable && !SYSTEM_BAR_VIEW_IDS.any { viewIdLower.contains(it) }) {
                val label = (node.text + " " + node.contentDesc).lowercase(Locale.ROOT)
                if (label.isNotBlank() && !SYSTEM_BAR_LABELS.any { label.contains(it) }) {
                    return false
                }
            }
            for (child in node.children) {
                queue.add(child)
            }
        }
        return true
    }

    private fun hasMeaningfulContent(root: RawUiNode): Boolean {
        val queue = ArrayDeque<RawUiNode>()
        val seen = HashSet<Long>()
        queue.add(root)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 128) {
            val node = queue.removeFirst()
            if (!seen.add(node.identityHash)) continue
            inspected++
            if (node.visibleToUser &&
                (node.clickable || node.editable || node.text.isNotBlank() || node.contentDesc.isNotBlank())
            ) {
                return true
            }
            for (child in node.children) {
                queue.add(child)
            }
        }
        return false
    }

    companion object {
        const val WINDOW_TYPE_APPLICATION = "APPLICATION"
        const val WINDOW_TYPE_SYSTEM = "SYSTEM"
        const val WINDOW_TYPE_INPUT_METHOD = "INPUT_METHOD"
        const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = "ACCESSIBILITY_OVERLAY"
        const val WINDOW_TYPE_SPLIT_SCREEN_DIVIDER = "SPLIT_SCREEN_DIVIDER"

        private val IME_PACKAGE_MARKERS = listOf(
            "com.google.android.inputmethod",
            "inputmethod.latin",
            "gboard",
            "swiftkey",
            "honeyboard",
            "fleksy",
            "anysoftkeyboard",
            "openboard",
        )

        private val ALWAYS_KEEP_SYSTEM_PACKAGES = listOf(
            "permissioncontroller",
            "packageinstaller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )

        private val SYSTEM_BAR_VIEW_IDS = listOf(
            "status_bar",
            "statusbar",
            "navigation_bar",
            "navigationbar",
            "clock",
            "battery",
            "wifi",
            "mobile_combo",
            "notification_icon",
            "back",
            "home",
            "recent_apps",
        )

        private val SYSTEM_BAR_LABELS = listOf(
            "battery",
            "wi-fi",
            "wifi",
            "signal",
            "back",
            "home",
            "overview",
            "recents",
        )
    }
}
