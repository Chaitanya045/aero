package com.skydive.mobile.core.model

import com.skydive.mobile.core.perception.AccessibilityTraversalGuard
import kotlinx.serialization.Serializable

@Serializable
data class UiNode(
    val id: Int,
    val text: String = "",
    val contentDesc: String = "",
    val viewId: String = "",
    val className: String = "",
    val bounds: UiRect,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val isPassword: Boolean = false,
    val isSensitive: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val hint: String = "",
    val stateDesc: String = "",
    val windowLayer: Int = 0,
    val windowType: String = "APPLICATION",
    val uid: String = "",
) {
    val displayLabel: String
        get() = when {
            text.isNotBlank() -> text.trim()
            contentDesc.isNotBlank() -> contentDesc.trim()
            hint.isNotBlank() -> hint.trim()
            viewId.isNotBlank() -> viewId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }
}

data class ScreenFingerprint(
    val packageName: String,
    val nodeDigest: Long,
    val frameHash: Long?,
)

data class ScreenSnapshot(
    val generation: Long,
    val timestampMs: Long,
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<UiNode>,
    val jpegBytes: ByteArray? = null,
    val meanLuma: Double? = null,
    val frameHash: Long? = null,
    val isSecureScreen: Boolean = false,
    val overlayExclusionBounds: List<UiRect> = emptyList(),
    val degraded: Boolean = false,
    val piiRedactionRects: List<UiRect> = emptyList(),
) {
    fun fingerprint(): ScreenFingerprint {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        fun mix(value: Long) {
            h = (h xor value) * 1099511628211L
        }
        fun mixStr(s: String) {
            for (ch in s) mix(ch.code.toLong())
        }
        mixStr(packageName)
        nodes.take(48).forEach { n ->
            mixStr(n.displayLabel.take(40))
            mix((n.bounds.centerX / 16).toLong())
            mix((n.bounds.centerY / 16).toLong())
            mix(if (n.checked) 1L else 0L)
            mix(if (n.clickable) 2L else 0L)
        }
        return ScreenFingerprint(
            packageName = packageName,
            nodeDigest = h,
            frameHash = frameHash,
        )
    }

    fun toCompactTreePrompt(maxNodes: Int = 48): String = buildString {
        append("Package: ").append(packageName)
            .append(" (").append(screenWidth).append('x').append(screenHeight).append(")\n")
        nodes.take(maxNodes).forEach { n ->
            append('[').append(n.id).append("] ")
            if (n.editable) append("INPUT ")
            else if (n.clickable) append("BTN ")
            else if (n.scrollable) append("SCROLL ")
            append('"').append(n.displayLabel.take(60)).append('"')
            append(" @(").append(n.bounds.left).append(',').append(n.bounds.top)
                .append(',').append(n.bounds.right).append(',').append(n.bounds.bottom).append(')')
            if (n.checkable) append(if (n.checked) " [ON]" else " [OFF]")
            append('\n')
        }
    }

    /**
     * Priority-budgeted tree prompt (72 interactive + 24 semantic context) using unified
     * `0..999` normalized coordinates via [AccessibilityTraversalGuard].
     */
    fun toPriorityTreePrompt(
        maxInteractive: Int = AccessibilityTraversalGuard.DEFAULT_MAX_INTERACTIVE,
        maxContext: Int = AccessibilityTraversalGuard.DEFAULT_MAX_CONTEXT,
    ): String = AccessibilityTraversalGuard().formatPriorityTreePrompt(
        snapshot = this,
        maxInteractive = maxInteractive,
        maxContext = maxContext,
    )
}
