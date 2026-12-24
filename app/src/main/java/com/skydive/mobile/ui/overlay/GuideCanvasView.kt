package com.skydive.mobile.ui.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.UiRect
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen pass-through overlay canvas rendering:
 * 1. Ultra-thin luxury triple-layer Ambient Edge Aura (hidden in Idle and hidden on MainActivity
 *    when not actively executing so the obsidian home screen stays pure #000000).
 * 2. Hand-Drawn Guide Mode Highlight (animated dashed oval + curved arrow + obsidian callout pill).
 * 3. Dry-Run Preview Box (dashed cyan box + sharp obsidian "DRY-RUN · 0 TAPS" badge).
 */
class GuideCanvasView(context: Context) : View(context) {

    private data class GuideAnnotation(
        val bounds: UiRect,
        val label: String,
        val spokenHint: String,
    )

    private data class DryRunAnnotation(
        val bounds: UiRect,
        val label: String,
    )

    private val density = resources.displayMetrics.density

    private var currentState: AgentState = AgentState.Idle
    private var suppressEdgeAura: Boolean = false
    private var guideAnnotation: GuideAnnotation? = null
    private var dryRunAnnotation: DryRunAnnotation? = null

    private var animPhase: Float = 0f
    private val windowOrigin = IntArray(2)

    private val auraRect = RectF()
    private val targetRect = RectF()
    private val pillRect = RectF()
    private val arrowPath = Path()

    private val auraOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val auraMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val auraInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val guideFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(30, 34, 211, 238)
    }
    private val guideStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(2.8f)
        color = COLOR_LISTENING_CYAN
    }
    private val guideArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(2.4f)
        color = COLOR_LISTENING_CYAN
    }

    private val dryRunFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(30, 34, 211, 238)
    }
    private val dryRunStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(2.2f)
        color = COLOR_LISTENING_CYAN
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_OBSIDIAN_BADGE
    }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = COLOR_LISTENING_CYAN
    }
    private val pillTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT_PRIMARY
        textSize = sp(13f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val pillSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT_SECONDARY
        textSize = sp(11.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private var animator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun setAgentState(state: AgentState, suppressAura: Boolean = false) {
        currentState = state
        suppressEdgeAura = suppressAura
        if (state is AgentState.Guiding) {
            guideAnnotation = GuideAnnotation(
                bounds = state.targetBounds,
                label = state.label,
                spokenHint = state.caption,
            )
            dryRunAnnotation = null
        } else if (state is AgentState.Idle) {
            guideAnnotation = null
        }
        syncAnimatorState()
        invalidate()
    }

    fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String) {
        dryRunAnnotation = null
        guideAnnotation = GuideAnnotation(bounds, label, spokenHint)
        syncAnimatorState()
        invalidate()
    }

    fun showDryRunPreview(bounds: UiRect, label: String) {
        guideAnnotation = null
        dryRunAnnotation = DryRunAnnotation(bounds, label)
        syncAnimatorState()
        invalidate()
    }

    fun clearHighlights() {
        guideAnnotation = null
        dryRunAnnotation = null
        syncAnimatorState()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimatorState()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    private fun shouldAnimate(): Boolean {
        val hasAura = !suppressEdgeAura && auraColorFor(currentState) != null
        return hasAura || guideAnnotation != null || dryRunAnnotation != null
    }

    private fun syncAnimatorState() {
        if (!isAttachedToWindow) return
        if (shouldAnimate()) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 2200L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.RESTART
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        animPhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnimator()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        getLocationOnScreen(windowOrigin)
        val ox = windowOrigin[0].toFloat()
        val oy = windowOrigin[1].toFloat()

        if (!suppressEdgeAura) {
            drawAmbientEdgeAura(canvas)
        }
        guideAnnotation?.let { drawGuideHighlight(canvas, it, ox, oy) }
        dryRunAnnotation?.let { drawDryRunPreview(canvas, it, ox, oy) }
    }

    /**
     * Ultra-thin luxury triple-layer obsidian-harmonized edge aura (8dp + 3dp + 1.25dp, 30dp radius).
     */
    private fun drawAmbientEdgeAura(canvas: Canvas) {
        val baseColor = auraColorFor(currentState) ?: return
        val pulse = (0.5f + 0.5f * sin(animPhase * 2.0 * PI).toFloat())
        val cornerRadius = dp(30f)

        val outerAlpha = (30 + (pulse * 28f)).toInt().coerceIn(0, 255)
        val midAlpha = (72 + (pulse * 48f)).toInt().coerceIn(0, 255)
        val innerAlpha = (150 + (pulse * 64f)).toInt().coerceIn(0, 255)

        val insetOuter = dp(4f)
        auraOuterPaint.color = withAlpha(baseColor, outerAlpha)
        auraOuterPaint.strokeWidth = dp(8f)
        auraRect.set(insetOuter, insetOuter, width - insetOuter, height - insetOuter)
        canvas.drawRoundRect(auraRect, cornerRadius, cornerRadius, auraOuterPaint)

        val insetMid = dp(2f)
        auraMidPaint.color = withAlpha(baseColor, midAlpha)
        auraMidPaint.strokeWidth = dp(3f)
        auraRect.set(insetMid, insetMid, width - insetMid, height - insetMid)
        canvas.drawRoundRect(auraRect, cornerRadius, cornerRadius, auraMidPaint)

        val insetInner = dp(0.8f)
        auraInnerPaint.color = withAlpha(baseColor, innerAlpha)
        auraInnerPaint.strokeWidth = dp(1.25f)
        auraRect.set(insetInner, insetInner, width - insetInner, height - insetInner)
        canvas.drawRoundRect(auraRect, cornerRadius, cornerRadius, auraInnerPaint)
    }

    private fun drawGuideHighlight(
        canvas: Canvas,
        guide: GuideAnnotation,
        originX: Float,
        originY: Float,
    ) {
        val pad = dp(8f)
        val left = (guide.bounds.left - originX - pad).coerceAtLeast(dp(6f))
        val top = (guide.bounds.top - originY - pad).coerceAtLeast(dp(6f))
        val right = (guide.bounds.right - originX + pad).coerceAtMost(width - dp(6f))
        val bottom = (guide.bounds.bottom - originY + pad).coerceAtMost(height - dp(6f))
        if (right <= left || bottom <= top) return

        targetRect.set(left, top, right, bottom)

        val dashLength = dp(10f)
        val gapLength = dp(6f)
        val dashPhase = -animPhase * (dashLength + gapLength) * 3f
        guideStrokePaint.pathEffect = DashPathEffect(floatArrayOf(dashLength, gapLength), dashPhase)

        val pulsePad = dp(2f) * sin(animPhase * 2.0 * PI).toFloat()
        val ovalRect = RectF(
            targetRect.left - pulsePad,
            targetRect.top - pulsePad,
            targetRect.right + pulsePad,
            targetRect.bottom + pulsePad,
        )
        canvas.drawOval(ovalRect, guideFillPaint)
        canvas.drawOval(ovalRect, guideStrokePaint)

        val titleText = guide.label.ifBlank { "Tap here" }.take(44)
        val subText = guide.spokenHint
            .takeIf { it.isNotBlank() && !it.equals(titleText, ignoreCase = true) }
            ?.take(52)

        val horizPad = dp(14f)
        val vertPad = dp(9f)
        val titleWidth = pillTitlePaint.measureText(titleText)
        val subWidth = subText?.let { pillSubPaint.measureText(it) } ?: 0f
        val contentWidth = maxOf(titleWidth, subWidth)
        val pillWidth = (contentWidth + horizPad * 2f).coerceAtMost(width - dp(32f))
        val lineGap = if (subText != null) dp(4f) else 0f
        val pillHeight = vertPad * 2f + pillTitlePaint.textSize +
            (if (subText != null) pillSubPaint.textSize + lineGap else 0f)

        val verticalGap = dp(40f)
        val placeAbove = targetRect.top - verticalGap - pillHeight >= dp(36f)
        val pillTop = if (placeAbove) {
            targetRect.top - verticalGap - pillHeight
        } else {
            (targetRect.bottom + verticalGap).coerceAtMost(height - pillHeight - dp(24f))
        }
        val pillLeft = (targetRect.centerX() - pillWidth / 2f)
            .coerceIn(dp(16f), (width - pillWidth - dp(16f)).coerceAtLeast(dp(16f)))

        pillRect.set(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)

        val startX = pillRect.centerX()
        val startY = if (placeAbove) pillRect.bottom else pillRect.top
        val endX = targetRect.centerX()
        val endY = if (placeAbove) ovalRect.top - dp(3f) else ovalRect.bottom + dp(3f)
        val ctrlX = (startX + endX) / 2f + dp(18f) * (if (startX > width / 2f) -1f else 1f)
        val ctrlY = (startY + endY) / 2f

        arrowPath.reset()
        arrowPath.moveTo(startX, startY)
        arrowPath.quadTo(ctrlX, ctrlY, endX, endY)
        canvas.drawPath(arrowPath, guideArrowPaint)

        val angle = atan2((endY - ctrlY).toDouble(), (endX - ctrlX).toDouble())
        val headLen = dp(9f)
        val wingAngle = Math.toRadians(28.0)
        canvas.drawLine(
            endX,
            endY,
            endX - (headLen * cos(angle - wingAngle)).toFloat(),
            endY - (headLen * sin(angle - wingAngle)).toFloat(),
            guideArrowPaint,
        )
        canvas.drawLine(
            endX,
            endY,
            endX - (headLen * cos(angle + wingAngle)).toFloat(),
            endY - (headLen * sin(angle + wingAngle)).toFloat(),
            guideArrowPaint,
        )

        val pillRadius = dp(12f)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillBgPaint)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillBorderPaint)

        val titleBaseline = pillRect.top + vertPad - pillTitlePaint.ascent()
        canvas.drawText(titleText, pillRect.left + horizPad, titleBaseline, pillTitlePaint)
        if (subText != null) {
            val subBaseline = titleBaseline + lineGap + pillSubPaint.textSize
            canvas.drawText(subText, pillRect.left + horizPad, subBaseline, pillSubPaint)
        }
    }

    private fun drawDryRunPreview(
        canvas: Canvas,
        preview: DryRunAnnotation,
        originX: Float,
        originY: Float,
    ) {
        val pad = dp(5f)
        val left = (preview.bounds.left - originX - pad).coerceAtLeast(dp(4f))
        val top = (preview.bounds.top - originY - pad).coerceAtLeast(dp(4f))
        val right = (preview.bounds.right - originX + pad).coerceAtMost(width - dp(4f))
        val bottom = (preview.bounds.bottom - originY + pad).coerceAtMost(height - dp(4f))
        if (right <= left || bottom <= top) return

        targetRect.set(left, top, right, bottom)
        val dash = dp(8f)
        val gap = dp(5f)
        dryRunStrokePaint.pathEffect = DashPathEffect(floatArrayOf(dash, gap), -animPhase * (dash + gap) * 2f)

        val boxRadius = dp(10f)
        canvas.drawRoundRect(targetRect, boxRadius, boxRadius, dryRunFillPaint)
        canvas.drawRoundRect(targetRect, boxRadius, boxRadius, dryRunStrokePaint)

        val cleanLabel = preview.label
            .replace(DRY_RUN_PREFIX_REGEX, "")
            .trim()
        val badgeText = if (cleanLabel.isNotBlank()) {
            "DRY-RUN · 0 TAPS · ${cleanLabel.take(28)}"
        } else {
            "DRY-RUN · 0 TAPS"
        }
        val horizPad = dp(12f)
        val vertPad = dp(7f)
        val badgeW = (pillTitlePaint.measureText(badgeText) + horizPad * 2f).coerceAtMost(width - dp(24f))
        val badgeH = pillTitlePaint.textSize + vertPad * 2f

        val placeAbove = targetRect.top - badgeH - dp(8f) >= dp(28f)
        val badgeTop = if (placeAbove) {
            targetRect.top - badgeH - dp(8f)
        } else {
            (targetRect.bottom + dp(8f)).coerceAtMost(height - badgeH - dp(16f))
        }
        val badgeLeft = targetRect.left.coerceIn(dp(12f), (width - badgeW - dp(12f)).coerceAtLeast(dp(12f)))

        pillRect.set(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH)
        canvas.drawRoundRect(pillRect, dp(10f), dp(10f), pillBgPaint)
        canvas.drawRoundRect(pillRect, dp(10f), dp(10f), pillBorderPaint)
        canvas.drawText(
            badgeText,
            pillRect.left + horizPad,
            pillRect.top + vertPad - pillTitlePaint.ascent(),
            pillTitlePaint,
        )
    }

    private fun auraColorFor(state: AgentState): Int? = when (state) {
        is AgentState.Idle -> null
        is AgentState.Listening -> if (state.isMicActive) COLOR_LISTENING_CYAN else null
        is AgentState.Thinking -> COLOR_THINKING_VIOLET
        is AgentState.Acting -> COLOR_ACTING_EMERALD
        is AgentState.Guiding -> COLOR_LISTENING_CYAN
        is AgentState.AwaitingConfirm -> COLOR_CONFIRM_AMBER
        is AgentState.SecurePaused -> COLOR_ALERT_CRIMSON
        is AgentState.UserOverride -> COLOR_ALERT_CRIMSON
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun dp(value: Float): Float = value * density
    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    companion object {
        private val DRY_RUN_PREFIX_REGEX = Regex("^\\[DRY RUN]\\s*", RegexOption.IGNORE_CASE)
        private val COLOR_OBSIDIAN_BADGE = Color.parseColor("#FA050507")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#FAFAFA")
        private val COLOR_TEXT_SECONDARY = Color.parseColor("#A1A1AA")
        private val COLOR_LISTENING_CYAN = Color.parseColor("#22D3EE")
        private val COLOR_THINKING_VIOLET = Color.parseColor("#A78BFA")
        private val COLOR_ACTING_EMERALD = Color.parseColor("#06C270")
        private val COLOR_CONFIRM_AMBER = Color.parseColor("#F08D32")
        private val COLOR_ALERT_CRIMSON = Color.parseColor("#EE4D37")
    }
}
