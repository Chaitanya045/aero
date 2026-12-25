package com.skydive.mobile.core.model

import kotlinx.serialization.Serializable

@Serializable
data class UiRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
}

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

sealed interface UiAction {
    val intentReason: String

    data class Tap(
        val x: Int,
        val y: Int,
        val nodeId: Int? = null,
        val label: String = "",
        override val intentReason: String = "Tap target",
    ) : UiAction

    data class ClickNode(
        val nodeId: Int,
        val label: String = "",
        override val intentReason: String = "Click target node",
    ) : UiAction

    data class LongPress(
        val x: Int,
        val y: Int,
        val durationMs: Long = 650L,
        override val intentReason: String = "Long press target",
    ) : UiAction

    data class Swipe(
        val startX: Int,
        val startY: Int,
        val endX: Int,
        val endY: Int,
        val durationMs: Long = 280L,
        override val intentReason: String = "Swipe screen",
    ) : UiAction

    data class Scroll(
        val direction: ScrollDirection,
        val amountFraction: Float = 0.55f,
        override val intentReason: String = "Scroll screen",
    ) : UiAction

    data class ScrollNode(
        val nodeId: Int,
        val direction: ScrollDirection,
        override val intentReason: String = "Scroll container",
    ) : UiAction

    data class TypeText(
        val text: String,
        val submit: Boolean = false,
        val targetNodeId: Int? = null,
        override val intentReason: String = "Enter text",
    ) : UiAction

    data class HideKeyboard(
        override val intentReason: String = "Hide on-screen keyboard",
    ) : UiAction

    data class RefreshWebView(
        override val intentReason: String = "Refresh web content",
    ) : UiAction

    data class Remember(
        val note: String,
        override val intentReason: String = "Save working note",
    ) : UiAction

    data class OpenApp(
        val appName: String,
        val deepLinkUri: String? = null,
        override val intentReason: String = "Open app",
    ) : UiAction

    data class GoBack(
        override val intentReason: String = "Navigate back",
    ) : UiAction

    data class GoHome(
        override val intentReason: String = "Go to Home screen",
    ) : UiAction

    data class GuideHighlight(
        val bounds: UiRect,
        val label: String,
        val spokenHint: String,
        override val intentReason: String = "Highlight target for user",
    ) : UiAction

    data class Wait(
        val durationMs: Long = 1000L,
        override val intentReason: String = "Wait for screen to settle",
    ) : UiAction

    data class AskUser(
        val question: String,
        override val intentReason: String = question,
    ) : UiAction

    data class FinishTask(
        val summary: String,
        override val intentReason: String = summary,
    ) : UiAction

    data class SpeakOnly(
        val message: String,
        override val intentReason: String = "Reply to user",
    ) : UiAction

    data class Stop(
        val reason: String = "User requested stop",
        override val intentReason: String = "Stop assistant",
    ) : UiAction
}
