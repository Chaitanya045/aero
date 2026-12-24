package com.skydive.mobile.system

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import java.io.ByteArrayOutputStream

/**
 * On-device Set-of-Mark (SoM) screenshot annotator.
 * Draws crisp high-contrast numbered bounding boxes and corner pill badges onto captured
 * screenshots so multimodal vision planners can pinpoint interactive UI targets by `[id]`.
 */
object SomAnnotator {

    private const val MAX_MARKS = 45
    private const val JPEG_QUALITY = 78
    private const val BOX_STROKE_PX = 2f
    private const val BADGE_RADIUS_PX = 4f
    private const val BADGE_STROKE_PX = 1.5f

    private val BOX_COLORS = intArrayOf(
        0xFF22D3EE.toInt(), // Cyan
        0xFFE5FE40.toInt(), // Electric Lime
        0xFFFF426F.toInt(), // Coral Crimson
        0xFFFF8744.toInt(), // Amber Orange
    )
    private const val BADGE_BG_COLOR = 0xFF0D0D0D.toInt()

    /**
     * Filters interactive nodes that do not overlap AERO's own overlay bounds, capped at [maxMarks].
     * Pure Kotlin logic suitable for JVM unit testing.
     */
    fun selectInteractiveNodes(
        nodes: List<UiNode>,
        overlayBounds: List<UiRect>,
        maxMarks: Int = MAX_MARKS,
    ): List<UiNode> {
        if (nodes.isEmpty() || maxMarks <= 0) return emptyList()
        val selected = ArrayList<UiNode>(maxMarks.coerceAtMost(nodes.size))
        for (node in nodes) {
            if (selected.size >= maxMarks) break
            val isInteractive = node.clickable || node.editable || node.checkable || node.scrollable
            if (!isInteractive) continue
            val b = node.bounds
            if (b.width <= 0 || b.height <= 0) continue
            if (overlayBounds.any { rectsOverlap(b, it) }) continue
            selected.add(node)
        }
        return selected
    }

    /**
     * Annotates [rawJpeg] with numbered Set-of-Mark bounding boxes for interactive [nodes].
     * Returns [rawJpeg] untouched on any decode/encoding error or if no interactive nodes qualify.
     */
    fun annotateJpeg(
        rawJpeg: ByteArray,
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        overlayBounds: List<UiRect> = emptyList(),
    ): ByteArray {
        if (rawJpeg.isEmpty() || nodes.isEmpty()) return rawJpeg

        val interactiveNodes = selectInteractiveNodes(nodes, overlayBounds, MAX_MARKS)
        if (interactiveNodes.isEmpty()) return rawJpeg

        return runCatching {
            val decodeOpts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, decodeOpts)
                ?: return@runCatching rawJpeg

            val bitmap = if (decoded.isMutable) {
                decoded
            } else {
                val copy = decoded.copy(Bitmap.Config.ARGB_8888, true)
                decoded.recycle()
                copy ?: return@runCatching rawJpeg
            }

            try {
                val bmpW = bitmap.width
                val bmpH = bitmap.height
                if (bmpW <= 0 || bmpH <= 0) return@runCatching rawJpeg

                val scaleX = if (screenWidth > 0) bmpW.toFloat() / screenWidth.toFloat() else 1f
                val scaleY = if (screenHeight > 0) bmpH.toFloat() / screenHeight.toFloat() else 1f

                val canvas = Canvas(bitmap)
                val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = BOX_STROKE_PX
                }
                val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = BADGE_BG_COLOR
                }
                val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = BADGE_STROKE_PX
                }

                val textSizePx = (bmpW * 0.025f).coerceIn(13f, 20f)
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textSize = textSizePx
                }
                val fontMetrics = textPaint.fontMetrics
                val textHeight = fontMetrics.descent - fontMetrics.ascent
                val padH = (textSizePx * 0.30f).coerceAtLeast(3f)
                val padV = (textSizePx * 0.16f).coerceAtLeast(2f)

                val boxRect = RectF()
                val badgeRect = RectF()

                interactiveNodes.forEachIndexed { index, node ->
                    val accent = BOX_COLORS[index % BOX_COLORS.size]
                    val left = (node.bounds.left * scaleX).coerceIn(1f, (bmpW - 2).toFloat().coerceAtLeast(1f))
                    val top = (node.bounds.top * scaleY).coerceIn(1f, (bmpH - 2).toFloat().coerceAtLeast(1f))
                    val right = (node.bounds.right * scaleX).coerceIn(left + 1f, (bmpW - 1).toFloat().coerceAtLeast(left + 1f))
                    val bottom = (node.bounds.bottom * scaleY).coerceIn(top + 1f, (bmpH - 1).toFloat().coerceAtLeast(top + 1f))

                    boxRect.set(left, top, right, bottom)
                    boxPaint.color = accent
                    canvas.drawRect(boxRect, boxPaint)

                    val label = "[${node.id}]"
                    val labelWidth = textPaint.measureText(label)
                    val badgeW = labelWidth + padH * 2f
                    val badgeH = textHeight + padV * 2f

                    val boxW = right - left
                    val boxH = bottom - top
                    val isSmallTarget = boxW < badgeW * 1.65f || boxH < badgeH * 1.65f

                    var badgeLeft = left
                    var badgeTop = top

                    if (isSmallTarget) {
                        // Place outside small icons so the icon center stays completely visible.
                        badgeTop = when {
                            top - badgeH - 1f >= 0f -> top - badgeH - 1f
                            bottom + 1f + badgeH <= bmpH.toFloat() -> bottom + 1f
                            else -> top
                        }
                        if (badgeTop == top && left - badgeW - 1f >= 0f) {
                            badgeLeft = left - badgeW - 1f
                        }
                    }

                    val maxBadgeLeft = (bmpW.toFloat() - badgeW).coerceAtLeast(0f)
                    val maxBadgeTop = (bmpH.toFloat() - badgeH).coerceAtLeast(0f)
                    badgeLeft = badgeLeft.coerceIn(0f, maxBadgeLeft)
                    badgeTop = badgeTop.coerceIn(0f, maxBadgeTop)

                    badgeRect.set(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH)
                    canvas.drawRoundRect(badgeRect, BADGE_RADIUS_PX, BADGE_RADIUS_PX, badgeFillPaint)
                    badgeBorderPaint.color = accent
                    canvas.drawRoundRect(badgeRect, BADGE_RADIUS_PX, BADGE_RADIUS_PX, badgeBorderPaint)

                    val textX = badgeLeft + padH
                    val textBaseline = badgeTop + padV - fontMetrics.ascent
                    canvas.drawText(label, textX, textBaseline, textPaint)
                }

                val out = ByteArrayOutputStream(rawJpeg.size + 8 * 1024)
                val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                if (ok && out.size() > 0) out.toByteArray() else rawJpeg
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }.getOrDefault(rawJpeg)
    }

    private fun rectsOverlap(a: UiRect, b: UiRect): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
}
