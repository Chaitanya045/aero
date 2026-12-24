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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.ui.MainActivity
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Obsidian × CRED NeoPOP TYPE_ACCESSIBILITY_OVERLAY manager (zero SYSTEM_ALERT_WINDOW needed).
 *
 * CRITICAL: Never adds FLAG_SECURE to overlay windows (avoids Android 16 MediaProjection blackout).
 *
 * Manages 2 lightweight overlay windows:
 * - Window 1: Full-screen pass-through [GuideCanvasView] for ambient aura & highlights.
 * - Window 2: Compact interactive chrome switching cleanly between Idle Edge Handle,
 *   Active Centered Voice Orb Dock, Plain-English Confirmation Card, and Non-Blocking
 *   Secure Screen Banner.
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
        IDLE_HANDLE,
        ACTIVE_DOCK,
        CONFIRM_CARD,
        SECURE_BANNER,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val interactiveBoundsRef = AtomicReference<List<UiRect>>(emptyList())

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var guideCanvasView: GuideCanvasView? = null
    private var chromeContainer: FrameLayout? = null
    private var chromeParams: WindowManager.LayoutParams? = null
    private var activeOrbView: OrbIconView? = null
    private var activeOrbContainer: View? = null

    private var currentMode: ChromeMode = ChromeMode.NONE
    private var lastSnapshot: SessionSnapshot = SessionSnapshot()
    private var lastMicRms: Float = 0f
    private var stepsDrawerExpanded: Boolean = false
    private var handleOffsetY: Int = -1

    private var orbPulseAnimator: ObjectAnimator? = null
    private var attached: Boolean = false

    override fun attach(windowContext: Context) {
        runOnMain {
            if (attached) detachInternal()
            val wm = windowContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@runOnMain
            appContext = windowContext
            windowManager = wm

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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    @Suppress("DEPRECATION")
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            val container = FrameLayout(windowContext).apply {
                clipChildren = false
                clipToPadding = false
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    refreshInteractiveBounds()
                }
            }

            val initialY = if (handleOffsetY >= 0) {
                handleOffsetY
            } else {
                (screenHeightPx(windowContext) * 0.42f).toInt()
            }
            handleOffsetY = initialY

            val interactiveParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 0
                y = initialY
            }

            runCatching {
                wm.addView(canvas, canvasParams)
                wm.addView(container, interactiveParams)
                guideCanvasView = canvas
                chromeContainer = container
                chromeParams = interactiveParams
                attached = true
                currentMode = ChromeMode.NONE
                renderSnapshotInternal(lastSnapshot)
            }.onFailure {
                runCatching { wm.removeViewImmediate(canvas) }
                runCatching { wm.removeViewImmediate(container) }
                guideCanvasView = null
                chromeContainer = null
                chromeParams = null
                attached = false
                interactiveBoundsRef.set(emptyList())
            }
        }
    }

    override fun detach() {
        runOnMain { detachInternal() }
    }

    private fun detachInternal() {
        stopOrbPulse()
        activeOrbContainer?.animate()?.cancel()
        val wm = windowManager
        guideCanvasView?.let { view ->
            runCatching { wm?.removeViewImmediate(view) }
        }
        chromeContainer?.let { view ->
            runCatching { wm?.removeViewImmediate(view) }
        }
        guideCanvasView = null
        chromeContainer = null
        chromeParams = null
        activeOrbView = null
        activeOrbContainer = null
        windowManager = null
        appContext = null
        currentMode = ChromeMode.NONE
        stepsDrawerExpanded = false
        attached = false
        interactiveBoundsRef.set(emptyList())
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
     * Smoothly pulses the active floating Voice Orb ring and scale from live mic RMS [0f..1f]
     * while listening, without rebuilding the overlay window hierarchy.
     */
    fun updateMicLevel(rms: Float) {
        val clamped = rms.coerceIn(0f, 1f)
        runOnMain {
            lastMicRms = clamped
            if (!attached || (lastSnapshot.state as? AgentState.Listening)?.isMicActive != true) return@runOnMain
            activeOrbView?.setMicLevel(clamped)
            activeOrbContainer?.let { orb ->
                val targetScale = 1.0f + clamped * 0.12f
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

    private fun renderSnapshotInternal(snapshot: SessionSnapshot) {
        val ctx = appContext ?: return
        val container = chromeContainer ?: return
        val params = chromeParams ?: return
        val wm = windowManager ?: return

        guideCanvasView?.setAgentState(snapshot.state)

        val targetMode = when (snapshot.state) {
            is AgentState.Idle -> ChromeMode.IDLE_HANDLE
            is AgentState.AwaitingConfirm -> if (MainActivity.isForeground) ChromeMode.NONE else ChromeMode.CONFIRM_CARD
            is AgentState.SecurePaused -> ChromeMode.SECURE_BANNER
            is AgentState.Listening,
            is AgentState.Thinking,
            is AgentState.Acting,
            is AgentState.Guiding,
            is AgentState.UserOverride,
            -> ChromeMode.ACTIVE_DOCK
        }

        if (targetMode != ChromeMode.ACTIVE_DOCK) {
            stepsDrawerExpanded = false
        }

        if ((currentMode == ChromeMode.IDLE_HANDLE && targetMode == ChromeMode.IDLE_HANDLE ||
                currentMode == ChromeMode.SECURE_BANNER && targetMode == ChromeMode.SECURE_BANNER) &&
            container.childCount > 0
        ) {
            container.post { refreshInteractiveBounds() }
            return
        }
        if (currentMode == ChromeMode.NONE && targetMode == ChromeMode.NONE && container.childCount == 0) {
            interactiveBoundsRef.set(emptyList())
            return
        }

        stopOrbPulse()
        activeOrbContainer?.animate()?.cancel()
        activeOrbView = null
        activeOrbContainer = null
        container.removeAllViews()

        when (targetMode) {
            ChromeMode.IDLE_HANDLE -> {
                params.gravity = Gravity.TOP or Gravity.END
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = handleOffsetY.coerceIn(
                    dp(ctx, 72).coerceAtLeast(topOverlayOffsetY(ctx)),
                    (screenHeightPx(ctx) - dp(ctx, 140)).coerceAtLeast(dp(ctx, 72)),
                )
                container.addView(buildIdleHandleView(ctx))
            }

            ChromeMode.ACTIVE_DOCK -> {
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.width = (screenWidthPx(ctx) - dp(ctx, 24)).coerceAtMost(dp(ctx, 360))
                params.x = 0
                params.y = bottomOverlayOffsetY(ctx)
                container.addView(buildActiveDockView(ctx, snapshot))
            }

            ChromeMode.CONFIRM_CARD -> {
                val request = (snapshot.state as AgentState.AwaitingConfirm).request
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.width = (screenWidthPx(ctx) - dp(ctx, 24)).coerceAtMost(dp(ctx, 360))
                params.x = 0
                params.y = bottomOverlayOffsetY(ctx)
                container.addView(buildConfirmCardView(ctx, request))
            }

            ChromeMode.SECURE_BANNER -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = topOverlayOffsetY(ctx)
                container.addView(buildSecureBannerView(ctx))
            }

            ChromeMode.NONE -> {
                interactiveBoundsRef.set(emptyList())
            }
        }

        currentMode = targetMode
        runCatching { wm.updateViewLayout(container, params) }
        container.requestLayout()
        container.post { refreshInteractiveBounds() }
    }

    /**
     * Window 2 Mode A: Sleek 24dp x 64dp obsidian right-bezel handle, draggable vertically.
     */
    private fun buildIdleHandleView(ctx: Context): View {
        val handle = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 24), dp(ctx, 64))
            background = GradientDrawable().apply {
                setColor(COLOR_OBSIDIAN_GLASS)
                setStroke(dp(ctx, 1), COLOR_BORDER_SUBTLE)
                cornerRadii = floatArrayOf(
                    dp(ctx, 12).toFloat(), dp(ctx, 12).toFloat(),
                    0f, 0f,
                    0f, 0f,
                    dp(ctx, 12).toFloat(), dp(ctx, 12).toFloat(),
                )
            }
            elevation = dp(ctx, 6).toFloat()
            contentDescription = "Wake AERO Assistant"
        }

        val accentBar = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 2), dp(ctx, 24), Gravity.CENTER)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(COLOR_TEXT_PRIMARY, COLOR_ACCENT_LISTENING),
            ).apply {
                cornerRadius = dp(ctx, 2).toFloat()
            }
        }
        handle.addView(accentBar)

        val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        var startRawY = 0f
        var startWindowY = 0
        var dragged = false

        handle.setOnTouchListener { _, event ->
            val params = chromeParams ?: return@setOnTouchListener false
            val container = chromeContainer ?: return@setOnTouchListener false
            val wm = windowManager ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    startWindowY = params.y
                    dragged = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - startRawY).toInt()
                    if (abs(dy) > touchSlop) {
                        dragged = true
                        val maxY = (screenHeightPx(ctx) - dp(ctx, 120)).coerceAtLeast(dp(ctx, 72))
                        val nextY = (startWindowY + dy).coerceIn(dp(ctx, 72), maxY)
                        params.y = nextY
                        handleOffsetY = nextY
                        runCatching { wm.updateViewLayout(container, params) }
                        refreshInteractiveBounds()
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onWakeListening()
                    }
                    true
                }

                else -> false
            }
        }
        return handle
    }

    /**
     * Window 2 Mode B: Obsidian Active Dock with Live Step Pill + perfectly centered
     * [Steps] — (52dp Vector Voice Orb) — [STOP] pill.
     */
    private fun buildActiveDockView(ctx: Context, snapshot: SessionSnapshot): View {
        val state = snapshot.state
        val isVoiceRecording = state is AgentState.Listening && state.isMicActive
        val isOperatorBusy = state is AgentState.Thinking || state is AgentState.Acting
        val accentColor = accentColorFor(state)
        val maxDockWidth = (screenWidthPx(ctx) - dp(ctx, 24)).coerceAtMost(dp(ctx, 360))

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }

        // Expandable Steps Drawer (above live step pill).
        if (stepsDrawerExpanded) {
            root.addView(buildStepsDrawer(ctx, snapshot.steps, maxDockWidth))
        }

        // Live Step Pill above dock (#F2141416, 16dp radius, 1dp state-colored border).
        val captionText = captionFor(state)
        if (captionText.isNotBlank()) {
            val stepCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
                background = roundedRect(
                    fillColor = COLOR_SURFACE_GLASS,
                    radiusPx = dp(ctx, 16),
                    strokeColor = withAlpha(accentColor, 180),
                    strokeWidthPx = dp(ctx, 1),
                )
                elevation = dp(ctx, 8).toFloat()
            }

            // Metadata header row: [STEP X/Y] chip + STATE LABEL
            val metaRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }

            val stepPair = stepProgressFor(snapshot)
            if (stepPair != null) {
                val stepChip = TextView(ctx).apply {
                    text = "STEP ${stepPair.first}/${stepPair.second}"
                    setTextColor(COLOR_TEXT_PRIMARY)
                    textSize = 10.5f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2))
                    background = roundedRect(COLOR_SURFACE_2, dp(ctx, 6), COLOR_BORDER_SUBTLE, dp(ctx, 1))
                }
                metaRow.addView(
                    stepChip,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(ctx, 8) },
                )
            }

            val stateBadge = TextView(ctx).apply {
                text = stateLabelFor(state)
                setTextColor(accentColor)
                textSize = 10.5f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            metaRow.addView(stateBadge)
            stepCard.addView(metaRow)

            val captionView = TextView(ctx).apply {
                text = captionText
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 13.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                maxWidth = maxDockWidth - dp(ctx, 28)
                setPadding(0, dp(ctx, 4), 0, 0)
            }
            stepCard.addView(captionView)

            val stepCardLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(ctx, 8)
            }
            root.addView(stepCard, stepCardLp)
        }

        // Perfectly centered obsidian control pill: [Steps]  (52dp Vector Orb)  [STOP]
        val controlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
            background = roundedRect(
                fillColor = COLOR_DOCK_GLASS,
                radiusPx = dp(ctx, 999),
                strokeColor = COLOR_BORDER_SUBTLE,
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 10).toFloat()
        }

        val sideMinWidth = dp(ctx, 90)
        val sideHeight = dp(ctx, 40)

        val stepsLabel = if (snapshot.steps.isEmpty()) "Steps" else "Steps · ${snapshot.steps.size}"
        val stepsPill = makeDockButton(
            ctx = ctx,
            label = stepsLabel,
            fillColor = if (stepsDrawerExpanded) COLOR_SURFACE_2 else COLOR_SURFACE_1,
            textColor = COLOR_TEXT_PRIMARY,
            strokeColor = if (stepsDrawerExpanded) accentColor else COLOR_BORDER_SUBTLE,
            minWidthPx = sideMinWidth,
            heightPx = sideHeight,
        ) {
            stepsDrawerExpanded = !stepsDrawerExpanded
            renderSnapshotInternal(lastSnapshot)
        }

        // 52dp Obsidian Vector Voice Orb (no ugly raw text glyphs!)
        val orbContainer = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 52), dp(ctx, 52)).apply {
                marginStart = dp(ctx, 12)
                marginEnd = dp(ctx, 12)
            }
            elevation = dp(ctx, 6).toFloat()
            contentDescription = when {
                isVoiceRecording -> "Send voice command"
                isOperatorBusy -> "Stop AERO operator"
                else -> "Speak to AERO"
            }
            setOnClickListener {
                when {
                    state is AgentState.Listening && state.isMicActive -> onStopVoiceListen()
                    state is AgentState.Thinking || state is AgentState.Acting -> onHardStop("Stopped from orb")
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

        // CRED Crimson NeoPOP STOP button
        val stopPill = makeDockButton(
            ctx = ctx,
            label = "STOP",
            fillColor = COLOR_ACCENT_DANGER,
            textColor = COLOR_TEXT_PRIMARY,
            strokeColor = Color.parseColor("#FF7A66"),
            minWidthPx = sideMinWidth,
            heightPx = sideHeight,
            letterSpaced = true,
        ) {
            onHardStop("Stopped by user from overlay")
        }

        controlRow.addView(stepsPill)
        controlRow.addView(orbContainer)
        controlRow.addView(stopPill)
        root.addView(controlRow)

        return root
    }

    private fun buildStepsDrawer(
        ctx: Context,
        steps: List<StepLogEntry>,
        maxWidth: Int,
    ): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
            background = roundedRect(
                fillColor = COLOR_SURFACE_GLASS,
                radiusPx = dp(ctx, 16),
                strokeColor = COLOR_BORDER_SUBTLE,
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 10).toFloat()
            layoutParams = LinearLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(ctx, 8)
            }
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(ctx).apply {
                text = "RECENT STEPS"
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 11f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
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
        card.addView(headerRow)

        // Quick-command row.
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
        card.addView(quickRow)

        if (steps.isEmpty()) {
            card.addView(
                TextView(ctx).apply {
                    text = "No steps yet — speak a request or pick a quick action above."
                    setTextColor(COLOR_TEXT_SECONDARY)
                    textSize = 12.5f
                },
            )
        } else {
            val scroll = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(ctx, 130),
                )
            }
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            steps.takeLast(6).reversed().forEach { entry ->
                val row = TextView(ctx).apply {
                    val mark = if (entry.succeeded) "✓" else "•"
                    text = "$mark ${entry.summary}  (${entry.routeBadge} · ${entry.latencyMs}ms)"
                    setTextColor(if (entry.succeeded) COLOR_TEXT_PRIMARY else Color.parseColor("#FCA5A5"))
                    textSize = 12.5f
                    setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
                }
                list.addView(row)
            }
            scroll.addView(list)
            card.addView(scroll)
        }

        return card
    }

    /**
     * Window 2 Mode C: Plain-English Confirmation Card in Obsidian × CRED Amber.
     */
    private fun buildConfirmCardView(ctx: Context, request: ConfirmRequest): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 16), dp(ctx, 16), dp(ctx, 16))
            background = roundedRect(
                fillColor = COLOR_SURFACE_GLASS,
                radiusPx = dp(ctx, 16),
                strokeColor = COLOR_ACCENT_CONFIRM,
                strokeWidthPx = dp(ctx, 1.5f),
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
                textSize = 11f
                letterSpacing = 0.12f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        if (request.appLabel.isNotBlank()) {
            headerRow.addView(
                TextView(ctx).apply {
                    text = request.appLabel
                    setTextColor(COLOR_TEXT_PRIMARY)
                    textSize = 11f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                    background = roundedRect(COLOR_SURFACE_2, dp(ctx, 6), COLOR_BORDER_SUBTLE, dp(ctx, 1))
                },
            )
        }
        card.addView(headerRow)

        card.addView(
            TextView(ctx).apply {
                text = request.summaryTitle
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 16f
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
                background = roundedRect(COLOR_BG_INPUT, dp(ctx, 10), COLOR_BORDER_SUBTLE, dp(ctx, 1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(ctx, 14)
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
                        textSize = 13f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
                    },
                )
                row.addView(
                    TextView(ctx).apply {
                        text = value
                        setTextColor(COLOR_TEXT_PRIMARY)
                        textSize = 13f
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
        val cancelBtn = makeCardActionButton(
            ctx = ctx,
            label = "CANCEL",
            fillColor = COLOR_SURFACE_2,
            textColor = COLOR_TEXT_PRIMARY,
            strokeColor = COLOR_BORDER_SUBTLE,
        ) { onCancelConfirm() }
        val approveBtn = makeCardActionButton(
            ctx = ctx,
            label = "APPROVE",
            fillColor = COLOR_ACCENT_ACTING,
            textColor = COLOR_BG_CANVAS,
            strokeColor = Color.parseColor("#34D399"),
        ) { onApproveConfirm() }

        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 48), 1f).apply { marginEnd = dp(ctx, 8) },
        )
        buttonRow.addView(
            approveBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 48), 1f).apply { marginStart = dp(ctx, 8) },
        )
        card.addView(buttonRow)

        return card
    }

    /**
     * Window 2 Mode D: Non-Blocking Secure Screen Banner at top of screen.
     */
    private fun buildSecureBannerView(ctx: Context): View {
        val maxWidth = (screenWidthPx(ctx) - dp(ctx, 32)).coerceAtMost(dp(ctx, 372))
        val banner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
            background = roundedRect(
                fillColor = Color.parseColor("#F21A1012"),
                radiusPx = dp(ctx, 16),
                strokeColor = COLOR_ACCENT_DANGER,
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 8).toFloat()
            layoutParams = FrameLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val dot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 8), dp(ctx, 8)).apply {
                marginEnd = dp(ctx, 10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_ACCENT_DANGER)
            }
        }
        val messageView = TextView(ctx).apply {
            text = "Private screen — AERO paused. You have full control."
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dismiss = TextView(ctx).apply {
            text = "HIDE"
            setTextColor(COLOR_ACCENT_DANGER)
            textSize = 11f
            letterSpacing = 0.08f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            setOnClickListener { onCollapseToIdle() }
        }

        banner.addView(dot)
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
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.96f, 1.05f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.96f, 1.05f),
        ).apply {
            duration = 950L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopOrbPulse() {
        orbPulseAnimator?.cancel()
        orbPulseAnimator = null
    }

    private fun makeDockButton(
        ctx: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int,
        minWidthPx: Int,
        heightPx: Int,
        letterSpaced: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(textColor)
        textSize = 12.5f
        if (letterSpaced) letterSpacing = 0.08f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        maxLines = 1
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        minWidth = minWidthPx.coerceAtLeast(dp(ctx, 90))
        setPadding(dp(ctx, 14), 0, dp(ctx, 14), 0)
        background = roundedRect(fillColor, dp(ctx, 999), strokeColor, dp(ctx, 1))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, heightPx)
        setOnClickListener { onClick() }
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
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
        background = roundedRect(fillColor, dp(ctx, 999), strokeColor, dp(ctx, 1))
        setOnClickListener { onClick() }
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
        textSize = 13f
        letterSpacing = 0.08f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = roundedRect(fillColor, dp(ctx, 10), strokeColor, dp(ctx, 1))
        setOnClickListener { onClick() }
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
            "THINKING · $shortName"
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
        is AgentState.Thinking -> state.caption
        is AgentState.Acting -> state.caption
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

    private fun bottomOverlayOffsetY(ctx: Context): Int {
        val wm = windowManager
        return if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bottomInset = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            ).bottom
            bottomInset + dp(ctx, 16)
        } else {
            dp(ctx, 24)
        }
    }

    private fun topOverlayOffsetY(ctx: Context): Int {
        val wm = windowManager
        return if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val topInset = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            ).top
            topInset + dp(ctx, 8)
        } else {
            dp(ctx, 44)
        }
    }

    private fun screenWidthPx(ctx: Context): Int {
        val wm = windowManager ?: return ctx.resources.displayMetrics.widthPixels
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.width()
        } else {
            ctx.resources.displayMetrics.widthPixels
        }
    }

    private fun screenHeightPx(ctx: Context): Int {
        val wm = windowManager ?: return ctx.resources.displayMetrics.heightPixels
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.height()
        } else {
            ctx.resources.displayMetrics.heightPixels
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

    /**
     * Custom Canvas-drawn 52dp Voice Orb with obsidian #141416 core, 2.5dp animated state ring,
     * reactive audio ring, and crisp vector icon (Mic / Sparkle / Bolt / Target / Stop).
     */
    private class OrbIconView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private var agentState: AgentState = AgentState.Idle
        private var ringColor: Int = COLOR_ACCENT_LISTENING
        private var micLevel: Float = 0f

        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_SURFACE_1
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            color = COLOR_ACCENT_LISTENING
        }
        private val rmsHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.TRANSPARENT
        }
        private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 2.0f * density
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
            ringPaint.color = accent
            invalidate()
        }

        fun setMicLevel(level: Float) {
            micLevel = level.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val ringHalf = ringPaint.strokeWidth / 2f
            val radius = (minOf(w, h) / 2f) - ringHalf - 1f

            // Obsidian core
            canvas.drawCircle(cx, cy, radius, corePaint)

            // Reactive translucent inner energy glow while listening
            if ((agentState as? AgentState.Listening)?.isMicActive == true && micLevel > 0.02f) {
                val alpha = (28 + micLevel * 72f).toInt().coerceIn(0, 120)
                rmsHaloPaint.color = Color.argb(
                    alpha,
                    Color.red(ringColor),
                    Color.green(ringColor),
                    Color.blue(ringColor),
                )
                val glowRadius = radius * (0.45f + 0.45f * micLevel)
                canvas.drawCircle(cx, cy, glowRadius, rmsHaloPaint)
            }

            // 2.5dp state-colored ring
            canvas.drawCircle(cx, cy, radius, ringPaint)

            // Crisp white vector glyph
            when (agentState) {
                is AgentState.Listening, is AgentState.Idle -> drawMicIcon(canvas, cx, cy)
                is AgentState.Thinking -> drawSparkleIcon(canvas, cx, cy)
                is AgentState.Acting -> drawBoltIcon(canvas, cx, cy)
                is AgentState.Guiding -> drawTargetIcon(canvas, cx, cy)
                is AgentState.AwaitingConfirm,
                is AgentState.SecurePaused,
                is AgentState.UserOverride,
                -> drawStopSquareIcon(canvas, cx, cy)
            }
        }

        private fun drawMicIcon(canvas: Canvas, cx: Float, cy: Float) {
            val d = density
            // Capsule body
            tempRect.set(cx - 3.4f * d, cy - 8.5f * d, cx + 3.4f * d, cy + 1.5f * d)
            canvas.drawRoundRect(tempRect, 3.4f * d, 3.4f * d, iconFillPaint)
            // Cradle arc
            tempRect.set(cx - 6.6f * d, cy - 4.2f * d, cx + 6.6f * d, cy + 5.6f * d)
            canvas.drawArc(tempRect, 15f, 150f, false, iconStrokePaint)
            // Vertical stem & foot
            canvas.drawLine(cx, cy + 5.6f * d, cx, cy + 9.0f * d, iconStrokePaint)
            canvas.drawLine(cx - 3.4f * d, cy + 9.0f * d, cx + 3.4f * d, cy + 9.0f * d, iconStrokePaint)
        }

        private fun drawSparkleIcon(canvas: Canvas, cx: Float, cy: Float) {
            val d = density
            val rOuter = 8.5f * d
            val rInner = 2.6f * d
            tempPath.reset()
            tempPath.moveTo(cx, cy - rOuter)
            tempPath.quadTo(cx + rInner * 0.4f, cy - rInner * 0.4f, cx + rOuter, cy)
            tempPath.quadTo(cx + rInner * 0.4f, cy + rInner * 0.4f, cx, cy + rOuter)
            tempPath.quadTo(cx - rInner * 0.4f, cy + rInner * 0.4f, cx - rOuter, cy)
            tempPath.quadTo(cx - rInner * 0.4f, cy - rInner * 0.4f, cx, cy - rOuter)
            tempPath.close()
            canvas.drawPath(tempPath, iconFillPaint)

            // Secondary micro star at upper right
            canvas.drawCircle(cx + 6.5f * d, cy - 6.0f * d, 1.4f * d, iconFillPaint)
        }

        private fun drawBoltIcon(canvas: Canvas, cx: Float, cy: Float) {
            val d = density
            tempPath.reset()
            tempPath.moveTo(cx + 1.2f * d, cy - 9.0f * d)
            tempPath.lineTo(cx - 6.2f * d, cy + 0.8f * d)
            tempPath.lineTo(cx - 0.6f * d, cy + 0.8f * d)
            tempPath.lineTo(cx - 1.8f * d, cy + 9.0f * d)
            tempPath.lineTo(cx + 6.2f * d, cy - 1.0f * d)
            tempPath.lineTo(cx + 0.6f * d, cy - 1.0f * d)
            tempPath.close()
            canvas.drawPath(tempPath, iconFillPaint)
        }

        private fun drawTargetIcon(canvas: Canvas, cx: Float, cy: Float) {
            val d = density
            canvas.drawCircle(cx, cy, 7.2f * d, iconStrokePaint)
            canvas.drawCircle(cx, cy, 2.4f * d, iconFillPaint)
        }

        private fun drawStopSquareIcon(canvas: Canvas, cx: Float, cy: Float) {
            val d = density
            val half = 5.6f * d
            tempRect.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawRoundRect(tempRect, 2.2f * d, 2.2f * d, iconFillPaint)
        }
    }

    private companion object {
        val COLOR_BG_CANVAS = Color.parseColor("#0D0D0D")
        val COLOR_BG_INPUT = Color.parseColor("#0A0A0C")
        val COLOR_SURFACE_1 = Color.parseColor("#141416")
        val COLOR_SURFACE_2 = Color.parseColor("#1C1C1F")
        val COLOR_OBSIDIAN_GLASS = Color.parseColor("#EB0D0D0D")
        val COLOR_DOCK_GLASS = Color.parseColor("#F20D0D0D")
        val COLOR_SURFACE_GLASS = Color.parseColor("#F2141416")
        val COLOR_BORDER_SUBTLE = Color.parseColor("#27272A")
        val COLOR_TEXT_PRIMARY = Color.parseColor("#FAFAFA")
        val COLOR_TEXT_SECONDARY = Color.parseColor("#A1A1AA")
        val COLOR_TEXT_MUTED = Color.parseColor("#71717A")

        val COLOR_ACCENT_LISTENING = Color.parseColor("#22D3EE")
        val COLOR_ACCENT_THINKING = Color.parseColor("#A78BFA")
        val COLOR_ACCENT_ACTING = Color.parseColor("#06C270")
        val COLOR_ACCENT_CONFIRM = Color.parseColor("#F08D32")
        val COLOR_ACCENT_DANGER = Color.parseColor("#EE4D37")
    }
}
