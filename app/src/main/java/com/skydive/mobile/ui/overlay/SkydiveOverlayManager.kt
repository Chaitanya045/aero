package com.skydive.mobile.ui.overlay

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.skydive.mobile.R
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.ui.BiometricApprovalRegistry
import com.skydive.mobile.ui.BiometricConfirmActivity
import com.skydive.mobile.ui.MainActivity
import com.skydive.mobile.ui.components.AeroHaptics
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Top Dynamic Island TYPE_ACCESSIBILITY_OVERLAY manager (zero SYSTEM_ALERT_WINDOW needed).
 *
 * CRITICAL: Never adds FLAG_SECURE to overlay windows (avoids Android 16 MediaProjection blackout).
 * Uses LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS on API 30+ for both windows so the Dynamic Island
 * wraps the top front camera punch-hole seamlessly and never blocks the bottom of other apps.
 *
 * Manages 2 lightweight overlay windows:
 * - Window 1: Full-screen pass-through [GuideCanvasView] for ambient edge aura & highlights.
 * - Window 2: Top Dynamic Island switching cleanly between:
 *   - NONE (hidden when MainActivity is foreground and not actively executing)
 *   - IDLE_ISLAND (148dp × 34dp camera-cutout-safe pitch-black standby capsule over other apps)
 *   - ACTIVE_ISLAND (smoothly expanded top island with camera clearance, 40dp Orb, live caption,
 *     expandable Steps timeline drawer, and circular crimson Stop / Collapse action)
 *   - CONFIRM_ISLAND (plain-English amber-bordered approval island expanding from top)
 *   - SECURE_ISLAND (compact top privacy pause island for banking / FLAG_SECURE screens)
 */
class SkydiveOverlayManager(
    private val onWakeListening: () -> Unit,
    private val onCollapseToIdle: () -> Unit,
    private val onHardStop: (String) -> Unit,
    private val onApproveConfirm: () -> Unit,
    private val onCancelConfirm: () -> Unit,
    private val onQuickCommand: (String) -> Unit,
    private val onStopVoiceListen: () -> Unit = {},
) : OverlayRenderer {

    private enum class ChromeMode {
        NONE,
        IDLE_ISLAND,
        ACTIVE_ISLAND,
        CONFIRM_ISLAND,
        SECURE_ISLAND,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val interactiveBoundsRef = AtomicReference<List<UiRect>>(emptyList())

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var guideCanvasView: GuideCanvasView? = null
    private var guideCanvasParams: WindowManager.LayoutParams? = null
    private var chromeContainer: FrameLayout? = null
    private var chromeParams: WindowManager.LayoutParams? = null
    private var activeOrbView: OrbIconView? = null
    private var activeOrbContainer: View? = null

    private var currentMode: ChromeMode = ChromeMode.NONE
    private var lastIdleWakeWordArmed: Boolean? = null
    private var lastSnapshot: SessionSnapshot = SessionSnapshot()
    private var lastMicRms: Float = 0f
    private var stepsDrawerExpanded: Boolean = false

    private var orbPulseAnimator: ObjectAnimator? = null
    private var idleDotAnimator: ObjectAnimator? = null
    private var activeSpringAnims: MutableList<SpringAnimation> = mutableListOf()
    private var pendingSpringTarget: View? = null
    private var pendingSpringRunnable: Runnable? = null
    private var fontSansRegular: Typeface? = null
    private var fontSansBold: Typeface? = null
    private var fontMonoBold: Typeface? = null
    private var attached: Boolean = false
    private var suspendedForActuation: Boolean = false

    private val suspensionController = OverlaySuspensionController(
        onDetachForSuspend = { suspendRunOnMain { detachForSuspendOnMain() } },
        onReattachAfterSuspend = { suspendRunOnMain { reattachAfterSuspendOnMain() } },
    )

    override fun attach(windowContext: Context) {
        runOnMain {
            if (attached) detachInternal()
            val wm = windowContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@runOnMain
            appContext = windowContext
            windowManager = wm
            loadOverlayTypefaces(windowContext)

            val canvas = GuideCanvasView(windowContext)
            val canvasParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                applyCutoutAndInsetDefaults()
            }

            val container = FrameLayout(windowContext).apply {
                clipChildren = false
                clipToPadding = false
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    refreshInteractiveBounds()
                }
            }

            val interactiveParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(windowContext, ISLAND_TOP_MARGIN_DP)
                applyCutoutAndInsetDefaults()
            }

            runCatching {
                wm.addView(canvas, canvasParams)
                wm.addView(container, interactiveParams)
                guideCanvasView = canvas
                guideCanvasParams = canvasParams
                chromeContainer = container
                chromeParams = interactiveParams
                attached = true
                suspendedForActuation = false
                currentMode = ChromeMode.NONE
                lastIdleWakeWordArmed = null
                renderSnapshotInternal(lastSnapshot)
            }.onFailure {
                runCatching { wm.removeViewImmediate(canvas) }
                runCatching { wm.removeViewImmediate(container) }
                guideCanvasView = null
                guideCanvasParams = null
                chromeContainer = null
                chromeParams = null
                attached = false
                suspendedForActuation = false
                interactiveBoundsRef.set(emptyList())
            }
        }
    }

    override fun detach() {
        runOnMain { detachInternal() }
    }

    private fun detachInternal() {
        stopOrbPulse()
        stopIdleDotPulse()
        cancelSpringAnims()
        activeOrbView?.stopMotion()
        activeOrbContainer?.animate()?.cancel()
        val wm = windowManager
        guideCanvasView?.let { view ->
            runCatching { wm?.removeViewImmediate(view) }
        }
        chromeContainer?.let { view ->
            runCatching { wm?.removeViewImmediate(view) }
        }
        guideCanvasView = null
        guideCanvasParams = null
        chromeContainer = null
        chromeParams = null
        activeOrbView = null
        activeOrbContainer = null
        windowManager = null
        appContext = null
        currentMode = ChromeMode.NONE
        lastIdleWakeWordArmed = null
        stepsDrawerExpanded = false
        attached = false
        suspendedForActuation = false
        interactiveBoundsRef.set(emptyList())
        BiometricApprovalRegistry.clearAll()
    }

    override fun renderSnapshot(snapshot: SessionSnapshot) {
        runOnMain {
            lastSnapshot = snapshot
            if ((snapshot.state as? AgentState.Listening)?.isMicActive != true) {
                lastMicRms = 0f
            }
            if (!attached) return@runOnMain
            renderSnapshotInternal(snapshot)
        }
    }

    fun onMainActivityForegroundChanged() {
        runOnMain {
            if (attached) renderSnapshotInternal(lastSnapshot)
        }
    }

    /**
     * Smoothly pulses the active Dynamic Island Orb ring and scale from live mic RMS [0f..1f]
     * while listening, without rebuilding the overlay window hierarchy.
     */
    fun updateMicLevel(rms: Float) {
        val clamped = rms.coerceIn(0f, 1f)
        runOnMain {
            lastMicRms = clamped
            if (!attached || (lastSnapshot.state as? AgentState.Listening)?.isMicActive != true) return@runOnMain
            activeOrbView?.setMicLevel(clamped)
            activeOrbContainer?.let { orb ->
                val targetScale = 1.0f + clamped * 0.10f
                orb.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(75L)
                    .start()
            }
        }
    }

    override fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String) {
        runOnMain {
            guideCanvasView?.showGuideHighlight(bounds, label, spokenHint)
        }
    }

    override fun showDryRunPreview(bounds: UiRect, label: String) {
        runOnMain {
            guideCanvasView?.showDryRunPreview(bounds, label)
        }
    }

    override fun clearHighlights() {
        runOnMain {
            guideCanvasView?.clearHighlights()
        }
    }

    override fun currentInteractiveBounds(): List<UiRect> = interactiveBoundsRef.get()

    /**
     * Atomically removes both overlay windows via `wm.removeViewImmediate()` for the duration of
     * [block] using a re-entrant `suspendDepth` reference counter, settling [settleMs] (default 35ms)
     * so captures, taps, and swipes never trigger `FLAG_WINDOW_IS_OBSCURED`, and guarantees
     * main-thread re-attachment in `finally` (even on coroutine cancellation or exceptions).
     */
    override suspend fun <T> withOverlaySuspended(
        settleMs: Long,
        block: suspend () -> T,
    ): T = suspensionController.withOverlaySuspended(settleMs = settleMs, block = block)

    private fun detachForSuspendOnMain() {
        if (!attached || suspendedForActuation) return
        val wm = windowManager ?: return
        suspendedForActuation = true
        stopOrbPulse()
        stopIdleDotPulse()
        cancelSpringAnims()
        guideCanvasView?.let { view ->
            if (view.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(view) }
            }
        }
        chromeContainer?.let { view ->
            if (view.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(view) }
            }
        }
        interactiveBoundsRef.set(emptyList())
    }

    private fun reattachAfterSuspendOnMain() {
        if (!suspendedForActuation) return
        suspendedForActuation = false
        if (!attached) return
        val wm = windowManager ?: return
        val canvas = guideCanvasView
        val canvasParams = guideCanvasParams
        val container = chromeContainer
        val containerParams = chromeParams
        if (canvas != null && canvasParams != null && !canvas.isAttachedToWindow) {
            runCatching { wm.addView(canvas, canvasParams) }
        }
        if (container != null && containerParams != null && !container.isAttachedToWindow) {
            runCatching { wm.addView(container, containerParams) }
        }
        renderSnapshotInternal(lastSnapshot)
    }

    private fun renderSnapshotInternal(snapshot: SessionSnapshot) {
        if (suspendedForActuation) return
        val ctx = appContext ?: return
        val container = chromeContainer ?: return
        val params = chromeParams ?: return
        val wm = windowManager ?: return

        val state = snapshot.state
        if (state !is AgentState.AwaitingConfirm && BiometricApprovalRegistry.pendingCount() > 0) {
            BiometricApprovalRegistry.clearAll()
        }
        val isActivelyRunning = when (state) {
            is AgentState.Listening -> state.isMicActive
            is AgentState.Thinking,
            is AgentState.Acting,
            is AgentState.Guiding,
            -> true
            else -> false
        }

        // Keep MainActivity pure obsidian when not actively executing.
        guideCanvasView?.setAgentState(
            state = state,
            suppressAura = MainActivity.isForeground && !isActivelyRunning,
        )

        val targetMode = if (MainActivity.isForeground) {
            when (state) {
                is AgentState.Idle,
                is AgentState.UserOverride,
                is AgentState.AwaitingConfirm,
                -> ChromeMode.NONE

                is AgentState.Listening -> if (state.isMicActive) ChromeMode.ACTIVE_ISLAND else ChromeMode.NONE
                is AgentState.SecurePaused -> ChromeMode.SECURE_ISLAND
                is AgentState.Thinking,
                is AgentState.Acting,
                is AgentState.Guiding,
                -> ChromeMode.ACTIVE_ISLAND
            }
        } else {
            when (state) {
                is AgentState.Idle -> ChromeMode.IDLE_ISLAND
                is AgentState.AwaitingConfirm -> ChromeMode.CONFIRM_ISLAND
                is AgentState.SecurePaused -> ChromeMode.SECURE_ISLAND
                is AgentState.Listening,
                is AgentState.Thinking,
                is AgentState.Acting,
                is AgentState.Guiding,
                is AgentState.UserOverride,
                -> ChromeMode.ACTIVE_ISLAND
            }
        }

        if (targetMode != ChromeMode.ACTIVE_ISLAND) {
            stepsDrawerExpanded = false
        }

        // Skip redundant rebuilds for static modes unless wake-word dot state changed.
        if (currentMode == ChromeMode.IDLE_ISLAND &&
            targetMode == ChromeMode.IDLE_ISLAND &&
            lastIdleWakeWordArmed == snapshot.wakeWordEnabled &&
            container.childCount > 0
        ) {
            container.post { refreshInteractiveBounds() }
            return
        }
        if (currentMode == ChromeMode.SECURE_ISLAND &&
            targetMode == ChromeMode.SECURE_ISLAND &&
            container.childCount > 0
        ) {
            container.post { refreshInteractiveBounds() }
            return
        }
        if (currentMode == ChromeMode.NONE && targetMode == ChromeMode.NONE && container.childCount == 0) {
            interactiveBoundsRef.set(emptyList())
            return
        }

        val previousMode = currentMode
        stopOrbPulse()
        stopIdleDotPulse()
        cancelSpringAnims()
        activeOrbView?.stopMotion()
        activeOrbContainer?.animate()?.cancel()
        activeOrbView = null
        activeOrbContainer = null
        container.removeAllViews()

        val expandedWidth = (screenWidthPx(ctx) - dp(ctx, 24)).coerceAtMost(dp(ctx, 364))
        var addedView: View? = null

        when (targetMode) {
            ChromeMode.IDLE_ISLAND -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = dp(ctx, 148)
                params.x = 0
                params.y = dp(ctx, ISLAND_TOP_MARGIN_DP)
                lastIdleWakeWordArmed = snapshot.wakeWordEnabled
                addedView = buildIdleIslandView(ctx, snapshot.wakeWordEnabled)
                container.addView(addedView)
            }

            ChromeMode.ACTIVE_ISLAND -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = expandedWidth
                params.x = 0
                params.y = dp(ctx, ISLAND_TOP_MARGIN_DP)
                lastIdleWakeWordArmed = null
                addedView = buildActiveIslandView(ctx, snapshot, expandedWidth)
                container.addView(addedView)
            }

            ChromeMode.CONFIRM_ISLAND -> {
                val request = (state as AgentState.AwaitingConfirm).request
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = expandedWidth
                params.x = 0
                params.y = dp(ctx, ISLAND_TOP_MARGIN_DP)
                lastIdleWakeWordArmed = null
                addedView = buildConfirmIslandView(ctx, request)
                container.addView(addedView)
            }

            ChromeMode.SECURE_ISLAND -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = (screenWidthPx(ctx) - dp(ctx, 24)).coerceAtMost(dp(ctx, 348))
                params.x = 0
                params.y = dp(ctx, ISLAND_TOP_MARGIN_DP)
                lastIdleWakeWordArmed = null
                addedView = buildSecureIslandView(ctx)
                container.addView(addedView)
            }

            ChromeMode.NONE -> {
                lastIdleWakeWordArmed = null
                interactiveBoundsRef.set(emptyList())
            }
        }

        currentMode = targetMode
        runCatching { wm.updateViewLayout(container, params) }
        container.requestLayout()

        // Spring-driven Dynamic Island morph when changing chrome modes.
        if (addedView != null && previousMode != targetMode) {
            val isExpanding = targetMode != ChromeMode.IDLE_ISLAND
            if (previousMode != ChromeMode.NONE) {
                AeroHaptics.islandMorph(container, expanding = isExpanding)
            }
            animateIslandSpringMorph(addedView, expanding = isExpanding)
        }

        container.post { refreshInteractiveBounds() }
    }

    private fun loadOverlayTypefaces(ctx: Context) {
        fontSansRegular = runCatching { ResourcesCompat.getFont(ctx, R.font.plus_jakarta_sans_regular) }.getOrNull()
        fontSansBold = runCatching { ResourcesCompat.getFont(ctx, R.font.plus_jakarta_sans_bold) }.getOrNull()
        fontMonoBold = runCatching { ResourcesCompat.getFont(ctx, R.font.jetbrains_mono_bold) }.getOrNull()
    }

    private fun sansRegular(): Typeface = fontSansRegular ?: Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private fun sansBold(): Typeface = fontSansBold ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private fun monoBold(): Typeface = fontMonoBold ?: Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)

    private fun animateIslandSpringMorph(target: View, expanding: Boolean) {
        cancelSpringAnims()
        target.pivotY = 0f
        target.alpha = if (expanding) 0.65f else 0.80f
        target.scaleX = if (expanding) 0.80f else 1.08f
        target.scaleY = if (expanding) 0.78f else 1.08f

        val damping = if (expanding) 0.74f else 0.86f
        val stiffness = if (expanding) 380f else 520f

        val runnable = Runnable {
            pendingSpringRunnable = null
            pendingSpringTarget = null
            if (!attached || !target.isAttachedToWindow) return@Runnable
            target.pivotX = target.width / 2f
            val sx = SpringAnimation(target, DynamicAnimation.SCALE_X, 1f).apply {
                spring = SpringForce(1f).setDampingRatio(damping).setStiffness(stiffness)
            }
            val sy = SpringAnimation(target, DynamicAnimation.SCALE_Y, 1f).apply {
                spring = SpringForce(1f).setDampingRatio(damping).setStiffness(stiffness)
            }
            val al = SpringAnimation(target, DynamicAnimation.ALPHA, 1f).apply {
                spring = SpringForce(1f).setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY).setStiffness(480f)
            }
            activeSpringAnims.addAll(listOf(sx, sy, al))
            sx.start()
            sy.start()
            al.start()
        }
        pendingSpringTarget = target
        pendingSpringRunnable = runnable
        target.post(runnable)
    }

    private fun cancelSpringAnims() {
        pendingSpringRunnable?.let { r -> pendingSpringTarget?.removeCallbacks(r) }
        pendingSpringRunnable = null
        pendingSpringTarget = null
        activeSpringAnims.forEach { it.cancel() }
        activeSpringAnims.clear()
    }

    private fun startIdleDotPulse(halo: View) {
        stopIdleDotPulse()
        idleDotAnimator = ObjectAnimator.ofPropertyValuesHolder(
            halo,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.78f, 1.24f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.78f, 1.24f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.45f, 1.0f),
        ).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopIdleDotPulse() {
        idleDotAnimator?.cancel()
        idleDotAnimator = null
    }

    /**
     * Compact Standby Dynamic Island (148dp × 34dp, y = 8dp):
     * - Left: 8dp glowing emerald (wake-word armed) or cyan dot.
     * - Center: 40dp pure pitch-black camera punch-hole dead-zone.
     * - Right: crisp 10sp mono "AERO".
     * Tap anywhere -> expands into Listening; swipe up or long-press -> dims unobtrusively.
     */
    private fun buildIdleIslandView(ctx: Context, wakeWordArmed: Boolean): View {
        val dotColor = if (wakeWordArmed) COLOR_ACCENT_ACTING else COLOR_ACCENT_LISTENING

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 148), dp(ctx, 34), Gravity.CENTER_HORIZONTAL)
            setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
            background = roundedRect(
                fillColor = COLOR_ISLAND_BLACK,
                radiusPx = dp(ctx, 999),
                strokeColor = COLOR_BORDER_SUBTLE,
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 8).toFloat()
            contentDescription = "Wake AERO Dynamic Island"
        }

        // Left slot: glowing status dot
        val leftSlot = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        val dotHalo = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 14), dp(ctx, 14), Gravity.START or Gravity.CENTER_VERTICAL)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(withAlpha(dotColor, 56))
            }
        }
        val dotCore = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 8), dp(ctx, 8), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
        }
        dotHalo.addView(dotCore)
        leftSlot.addView(dotHalo)
        pill.addView(leftSlot)
        if (wakeWordArmed) {
            startIdleDotPulse(dotHalo)
        }

        // Center 40dp clean black dead-zone spacer for front camera punch-hole
        pill.addView(
            View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 1))
            },
        )

        // Right slot: crisp 10sp mono "AERO"
        val rightLabel = TextView(ctx).apply {
            text = "AERO"
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 10f
            letterSpacing = 0.14f
            typeface = monoBold()
            maxLines = 1
            isSingleLine = true
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        pill.addView(rightLabel)

        val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downY = 0f
        var swipedUp = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            pill.animate().alpha(0.45f).setDuration(150L).start()
        }

        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    swipedUp = false
                    longPressed = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, 420L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    if (abs(dy) > touchSlop) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dy < -touchSlop * 1.4f) {
                        swipedUp = true
                        v.animate().alpha(0.42f).setDuration(140L).start()
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!swipedUp && !longPressed) {
                        v.alpha = 1f
                        onWakeListening()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }

                else -> false
            }
        }

        return pill
    }

    /**
     * Expanded Active Dynamic Island growing seamlessly out of the top camera notch:
     * - Camera-cutout-safe black header padding so text & buttons sit cleanly below the lens.
     * - Single clean horizontal row: [40dp Orb] — [State/Step + 2-line Caption] — [36dp Stop/Close].
     * - Tapping center text expands a sleek Steps Timeline drawer downward inside the same capsule.
     */
    private fun buildActiveIslandView(
        ctx: Context,
        snapshot: SessionSnapshot,
        islandWidth: Int,
    ): View {
        val state = snapshot.state
        val isVoiceRecording = state is AgentState.Listening && state.isMicActive
        val isPostRunReady = state is AgentState.Listening && !state.isMicActive
        val isOperatorBusy = state is AgentState.Thinking || state is AgentState.Acting
        val accentColor = accentColorFor(state)
        val topPad = islandTopContentPaddingPx(ctx)

        val capsule = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, topPad, 0, dp(ctx, 12))
            background = roundedRect(
                fillColor = COLOR_ISLAND_GLASS,
                radiusPx = dp(ctx, 28),
                strokeColor = withAlpha(accentColor, 140),
                strokeWidthPx = dp(ctx, 1.2f),
            )
            elevation = dp(ctx, 12).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                islandWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }

        // Main horizontal Island header row
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // Left: 40dp Canvas Orb with live RMS ring & vector icon
        val orbContainer = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40))
            contentDescription = when {
                isVoiceRecording -> "Send voice command"
                isOperatorBusy -> "Stop AERO operator"
                else -> "Speak to AERO"
            }
            setOnClickListener {
                when {
                    isVoiceRecording -> onStopVoiceListen()
                    isOperatorBusy -> onHardStop("Stopped from Dynamic Island")
                    else -> onWakeListening()
                }
            }
            setOnLongClickListener {
                onCollapseToIdle()
                true
            }
        }
        val orbView = OrbIconView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setVisualState(state, accentColor)
            setMicLevel(if (isVoiceRecording) lastMicRms else 0f)
        }
        orbContainer.addView(orbView)
        activeOrbView = orbView
        activeOrbContainer = orbContainer
        if (isOperatorBusy || state is AgentState.Guiding) {
            startOrbPulse(orbContainer)
        }

        // Center: State/Step micro-row + crisp 1-to-2 line white caption (tappable for Steps drawer)
        val centerCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            contentDescription = "Toggle AERO steps timeline"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(ctx, 12)
                marginEnd = dp(ctx, 10)
            }
            setOnClickListener {
                AeroHaptics.tick(this)
                stepsDrawerExpanded = !stepsDrawerExpanded
                renderSnapshotInternal(lastSnapshot)
            }
        }

        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val stepPair = stepProgressFor(snapshot)
        if (stepPair != null) {
            val stepChip = TextView(ctx).apply {
                text = "STEP ${stepPair.first}/${stepPair.second}"
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 9.5f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                maxLines = 1
                isSingleLine = true
                setPadding(dp(ctx, 5), dp(ctx, 1.5f), dp(ctx, 5), dp(ctx, 1.5f))
                background = roundedRect(COLOR_SURFACE_2, dp(ctx, 5), COLOR_BORDER_SUBTLE, dp(ctx, 1))
            }
            metaRow.addView(
                stepChip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(ctx, 6) },
            )
        }

        val stateLabelText = buildString {
            append(stateLabelFor(state))
            if (snapshot.steps.isNotEmpty()) {
                append(" · STEPS (${snapshot.steps.size})")
            }
        }
        val stateBadge = TextView(ctx).apply {
            text = stateLabelText
            setTextColor(accentColor)
            textSize = 10f
            letterSpacing = 0.09f
            typeface = monoBold()
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        metaRow.addView(stateBadge)
        centerCol.addView(metaRow)

        val captionView = TextView(ctx).apply {
            text = captionFor(state)
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 13f
            typeface = sansRegular()
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 3), 0, 0)
        }
        centerCol.addView(captionView)

        // Right: 36dp circular Crimson STOP button (or subtle Collapse × when post-run READY)
        val rightAction = IslandActionCircleView(
            context = ctx,
            fillColor = if (isPostRunReady) COLOR_SURFACE_2 else COLOR_ACCENT_DANGER,
            strokeColor = if (isPostRunReady) COLOR_BORDER_CRISP else Color.parseColor("#FF7A66"),
            iconColor = if (isPostRunReady) COLOR_TEXT_SECONDARY else COLOR_TEXT_PRIMARY,
            drawStopSquare = !isPostRunReady && (isOperatorBusy || isVoiceRecording),
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36))
            contentDescription = if (isPostRunReady) "Collapse Dynamic Island" else "STOP"
            setOnClickListener {
                if (isPostRunReady) {
                    stepsDrawerExpanded = false
                    onCollapseToIdle()
                } else {
                    onHardStop("Stopped from Dynamic Island")
                }
            }
        }

        headerRow.addView(orbContainer)
        headerRow.addView(centerCol)
        headerRow.addView(rightAction)
        capsule.addView(headerRow)

        // Expandable Steps Timeline drawer inside the same Dynamic Island capsule
        if (stepsDrawerExpanded) {
            capsule.addView(buildInlineStepsDrawer(ctx, snapshot.steps))
        }

        return capsule
    }

    private fun buildInlineStepsDrawer(
        ctx: Context,
        steps: List<StepLogEntry>,
    ): View {
        val drawer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // Hairline divider
        drawer.addView(
            View(ctx).apply {
                setBackgroundColor(COLOR_BORDER_SUBTLE)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(ctx, 1),
                ).apply { bottomMargin = dp(ctx, 10) }
            },
        )

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(ctx).apply {
                text = "STEPS TIMELINE"
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 10f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        headerRow.addView(
            makeCompactChip(
                ctx = ctx,
                label = "Minimize",
                fillColor = COLOR_SURFACE_2,
                textColor = COLOR_TEXT_SECONDARY,
                strokeColor = COLOR_BORDER_SUBTLE,
            ) {
                stepsDrawerExpanded = false
                onCollapseToIdle()
            },
        )
        drawer.addView(headerRow)

        // Quick-command row
        val quickRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 8)
                bottomMargin = dp(ctx, 8)
            }
        }
        listOf("Scroll down", "Go back", "Go home").forEachIndexed { index, cmd ->
            val chip = makeCompactChip(
                ctx = ctx,
                label = cmd,
                fillColor = COLOR_SURFACE_2,
                textColor = COLOR_TEXT_PRIMARY,
                strokeColor = COLOR_BORDER_SUBTLE,
            ) {
                stepsDrawerExpanded = false
                onQuickCommand(cmd)
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) marginStart = dp(ctx, 6)
            }
            quickRow.addView(chip, lp)
        }
        drawer.addView(quickRow)

        if (steps.isEmpty()) {
            drawer.addView(
                TextView(ctx).apply {
                    text = "No steps yet — speak a request or pick a quick action."
                    setTextColor(COLOR_TEXT_SECONDARY)
                    textSize = 12f
                },
            )
        } else {
            val scroll = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(ctx, 124),
                )
            }
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            steps.takeLast(6).reversed().forEach { entry ->
                val row = TextView(ctx).apply {
                    val mark = if (entry.succeeded) "✓" else "•"
                    text = "$mark ${entry.summary}  (${entry.routeBadge} · ${entry.latencyMs}ms)"
                    setTextColor(if (entry.succeeded) COLOR_TEXT_PRIMARY else Color.parseColor("#FCA5A5"))
                    textSize = 12f
                    setPadding(0, dp(ctx, 3.5f), 0, dp(ctx, 3.5f))
                }
                list.addView(row)
            }
            scroll.addView(list)
            drawer.addView(scroll)
        }

        return drawer
    }

    /**
     * Confirmation Dynamic Island expanding smoothly from the top with amber border
     * and camera-safe top padding.
     */
    private fun buildConfirmIslandView(ctx: Context, request: ConfirmRequest): View {
        val topPad = islandTopContentPaddingPx(ctx)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), topPad, dp(ctx, 16), dp(ctx, 16))
            background = roundedRect(
                fillColor = COLOR_ISLAND_GLASS,
                radiusPx = dp(ctx, 28),
                strokeColor = COLOR_ACCENT_CONFIRM,
                strokeWidthPx = dp(ctx, 1.4f),
            )
            elevation = dp(ctx, 12).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(ctx).apply {
                text = "CONFIRM ACTION"
                setTextColor(COLOR_ACCENT_CONFIRM)
                textSize = 10.5f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        if (request.appLabel.isNotBlank()) {
            headerRow.addView(
                TextView(ctx).apply {
                    text = request.appLabel
                    setTextColor(COLOR_TEXT_PRIMARY)
                    textSize = 10.5f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(dp(ctx, 8), dp(ctx, 2.5f), dp(ctx, 8), dp(ctx, 2.5f))
                    background = roundedRect(COLOR_SURFACE_2, dp(ctx, 6), COLOR_BORDER_SUBTLE, dp(ctx, 1))
                },
            )
        }
        card.addView(headerRow)

        card.addView(
            TextView(ctx).apply {
                text = request.summaryTitle
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 15.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(ctx, 8)
                    bottomMargin = dp(ctx, 12)
                }
            },
        )

        if (request.fields.isNotEmpty()) {
            val fieldsBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                background = roundedRect(COLOR_SURFACE_1, dp(ctx, 12), COLOR_BORDER_SUBTLE, dp(ctx, 1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(ctx, 12)
                }
            }
            request.fields.forEachIndexed { idx, (label, value) ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (idx > 0) setPadding(0, dp(ctx, 6), 0, 0)
                }
                row.addView(
                    TextView(ctx).apply {
                        text = label
                        setTextColor(COLOR_TEXT_SECONDARY)
                        textSize = 12.5f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
                    },
                )
                row.addView(
                    TextView(ctx).apply {
                        text = value
                        setTextColor(COLOR_TEXT_PRIMARY)
                        textSize = 12.5f
                        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f)
                    },
                )
                fieldsBox.addView(row)
            }
            card.addView(fieldsBox)
        }

        val buttonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        var approveSubmitted = false
        lateinit var approveBtn: TextView
        val cancelBtn = makeCardActionButton(
            ctx = ctx,
            label = "CANCEL",
            fillColor = COLOR_SURFACE_2,
            textColor = COLOR_TEXT_PRIMARY,
            strokeColor = COLOR_BORDER_SUBTLE,
        ) {
            approveSubmitted = true
            approveBtn.isEnabled = false
            BiometricApprovalRegistry.cancel(request.id)
            onCancelConfirm()
        }
        approveBtn = makeCardActionButton(
            ctx = ctx,
            label = "APPROVE",
            fillColor = COLOR_ACCENT_ACTING,
            textColor = COLOR_ISLAND_BLACK,
            strokeColor = Color.parseColor("#34D399"),
        ) {
            if (approveSubmitted) return@makeCardActionButton
            approveSubmitted = true
            approveBtn.isEnabled = false
            approveBtn.alpha = 0.55f
            if (request.requiresBiometric) {
                val launched = BiometricConfirmActivity.launch(
                    context = ctx,
                    request = request,
                    onApproved = onApproveConfirm,
                    onDenied = onCancelConfirm,
                )
                if (!launched && !BiometricApprovalRegistry.hasActive(request.id)) {
                    approveSubmitted = false
                    approveBtn.isEnabled = true
                    approveBtn.alpha = 1f
                }
            } else {
                onApproveConfirm()
            }
        }

        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 46), 1f).apply { marginEnd = dp(ctx, 6) },
        )
        buttonRow.addView(
            approveBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 46), 1f).apply { marginStart = dp(ctx, 6) },
        )
        card.addView(buttonRow)

        return card
    }

    /**
     * Compact Top Privacy Pause Dynamic Island for banking / FLAG_SECURE screens.
     */
    private fun buildSecureIslandView(ctx: Context): View {
        val topPad = islandTopContentPaddingPx(ctx)
        val banner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 14), topPad, dp(ctx, 14), dp(ctx, 12))
            background = roundedRect(
                fillColor = COLOR_ISLAND_GLASS,
                radiusPx = dp(ctx, 28),
                strokeColor = withAlpha(COLOR_ACCENT_CONFIRM, 190),
                strokeWidthPx = dp(ctx, 1.2f),
            )
            elevation = dp(ctx, 10).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }

        val lockBadge = LockGlyphView(ctx, COLOR_ACCENT_CONFIRM).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24)).apply {
                marginEnd = dp(ctx, 10)
            }
        }
        val messageView = TextView(ctx).apply {
            text = "Privacy Pause · Banking screen hidden"
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dismiss = TextView(ctx).apply {
            text = "HIDE"
            contentDescription = "Hide Privacy Pause island"
            setTextColor(COLOR_ACCENT_CONFIRM)
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = monoBold()
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 8), dp(ctx, 10))
            setOnClickListener {
                AeroHaptics.tick(this)
                onCollapseToIdle()
            }
        }

        banner.addView(lockBadge)
        banner.addView(messageView)
        banner.addView(dismiss)
        return banner
    }

    private fun refreshInteractiveBounds() {
        val container = chromeContainer
        val ctx = appContext
        if (!attached || container == null || ctx == null || container.width <= 0 || container.height <= 0) {
            interactiveBoundsRef.set(emptyList())
            return
        }
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)
        val pad = dp(ctx, 8)
        val rect = UiRect(
            left = (loc[0] - pad).coerceAtLeast(0),
            top = (loc[1] - pad).coerceAtLeast(0),
            right = loc[0] + container.width + pad,
            bottom = loc[1] + container.height + pad,
        )
        interactiveBoundsRef.set(listOf(rect))
    }

    private fun startOrbPulse(orb: View) {
        stopOrbPulse()
        orbPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            orb,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.95f, 1.05f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.95f, 1.05f),
        ).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopOrbPulse() {
        orbPulseAnimator?.cancel()
        orbPulseAnimator = null
    }

    private fun makeCompactChip(
        ctx: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(textColor)
        textSize = 11f
        letterSpacing = 0.06f
        typeface = sansBold()
        gravity = Gravity.CENTER
        maxLines = 1
        isSingleLine = true
        setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
        background = roundedRect(fillColor, 0, strokeColor, dp(ctx, 1))
        setOnClickListener {
            AeroHaptics.tick(this)
            onClick()
        }
    }

    private fun makeCardActionButton(
        ctx: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(textColor)
        textSize = 12f
        letterSpacing = 0.10f
        typeface = sansBold()
        gravity = Gravity.CENTER
        maxLines = 1
        isSingleLine = true
        background = roundedRect(fillColor, 0, strokeColor, dp(ctx, 1))
        setOnClickListener {
            AeroHaptics.buttonDown(this)
            onClick()
        }
    }

    private fun stepProgressFor(snapshot: SessionSnapshot): Pair<Int, Int>? = when (val st = snapshot.state) {
        is AgentState.Thinking -> if (st.maxSteps > 1) st.stepIndex to st.maxSteps else null
        is AgentState.Acting -> if (st.maxSteps > 1) st.stepIndex to st.maxSteps else null
        else -> if (snapshot.maxSteps > 1 && snapshot.currentStepIndex > 0) {
            snapshot.currentStepIndex to snapshot.maxSteps
        } else {
            null
        }
    }

    private fun stateLabelFor(state: AgentState): String = when (state) {
        is AgentState.Listening -> if (state.isMicActive) "LISTENING" else "READY"
        is AgentState.Thinking -> {
            val raw = state.routeLabel.trim()
            val afterPrefix = if (raw.contains(':')) raw.substringAfter(':').trim() else raw
            val shortName = OpenCodeGoModels.specFor(afterPrefix.lowercase(Locale.US))
                ?.shortName
                ?.uppercase(Locale.US)
                ?: afterPrefix.uppercase(Locale.US)
            if (shortName.isBlank()) "THINKING" else "THINKING · $shortName"
        }

        is AgentState.Acting -> "ACTING"
        is AgentState.Guiding -> "GUIDING"
        is AgentState.AwaitingConfirm -> "CONFIRM"
        is AgentState.SecurePaused -> "PRIVATE"
        is AgentState.UserOverride -> "PAUSED"
        is AgentState.Idle -> "ARMED"
    }

    private fun captionFor(state: AgentState): String = when (state) {
        is AgentState.Idle -> ""
        is AgentState.Listening -> state.caption.ifBlank {
            if (state.isMicActive) "Listening — tap orb to send" else "Ready — tap orb to speak"
        }

        is AgentState.Thinking -> state.caption.ifBlank { "Thinking..." }
        is AgentState.Acting -> state.caption.ifBlank { "Executing on screen..." }
        is AgentState.Guiding -> state.caption.ifBlank { "Tap ${state.label}" }
        is AgentState.AwaitingConfirm -> state.request.summaryTitle
        is AgentState.SecurePaused -> state.reason
        is AgentState.UserOverride -> "Paused — ${state.reason}"
    }

    private fun accentColorFor(state: AgentState): Int = when (state) {
        is AgentState.Listening -> if (state.isMicActive) COLOR_ACCENT_LISTENING else COLOR_ACCENT_ACTING
        is AgentState.Thinking -> COLOR_ACCENT_THINKING
        is AgentState.Acting -> COLOR_ACCENT_ACTING
        is AgentState.Guiding -> COLOR_ACCENT_LISTENING
        is AgentState.AwaitingConfirm -> COLOR_ACCENT_CONFIRM
        is AgentState.SecurePaused, is AgentState.UserOverride -> COLOR_ACCENT_DANGER
        is AgentState.Idle -> COLOR_ACCENT_LISTENING
    }

    private fun roundedRect(
        fillColor: Int,
        radiusPx: Int,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = radiusPx.toFloat()
        if (strokeColor != null && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun WindowManager.LayoutParams.applyCutoutAndInsetDefaults() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /**
     * Computes camera-cutout-safe top padding inside the Expanded Dynamic Island (anchored at y = 8dp)
     * so the pitch-black capsule grows seamlessly out of the camera notch while all text and buttons
     * sit cleanly below the front camera lens.
     */
    private fun islandTopContentPaddingPx(ctx: Context): Int {
        val wm = windowManager
        val cutoutClearance = if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = wm.currentWindowMetrics.windowInsets
            val cutoutBottom = insets.displayCutout?.boundingRectTop?.bottom ?: 0
            val statusTop = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
            ).top
            maxOf(cutoutBottom, statusTop, dp(ctx, 34))
        } else {
            dp(ctx, 34)
        }
        return (cutoutClearance - dp(ctx, ISLAND_TOP_MARGIN_DP) + dp(ctx, 4))
            .coerceIn(dp(ctx, 14), dp(ctx, 48))
    }

    private fun screenWidthPx(ctx: Context): Int {
        val wm = windowManager ?: return ctx.resources.displayMetrics.widthPixels
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.width()
        } else {
            ctx.resources.displayMetrics.widthPixels
        }
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private suspend fun suspendRunOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        suspendCancellableCoroutine<Unit> { cont ->
            val cancelled = AtomicBoolean(false)
            val runnable = Runnable {
                if (cancelled.get()) return@Runnable
                try {
                    block()
                } finally {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            cont.invokeOnCancellation {
                cancelled.set(true)
                mainHandler.removeCallbacks(runnable)
            }
            val posted = mainHandler.post(runnable)
            if (!posted && cont.isActive) {
                cont.resume(Unit)
            }
        }
    }

    /**
     * Crisp 36dp circular Dynamic Island right-hand action button (drawn vector Stop square or Close ×).
     */
    private class IslandActionCircleView(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        iconColor: Int,
        private val drawStopSquare: Boolean,
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = strokeColor
        }
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = if (drawStopSquare) Paint.Style.FILL else Paint.Style.STROKE
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
            color = iconColor
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) / 2f - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)

            if (drawStopSquare) {
                val half = 5.2f * density
                rect.set(cx - half, cy - half, cx + half, cy + half)
                canvas.drawRoundRect(rect, 2.2f * density, 2.2f * density, glyphPaint)
            } else {
                val half = 4.8f * density
                canvas.drawLine(cx - half, cy - half, cx + half, cy + half, glyphPaint)
                canvas.drawLine(cx + half, cy - half, cx - half, cy + half, glyphPaint)
            }
        }
    }

    /**
     * Crisp vector lock icon for the Privacy Pause Dynamic Island.
     */
    private class LockGlyphView(
        context: Context,
        tint: Int,
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.9f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tint
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlphaStatic(tint, 40)
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val d = density
            canvas.drawCircle(cx, cy, minOf(width, height) / 2f, fillPaint)

            // Shackle
            rect.set(cx - 3.6f * d, cy - 6.6f * d, cx + 3.6f * d, cy + 0.6f * d)
            canvas.drawArc(rect, 180f, 180f, false, strokePaint)
            // Body
            rect.set(cx - 5.2f * d, cy - 1.2f * d, cx + 5.2f * d, cy + 5.8f * d)
            canvas.drawRoundRect(rect, 2f * d, 2f * d, strokePaint)
        }
    }

    /**
     * Custom Canvas-drawn 40dp Dynamic Island Orb with obsidian core, 2dp animated state ring,
     * live mic RMS amplitude halo, and crisp scalable vector icon (Mic / Sparkle / Bolt / Target / Check / Stop).
     */
    private class OrbIconView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private var agentState: AgentState = AgentState.Idle
        private var ringColor: Int = COLOR_ACCENT_LISTENING
        private var micLevel: Float = 0f
        private var motionPhase: Float = 0f
        private var motionAnimator: ValueAnimator? = null
        private var cachedSweepW: Int = -1
        private var cachedSweepH: Int = -1
        private var cachedSweepColor: Int = 0
        private var cachedSweepShader: SweepGradient? = null

        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_SURFACE_1
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            color = COLOR_ACCENT_LISTENING
        }
        private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.2f * density
        }
        private val rmsHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.TRANSPARENT
        }
        private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.85f * density
            color = COLOR_TEXT_PRIMARY
        }
        private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_TEXT_PRIMARY
        }
        private val tempRect = RectF()
        private val tempPath = Path()

        fun setVisualState(state: AgentState, accent: Int) {
            agentState = state
            ringColor = accent
            ringPaint.color = withAlphaStatic(accent, 95)
            val shouldAnimate = (state as? AgentState.Listening)?.isMicActive == true ||
                state is AgentState.Thinking ||
                state is AgentState.Acting ||
                state is AgentState.Guiding
            if (shouldAnimate) {
                startMotion()
            } else {
                stopMotion()
            }
            invalidate()
        }

        fun setMicLevel(level: Float) {
            micLevel = level.coerceIn(0f, 1f)
            invalidate()
        }

        private fun startMotion() {
            if (motionAnimator != null) return
            motionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1400L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    motionPhase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopMotion() {
            motionAnimator?.cancel()
            motionAnimator = null
        }

        override fun onDetachedFromWindow() {
            stopMotion()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val ringHalf = sweepPaint.strokeWidth / 2f
            val radius = (minOf(w, h) / 2f) - ringHalf - 1f
            val u = minOf(w, h) / 48f

            // Obsidian core
            canvas.drawCircle(cx, cy, radius, corePaint)

            // Reactive translucent inner energy glow while listening
            if ((agentState as? AgentState.Listening)?.isMicActive == true && micLevel > 0.02f) {
                val alpha = (34 + micLevel * 84f).toInt().coerceIn(0, 130)
                rmsHaloPaint.color = Color.argb(
                    alpha,
                    Color.red(ringColor),
                    Color.green(ringColor),
                    Color.blue(ringColor),
                )
                val glowRadius = radius * (0.45f + 0.48f * micLevel)
                canvas.drawCircle(cx, cy, glowRadius, rmsHaloPaint)
            }

            // Base hairline ring + rotating luminous orbital sweep when active
            canvas.drawCircle(cx, cy, radius, ringPaint)
            if (motionAnimator != null) {
                if (cachedSweepShader == null || cachedSweepW != width || cachedSweepH != height || cachedSweepColor != ringColor) {
                    cachedSweepW = width
                    cachedSweepH = height
                    cachedSweepColor = ringColor
                    cachedSweepShader = SweepGradient(
                        cx,
                        cy,
                        intArrayOf(
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            withAlphaStatic(ringColor, 180),
                            ringColor,
                        ),
                        floatArrayOf(0f, 0.55f, 0.85f, 1f),
                    )
                }
                canvas.save()
                canvas.rotate(motionPhase * 360f, cx, cy)
                sweepPaint.shader = cachedSweepShader
                canvas.drawCircle(cx, cy, radius, sweepPaint)
                canvas.restore()
            } else {
                ringPaint.color = ringColor
                canvas.drawCircle(cx, cy, radius, ringPaint)
            }

            // Crisp scalable white vector glyph or live 5-bar waveform when recording
            when (val st = agentState) {
                is AgentState.Listening -> {
                    if (st.isMicActive) drawWaveformBars(canvas, cx, cy, u)
                    else drawCheckIcon(canvas, cx, cy, u)
                }

                is AgentState.Idle -> drawMicIcon(canvas, cx, cy, u)
                is AgentState.Thinking -> drawSparkleIcon(canvas, cx, cy, u)
                is AgentState.Acting -> drawBoltIcon(canvas, cx, cy, u)
                is AgentState.Guiding -> drawTargetIcon(canvas, cx, cy, u)
                is AgentState.AwaitingConfirm,
                is AgentState.SecurePaused,
                is AgentState.UserOverride,
                -> drawStopSquareIcon(canvas, cx, cy, u)
            }
        }

        private fun drawWaveformBars(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            val barCount = 5
            val barW = 2.6f * u
            val gap = 2.2f * u
            val totalW = barCount * barW + (barCount - 1) * gap
            val startX = cx - totalW / 2f
            val minH = 4.2f * u
            val maxH = 18.0f * u
            val centerIdx = (barCount - 1) / 2f

            for (i in 0 until barCount) {
                val distNorm = 1f - (abs(i - centerIdx) / centerIdx) * 0.45f
                val wave = 0.5f + 0.5f * sin(motionPhase * 4.0 * PI + i * 1.1).toFloat()
                val energy = (0.30f + micLevel * 0.80f).coerceIn(0.30f, 1f)
                val barH = minH + (maxH - minH) * (energy * distNorm * (0.40f + 0.60f * wave)).coerceIn(0.15f, 1f)
                val x = startX + i * (barW + gap)
                tempRect.set(x, cy - barH / 2f, x + barW, cy + barH / 2f)
                canvas.drawRoundRect(tempRect, 1.0f * u, 1.0f * u, iconFillPaint)
            }
        }

        private fun drawMicIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            tempRect.set(cx - 3.4f * u, cy - 8.5f * u, cx + 3.4f * u, cy + 1.5f * u)
            canvas.drawRoundRect(tempRect, 3.4f * u, 3.4f * u, iconFillPaint)
            tempRect.set(cx - 6.6f * u, cy - 4.2f * u, cx + 6.6f * u, cy + 5.6f * u)
            canvas.drawArc(tempRect, 15f, 150f, false, iconStrokePaint)
            canvas.drawLine(cx, cy + 5.6f * u, cx, cy + 9.0f * u, iconStrokePaint)
            canvas.drawLine(cx - 3.4f * u, cy + 9.0f * u, cx + 3.4f * u, cy + 9.0f * u, iconStrokePaint)
        }

        private fun drawCheckIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            tempPath.reset()
            tempPath.moveTo(cx - 6.5f * u, cy + 0.5f * u)
            tempPath.lineTo(cx - 1.5f * u, cy + 5.5f * u)
            tempPath.lineTo(cx + 7.2f * u, cy - 5.2f * u)
            canvas.drawPath(tempPath, iconStrokePaint)
        }

        private fun drawSparkleIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            val rOuter = 8.5f * u
            val rInner = 2.6f * u
            tempPath.reset()
            tempPath.moveTo(cx, cy - rOuter)
            tempPath.quadTo(cx + rInner * 0.4f, cy - rInner * 0.4f, cx + rOuter, cy)
            tempPath.quadTo(cx + rInner * 0.4f, cy + rInner * 0.4f, cx, cy + rOuter)
            tempPath.quadTo(cx - rInner * 0.4f, cy + rInner * 0.4f, cx - rOuter, cy)
            tempPath.quadTo(cx - rInner * 0.4f, cy - rInner * 0.4f, cx, cy - rOuter)
            tempPath.close()
            canvas.drawPath(tempPath, iconFillPaint)
            canvas.drawCircle(cx + 6.5f * u, cy - 6.0f * u, 1.4f * u, iconFillPaint)
        }

        private fun drawBoltIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            tempPath.reset()
            tempPath.moveTo(cx + 1.2f * u, cy - 9.0f * u)
            tempPath.lineTo(cx - 6.2f * u, cy + 0.8f * u)
            tempPath.lineTo(cx - 0.6f * u, cy + 0.8f * u)
            tempPath.lineTo(cx - 1.8f * u, cy + 9.0f * u)
            tempPath.lineTo(cx + 6.2f * u, cy - 1.0f * u)
            tempPath.lineTo(cx + 0.6f * u, cy - 1.0f * u)
            tempPath.close()
            canvas.drawPath(tempPath, iconFillPaint)
        }

        private fun drawTargetIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            canvas.drawCircle(cx, cy, 7.2f * u, iconStrokePaint)
            canvas.drawCircle(cx, cy, 2.4f * u, iconFillPaint)
        }

        private fun drawStopSquareIcon(canvas: Canvas, cx: Float, cy: Float, u: Float) {
            val half = 5.4f * u
            tempRect.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawRoundRect(tempRect, 2.2f * u, 2.2f * u, iconFillPaint)
        }
    }

    private companion object {
        const val ISLAND_TOP_MARGIN_DP = 8

        val COLOR_ISLAND_BLACK = Color.parseColor("#FF07080A")
        val COLOR_ISLAND_GLASS = Color.parseColor("#FC0B0C0F")
        val COLOR_SURFACE_1 = Color.parseColor("#111318")
        val COLOR_SURFACE_2 = Color.parseColor("#171A21")
        val COLOR_BORDER_SUBTLE = Color.parseColor("#2A2F3B")
        val COLOR_BORDER_CRISP = Color.parseColor("#3B4252")
        val COLOR_TEXT_PRIMARY = Color.parseColor("#F4F6F9")
        val COLOR_TEXT_SECONDARY = Color.parseColor("#B3C0D0")
        val COLOR_TEXT_MUTED = Color.parseColor("#7A889B")

        val COLOR_ACCENT_LISTENING = Color.parseColor("#22D3EE")
        val COLOR_ACCENT_THINKING = Color.parseColor("#A78BFA")
        val COLOR_ACCENT_ACTING = Color.parseColor("#06C270")
        val COLOR_ACCENT_CONFIRM = Color.parseColor("#F08D32")
        val COLOR_ACCENT_DANGER = Color.parseColor("#EE4D37")

        fun withAlphaStatic(color: Int, alpha: Int): Int =
            Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }
}

/**
 * Pure-Kotlin re-entrant reference-counted suspension gate backing
 * [SkydiveOverlayManager.withOverlaySuspended].
 *
 * Guarantees:
 * - Transitions `0 -> 1` detach the overlay once and wait [settleMs] (default 35ms).
 * - Nested/concurrent callers increment `suspendDepth` without double-detaching.
 * - Transitions `1 -> 0` ALWAYS run under [NonCancellable] in `finally` so exceptions or
 *   coroutine cancellations can never leave the overlay permanently detached.
 */
class OverlaySuspensionController(
    private val onDetachForSuspend: suspend () -> Unit,
    private val onReattachAfterSuspend: suspend () -> Unit,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val gateMutex = Mutex()
    private val depth = AtomicInteger(0)
    private val suspensionEpoch = AtomicLong(0L)

    @Volatile
    private var settleDeadlineMs: Long = 0L

    fun currentSuspendDepth(): Int = depth.get()

    suspend fun <T> withOverlaySuspended(
        settleMs: Long = 35L,
        block: suspend () -> T,
    ): T {
        // Do not detach if caller was already cancelled before entering.
        currentCoroutineContext().ensureActive()

        var acquired = false
        try {
            val (waitMs, epoch) = withContext(NonCancellable) {
                gateMutex.withLock {
                    val newDepth = depth.incrementAndGet()
                    acquired = true
                    if (newDepth == 1) {
                        try {
                            onDetachForSuspend()
                        } catch (t: Throwable) {
                            val remaining = depth.decrementAndGet()
                            acquired = false
                            if (remaining <= 0) {
                                depth.set(0)
                                settleDeadlineMs = 0L
                            }
                            throw t
                        }
                        val nextEpoch = suspensionEpoch.incrementAndGet()
                        val safeSettle = settleMs.coerceAtLeast(0L)
                        settleDeadlineMs = if (safeSettle > 0L) monotonicClockMs() + safeSettle else 0L
                        safeSettle to nextEpoch
                    } else {
                        val currentEpoch = suspensionEpoch.get()
                        val remainingSettle = (settleDeadlineMs - monotonicClockMs()).coerceAtLeast(0L)
                        remainingSettle to currentEpoch
                    }
                }
            }

            // Re-check cancellation now that we are back in the caller's cancellable context.
            currentCoroutineContext().ensureActive()

            if (waitMs > 0L) {
                delayFn(waitMs)
                if (suspensionEpoch.get() == epoch) {
                    settleDeadlineMs = 0L
                }
            }
            return block()
        } finally {
            if (acquired) {
                withContext(NonCancellable) {
                    gateMutex.withLock {
                        val remaining = depth.decrementAndGet()
                        if (remaining <= 0) {
                            depth.set(0)
                            settleDeadlineMs = 0L
                            onReattachAfterSuspend()
                        }
                    }
                }
            }
        }
    }
}
