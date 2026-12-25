package com.skydive.mobile.core.model

import android.content.Context

/**
 * Decouples Android OS system services from the TYPE_ACCESSIBILITY_OVERLAY UI layer.
 */
interface OverlayRenderer {
    fun attach(windowContext: Context)
    fun detach()
    fun renderSnapshot(snapshot: SessionSnapshot)
    fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String)
    fun showDryRunPreview(bounds: UiRect, label: String)
    fun clearHighlights()
    fun currentInteractiveBounds(): List<UiRect>
    suspend fun <T> withOverlaySuspended(
        settleMs: Long = 35L,
        block: suspend () -> T,
    ): T = block()
}
