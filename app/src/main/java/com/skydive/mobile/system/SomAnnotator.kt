package com.skydive.mobile.system

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.safety.PiiRedactor
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure-Kotlin geometry and rendering plan produced by [SomAnnotator.buildSinglePassPlan].
 * Enables deterministic JVM unit testing of 540px downscale, selective SoM gating (`4..45`),
 * and `>=8px`-padded PII redaction masks without requiring Android graphics.
 */
data class SinglePassRenderPlan(
    val outputWidth: Int,
    val outputHeight: Int,
    val scaleX: Float,
    val scaleY: Float,
    val totalInteractiveCount: Int,
    val drawSom: Boolean,
    val somNodes: List<UiNode>,
    val piiMaskRectsScaled: List<UiRect>,
)

/**
 * Single-pass on-device vision pipeline:
 * `Bitmap -> 540px resize -> selective SoM (only when 4 <= interactive <= 45) -> PiiRedactor >=8px padded opaque black masks drawn LAST -> single JPEG Q75 encode`.
 *
 * Zero double-JPEG re-encoding when fed a live [Bitmap] from API 30+ `takeScreenshot()` or
 * [ScreenCaptureService.latestRawBitmapCopy].
 */
object SomAnnotator {

    const val TARGET_MAX_WIDTH = 540
    const val MIN_SOM_INTERACTIVE = 4
    const val MAX_SOM_INTERACTIVE = 45
    const val JPEG_QUALITY = 75
    const val MIN_PII_PADDING_PX = PiiRedactor.MIN_PADDING_PX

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
        maxMarks: Int = MAX_SOM_INTERACTIVE,
    ): List<UiNode> {
        if (nodes.isEmpty() || maxMarks <= 0) return emptyList()
        val selected = ArrayList<UiNode>(maxMarks.coerceAtMost(nodes.size))
        for (node in nodes) {
            if (selected.size >= maxMarks) break
            if (!isEligibleInteractive(node, overlayBounds)) continue
            selected.add(node)
        }
        return selected
    }

    /**
     * Selective SoM predicate: draws Set-of-Mark boxes ONLY when the screen has between
     * [MIN_SOM_INTERACTIVE] (4) and [MAX_SOM_INTERACTIVE] (45) interactive targets inclusive.
     * Sparse screens (<4) stay clean and unobstructed; dense cluttered screens (>45) avoid box soup.
     */
    fun shouldDrawSom(interactiveCount: Int): Boolean =
        interactiveCount in MIN_SOM_INTERACTIVE..MAX_SOM_INTERACTIVE

    /**
     * Computes target 540px-capped output dimensions, selective SoM list, and scaled opaque-black
     * PII mask rectangles (guaranteed `>=8px` padded in screen space and outward-rounded to
     * integer output pixels so JPEG 8x8 DCT blocks never leak secret edges).
     */
    fun buildSinglePassPlan(
        sourceWidth: Int,
        sourceHeight: Int,
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        overlayBounds: List<UiRect> = emptyList(),
        piiRedactionRects: List<UiRect> = emptyList(),
        maxWidth: Int = TARGET_MAX_WIDTH,
    ): SinglePassRenderPlan {
        val safeSrcW = sourceWidth.coerceAtLeast(1)
        val safeSrcH = sourceHeight.coerceAtLeast(1)
        val safeScreenW = if (screenWidth > 0) screenWidth else safeSrcW
        val safeScreenH = if (screenHeight > 0) screenHeight else safeSrcH
        val clampedMaxW = maxWidth.coerceAtLeast(16)

        val (outW, outH) = if (safeSrcW > clampedMaxW) {
            val ratio = clampedMaxW.toDouble() / safeSrcW.toDouble()
            clampedMaxW to (safeSrcH * ratio).roundToInt().coerceAtLeast(1)
        } else {
            safeSrcW to safeSrcH
        }

        val scaleX = outW.toFloat() / safeScreenW.toFloat()
        val scaleY = outH.toFloat() / safeScreenH.toFloat()

        val allEligible = nodes.filter { isEligibleInteractive(it, overlayBounds) }
        val drawSom = shouldDrawSom(allEligible.size)
        val somNodes = if (drawSom) allEligible else emptyList()

        // Defense-in-depth: combine caller-supplied PiiRedactor rects with any password/sensitive node bounds.
        val combinedScreenMasks = ArrayList<UiRect>(piiRedactionRects.size + 4)
        combinedScreenMasks.addAll(piiRedactionRects)
        for (node in nodes) {
            if (node.isPassword || node.isSensitive) {
                val padded = padAndClampScreenRect(node.bounds, MIN_PII_PADDING_PX, safeScreenW, safeScreenH)
                if (padded.width > 0 && padded.height > 0 && padded !in combinedScreenMasks) {
                    combinedScreenMasks.add(padded)
                }
            }
        }

        val scaledMasks = combinedScreenMasks.mapNotNull { rect ->
            if (rect.width <= 0 || rect.height <= 0) return@mapNotNull null
            // Outward-round to cover every pixel touched by the padded screen-space redaction box,
            // plus enforce at least a 2px safety margin in output space for 8x8 JPEG macroblock edges.
            val left = (floor(rect.left * scaleX).toInt() - 1).coerceIn(0, outW)
            val top = (floor(rect.top * scaleY).toInt() - 1).coerceIn(0, outH)
            val right = (ceil(rect.right * scaleX).toInt() + 1).coerceIn(left, outW)
            val bottom = (ceil(rect.bottom * scaleY).toInt() + 1).coerceIn(top, outH)
            if (right <= left || bottom <= top) null else UiRect(left, top, right, bottom)
        }

        return SinglePassRenderPlan(
            outputWidth = outW,
            outputHeight = outH,
            scaleX = scaleX,
            scaleY = scaleY,
            totalInteractiveCount = allEligible.size,
            drawSom = drawSom,
            somNodes = somNodes,
            piiMaskRectsScaled = scaledMasks,
        )
    }

    /**
     * Single-pass vision encoder:
     * 1. Resizes [source] to <=540px wide in a single mutable ARGB_8888 bitmap.
     * 2. Draws Set-of-Mark boxes ONLY when `4 <= interactive <= 45`.
     * 3. Draws opaque black PII masks LAST (guaranteeing secrets are never exposed even under SoM badges).
     * 4. Encodes ONCE as JPEG Q75.
     *
     * Does NOT recycle [source]; the caller owns [source]'s lifecycle.
     */
    fun processBitmapSinglePass(
        source: Bitmap,
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        overlayBounds: List<UiRect> = emptyList(),
        piiRedactionRects: List<UiRect> = emptyList(),
        jpegQuality: Int = JPEG_QUALITY,
    ): ByteArray {
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return ByteArray(0)

        val plan = buildSinglePassPlan(
            sourceWidth = srcW,
            sourceHeight = srcH,
            nodes = nodes,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            overlayBounds = overlayBounds,
            piiRedactionRects = piiRedactionRects,
        )

        val working = Bitmap.createBitmap(plan.outputWidth, plan.outputHeight, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(working)
            val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(
                source,
                Rect(0, 0, srcW, srcH),
                Rect(0, 0, plan.outputWidth, plan.outputHeight),
                drawPaint,
            )

            if (plan.drawSom && plan.somNodes.isNotEmpty()) {
                drawSomAnnotations(canvas, plan)
            }

            // CRITICAL: Always draw opaque black PII masks LAST over everything.
            if (plan.piiMaskRectsScaled.isNotEmpty()) {
                drawPiiMasksLast(canvas, plan.piiMaskRectsScaled)
            }

            val out = ByteArrayOutputStream(24 * 1024)
            val ok = working.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(50, 95), out)
            if (ok && out.size() > 0) out.toByteArray() else ByteArray(0)
        } finally {
            if (!working.isRecycled) {
                working.recycle()
            }
        }
    }

    /**
     * Compatibility fallback when only pre-encoded JPEG bytes are available (e.g., legacy callers).
     * Delegates to [processBitmapSinglePass] so selective SoM and PII black-masking still apply.
     */
    fun annotateJpeg(
        rawJpeg: ByteArray,
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        overlayBounds: List<UiRect> = emptyList(),
        piiRedactionRects: List<UiRect> = emptyList(),
    ): ByteArray {
        if (rawJpeg.isEmpty()) return rawJpeg

        val hasMasks = piiRedactionRects.isNotEmpty() || nodes.any { it.isPassword || it.isSensitive }
        val eligibleCount = nodes.count { isEligibleInteractive(it, overlayBounds) }
        if (!hasMasks && !shouldDrawSom(eligibleCount)) {
            return rawJpeg
        }

        val fallback = if (hasMasks) ByteArray(0) else rawJpeg
        return try {
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, decodeOpts)
                ?: return fallback
            try {
                val encoded = processBitmapSinglePass(
                    source = decoded,
                    nodes = nodes,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    overlayBounds = overlayBounds,
                    piiRedactionRects = piiRedactionRects,
                )
                if (encoded.isNotEmpty()) encoded else fallback
            } finally {
                if (!decoded.isRecycled) {
                    decoded.recycle()
                }
            }
        } catch (_: OutOfMemoryError) {
            fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun drawSomAnnotations(canvas: Canvas, plan: SinglePassRenderPlan) {
        val bmpW = plan.outputWidth
        val bmpH = plan.outputHeight
        val scaleX = plan.scaleX
        val scaleY = plan.scaleY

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

        val textSizePx = (bmpW * 0.025f).coerceIn(12f, 18f)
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

        plan.somNodes.forEachIndexed { index, node ->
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
    }

    private fun drawPiiMasksLast(canvas: Canvas, maskRects: List<UiRect>) {
        val opaqueBlack = Paint().apply {
            style = Paint.Style.FILL
            color = Color.BLACK
            alpha = 255
            isAntiAlias = false
        }
        for (rect in maskRects) {
            canvas.drawRect(
                rect.left.toFloat(),
                rect.top.toFloat(),
                rect.right.toFloat(),
                rect.bottom.toFloat(),
                opaqueBlack,
            )
        }
    }

    private fun isEligibleInteractive(node: UiNode, overlayBounds: List<UiRect>): Boolean {
        val isInteractive = node.clickable || node.editable || node.checkable || node.scrollable
        if (!isInteractive) return false
        val b = node.bounds
        if (b.width <= 0 || b.height <= 0) return false
        return overlayBounds.none { rectsOverlap(b, it) }
    }

    private fun padAndClampScreenRect(
        rect: UiRect,
        padPx: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): UiRect {
        val left = (rect.left - padPx).coerceIn(0, screenWidth)
        val top = (rect.top - padPx).coerceIn(0, screenHeight)
        val right = (rect.right + padPx).coerceIn(left, screenWidth)
        val bottom = (rect.bottom + padPx).coerceIn(top, screenHeight)
        return UiRect(left, top, right, bottom)
    }

    private fun rectsOverlap(a: UiRect, b: UiRect): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
}
