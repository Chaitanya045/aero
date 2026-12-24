package com.skydive.mobile.core.model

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
) {
    val displayLabel: String
        get() = when {
            text.isNotBlank() -> text.trim()
            contentDesc.isNotBlank() -> contentDesc.trim()
            viewId.isNotBlank() -> viewId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }
}

data class ScreenSnapshot(
    val generation: Long,
    val timestampMs: Long,
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<UiNode>,
    val jpegBytes: ByteArray? = null,
    val meanLuma: Double? = null,
    val isSecureScreen: Boolean = false,
    val overlayExclusionBounds: List<UiRect> = emptyList(),
) {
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
}
