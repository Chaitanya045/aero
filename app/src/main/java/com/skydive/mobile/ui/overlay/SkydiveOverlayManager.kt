package com.skydive.mobile.ui.overlay

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.ui.MainActivity
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Consumer TYPE_ACCESSIBILITY_OVERLAY manager (zero SYSTEM_ALERT_WINDOW needed).
 *
 * Manages 2 lightweight overlay windows:
 * - Window 1: Full-screen pass-through [GuideCanvasView] for ambient aura & highlights.
 * - Window 2: Compact interactive chrome switching cleanly between Idle Edge Handle,
 *   Active Breathing Voice Orb Dock, Plain-English Confirmation Card, and Non-Blocking
 *   Secure Screen Banner.
 */
class SkydiveOverlayManager(
    private val onWakeListening: () -> Unit,
    private val onCollapseToIdle: () -> Unit,
    private val onHardStop: (String) -> Unit,
    private val onApproveConfirm: () -> Unit,
    private val onCancelConfirm: () -> Unit,
    private val onQuickCommand: (String) -> Unit,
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

    private var currentMode: ChromeMode = ChromeMode.NONE
    private var lastSnapshot: SessionSnapshot = SessionSnapshot()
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_SECURE,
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_SECURE,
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
            if (!attached) return@runOnMain
            renderSnapshotInternal(snapshot)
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

        // Preserve idle handle and secure banner instances across redundant snapshot updates.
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
        container.removeAllViews()

        when (targetMode) {
            ChromeMode.IDLE_HANDLE -> {
                params.gravity = Gravity.TOP or Gravity.END
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = handleOffsetY.coerceIn(dp(ctx, 72), (screenHeightPx(ctx) - dp(ctx, 140)).coerceAtLeast(dp(ctx, 72)))
                container.addView(buildIdleHandleView(ctx))
            }

            ChromeMode.ACTIVE_DOCK -> {
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = dp(ctx, 24)
                container.addView(buildActiveDockView(ctx, snapshot))
            }

            ChromeMode.CONFIRM_CARD -> {
                val request = (snapshot.state as AgentState.AwaitingConfirm).request
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = dp(ctx, 24)
                container.addView(buildConfirmCardView(ctx, request))
            }

            ChromeMode.SECURE_BANNER -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.x = 0
                params.y = dp(ctx, 44)
                container.addView(buildSecureBannerView(ctx))
            }

            ChromeMode.NONE -> {
                interactiveBoundsRef.set(emptyList())
            }
        }

        currentMode = targetMode
        runCatching { wm.updateViewLayout(container, params) }
        container.post { refreshInteractiveBounds() }
    }

    /**
     * Window 2 Mode A: Sleek 28dp x 64dp right-bezel handle, draggable vertically.
     * Leaves >95% of the screen completely unobstructed.
     */
    private fun buildIdleHandleView(ctx: Context): View {
        val handle = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 28), dp(ctx, 64))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6111827"))
                setStroke(dp(ctx, 1), Color.parseColor("#6638BDF8"))
                cornerRadii = floatArrayOf(
                    dp(ctx, 14).toFloat(), dp(ctx, 14).toFloat(),
                    0f, 0f,
                    0f, 0f,
                    dp(ctx, 14).toFloat(), dp(ctx, 14).toFloat(),
                )
            }
            elevation = dp(ctx, 6).toFloat()
            contentDescription = "Wake Skydive Assistant"
        }

        val accentBar = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 4), dp(ctx, 28), Gravity.CENTER).apply {
                marginStart = dp(ctx, 2)
            }
            background = roundedRect(Color.parseColor("#38BDF8"), dp(ctx, 2))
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
     * Window 2 Mode B: Active Breathing Voice Orb Dock + compact 1-2 line caption
     * + expandable Steps drawer.
     */
    private fun buildActiveDockView(ctx: Context, snapshot: SessionSnapshot): View {
        val state = snapshot.state
        val accentColor = accentColorFor(state)
        val maxDockWidth = (screenWidthPx(ctx) - dp(ctx, 32)).coerceAtMost(dp(ctx, 360))

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(maxDockWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Expandable Steps Drawer (above caption bubble).
        if (stepsDrawerExpanded) {
            root.addView(buildStepsDrawer(ctx, snapshot.steps, maxDockWidth))
        }

        // Compact 1-2 line rolling caption bubble.
        val captionText = captionFor(state)
        if (captionText.isNotBlank()) {
            val captionBubble = TextView(ctx).apply {
                text = captionText
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 14f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10))
                background = roundedRect(
                    fillColor = Color.parseColor("#EB0F172A"),
                    radiusPx = dp(ctx, 18),
                    strokeColor = withAlpha(accentColor, 175),
                    strokeWidthPx = dp(ctx, 1),
                )
                elevation = dp(ctx, 6).toFloat()
            }
            val captionLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(ctx, 10)
            }
            root.addView(captionBubble, captionLp)
        }

        // Bottom control row: [Steps pill]   (56dp Breathing Orb)   [Red Stop pill]
        val controlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
            background = roundedRect(
                fillColor = Color.parseColor("#E60F172A"),
                radiusPx = dp(ctx, 34),
                strokeColor = Color.parseColor("#334155"),
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 8).toFloat()
        }

        val stepsLabel = if (snapshot.steps.isEmpty()) "Steps" else "Steps · ${snapshot.steps.size}"
        val stepsPill = makePillButton(
            ctx = ctx,
            label = stepsLabel,
            fillColor = if (stepsDrawerExpanded) Color.parseColor("#1E3A5F") else Color.parseColor("#1E293B"),
            textColor = Color.parseColor("#E2E8F0"),
            strokeColor = if (stepsDrawerExpanded) Color.parseColor("#38BDF8") else Color.parseColor("#334155"),
        ) {
            stepsDrawerExpanded = !stepsDrawerExpanded
            renderSnapshotInternal(lastSnapshot)
        }

        // 56dp Breathing Voice Orb.
        val orb = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 56), dp(ctx, 56)).apply {
                marginStart = dp(ctx, 14)
                marginEnd = dp(ctx, 14)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentColor)
                setStroke(dp(ctx, 3), withAlpha(Color.WHITE, 190))
            }
            elevation = dp(ctx, 6).toFloat()
            contentDescription = "Skydive Voice Orb"
            setOnClickListener {
                if (state is AgentState.Listening) {
                    onCollapseToIdle()
                } else {
                    onWakeListening()
                }
            }
            setOnLongClickListener {
                onCollapseToIdle()
                true
            }
        }
        val orbLabel = TextView(ctx).apply {
            text = orbGlyphFor(state)
            setTextColor(Color.parseColor("#0B101B"))
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        orb.addView(orbLabel)
        startOrbPulse(orb)

        val stopPill = makePillButton(
            ctx = ctx,
            label = "Stop",
            fillColor = Color.parseColor("#DC2626"),
            textColor = Color.WHITE,
            strokeColor = Color.parseColor("#F87171"),
        ) {
            onHardStop("Stopped by user from overlay")
        }

        controlRow.addView(stepsPill)
        controlRow.addView(orb)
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
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            background = roundedRect(
                fillColor = Color.parseColor("#F2111827"),
                radiusPx = dp(ctx, 18),
                strokeColor = Color.parseColor("#334155"),
                strokeWidthPx = dp(ctx, 1),
            )
            elevation = dp(ctx, 8).toFloat()
            layoutParams = LinearLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(ctx, 10)
            }
        }

        // Drawer header with Minimize action.
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(ctx).apply {
                text = "Recent Steps"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        headerRow.addView(
            makePillButton(
                ctx = ctx,
                label = "Minimize",
                fillColor = Color.parseColor("#1E293B"),
                textColor = Color.parseColor("#94A3B8"),
                strokeColor = Color.parseColor("#334155"),
                compact = true,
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
            val chip = makePillButton(
                ctx = ctx,
                label = cmd,
                fillColor = Color.parseColor("#1E293B"),
                textColor = Color.parseColor("#BAE6FD"),
                strokeColor = Color.parseColor("#38BDF8"),
                compact = true,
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
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 13f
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
                    setTextColor(if (entry.succeeded) Color.parseColor("#E2E8F0") else Color.parseColor("#FCA5A5"))
                    textSize = 13f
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
     * Window 2 Mode C: Plain-English Confirmation Card.
     * Shows ONLY human-readable fields from [ConfirmRequest] — NO monospace dev coordinates,
     * NO countdown timer.
     */
    private fun buildConfirmCardView(ctx: Context, request: ConfirmRequest): View {
        val cardWidth = (screenWidthPx(ctx) - dp(ctx, 32)).coerceAtMost(dp(ctx, 356))
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 16), dp(ctx, 18), dp(ctx, 16))
            background = roundedRect(
                fillColor = Color.parseColor("#F5111827"),
                radiusPx = dp(ctx, 22),
                strokeColor = Color.parseColor("#F59E0B"),
                strokeWidthPx = dp(ctx, 2),
            )
            elevation = dp(ctx, 12).toFloat()
            layoutParams = FrameLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Header row: Confirm Action + App Label badge.
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(ctx).apply {
                text = "Confirm Action"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 13f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        if (request.appLabel.isNotBlank()) {
            headerRow.addView(
                TextView(ctx).apply {
                    text = request.appLabel
                    setTextColor(Color.parseColor("#E2E8F0"))
                    textSize = 12f
                    setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
                    background = roundedRect(Color.parseColor("#1E293B"), dp(ctx, 10))
                },
            )
        }
        card.addView(headerRow)

        // Plain-English summary title.
        card.addView(
            TextView(ctx).apply {
                text = request.summaryTitle
                setTextColor(Color.WHITE)
                textSize = 17f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(ctx, 8)
                    bottomMargin = dp(ctx, 10)
                }
            },
        )

        // Clean key-value rows from ConfirmRequest.fields.
        if (request.fields.isNotEmpty()) {
            val fieldsBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                background = roundedRect(Color.parseColor("#1E293B"), dp(ctx, 12))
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
                        setTextColor(Color.parseColor("#94A3B8"))
                        textSize = 14f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
                    },
                )
                row.addView(
                    TextView(ctx).apply {
                        text = value
                        setTextColor(Color.WHITE)
                        textSize = 14f
                        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f)
                    },
                )
                fieldsBox.addView(row)
            }
            card.addView(fieldsBox)
        }

        // Action buttons: Cancel & Green Approve.
        val buttonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = makeCardActionButton(
            ctx = ctx,
            label = "Cancel",
            fillColor = Color.parseColor("#334155"),
            textColor = Color.WHITE,
        ) { onCancelConfirm() }
        val approveBtn = makeCardActionButton(
            ctx = ctx,
            label = "Approve",
            fillColor = Color.parseColor("#10B981"),
            textColor = Color.parseColor("#052E16"),
        ) { onApproveConfirm() }

        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 46), 1f).apply { marginEnd = dp(ctx, 8) },
        )
        buttonRow.addView(
            approveBtn,
            LinearLayout.LayoutParams(0, dp(ctx, 46), 1f).apply { marginStart = dp(ctx, 8) },
        )
        card.addView(buttonRow)

        return card
    }

    /**
     * Window 2 Mode D: Non-Blocking Secure Screen Banner at top of screen.
     * Leaves the entire underlying banking/private screen visible and usable.
     */
    private fun buildSecureBannerView(ctx: Context): View {
        val maxWidth = (screenWidthPx(ctx) - dp(ctx, 28)).coerceAtMost(dp(ctx, 372))
        val banner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
            background = roundedRect(
                fillColor = Color.parseColor("#F01F1215"),
                radiusPx = dp(ctx, 22),
                strokeColor = Color.parseColor("#EF4444"),
                strokeWidthPx = dp(ctx, 1.5f),
            )
            elevation = dp(ctx, 8).toFloat()
            layoutParams = FrameLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val dot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 10), dp(ctx, 10)).apply {
                marginEnd = dp(ctx, 10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EF4444"))
            }
        }
        val messageView = TextView(ctx).apply {
            text = "Banking/private screen — AI paused. You have full control."
            setTextColor(Color.parseColor("#FEE2E2"))
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dismiss = TextView(ctx).apply {
            text = "Hide"
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 12f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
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
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.07f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.07f),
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

    private fun makePillButton(
        ctx: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int,
        compact: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val hPad = if (compact) dp(ctx, 10) else dp(ctx, 16)
        val vPad = if (compact) dp(ctx, 6) else dp(ctx, 10)
        return TextView(ctx).apply {
            text = label
            setTextColor(textColor)
            textSize = if (compact) 12f else 14f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(hPad, vPad, hPad, vPad)
            background = roundedRect(fillColor, dp(ctx, 20), strokeColor, dp(ctx, 1))
            setOnClickListener { onClick() }
        }
    }

    private fun makeCardActionButton(
        ctx: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        onClick: () -> Unit,
    ): TextView {
        return TextView(ctx).apply {
            text = label
            setTextColor(textColor)
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedRect(fillColor, dp(ctx, 14))
            setOnClickListener { onClick() }
        }
    }

    private fun captionFor(state: AgentState): String = when (state) {
        is AgentState.Idle -> ""
        is AgentState.Listening -> state.caption.ifBlank { "Listening..." }
        is AgentState.Thinking -> "${state.caption} · ${state.routeLabel}"
        is AgentState.Acting -> state.caption
        is AgentState.Guiding -> state.caption.ifBlank { "Tap ${state.label}" }
        is AgentState.AwaitingConfirm -> state.request.summaryTitle
        is AgentState.SecurePaused -> state.reason
        is AgentState.UserOverride -> "Paused — ${state.reason}"
    }

    private fun orbGlyphFor(state: AgentState): String = when (state) {
        is AgentState.Listening -> "MIC"
        is AgentState.Thinking -> "AI"
        is AgentState.Acting -> "GO"
        is AgentState.Guiding -> "TIP"
        is AgentState.UserOverride -> "OFF"
        else -> "SKY"
    }

    private fun accentColorFor(state: AgentState): Int = when (state) {
        is AgentState.Listening -> Color.parseColor("#22D3EE")
        is AgentState.Thinking -> Color.parseColor("#A78BFA")
        is AgentState.Acting -> Color.parseColor("#10B981")
        is AgentState.Guiding -> Color.parseColor("#38BDF8")
        is AgentState.AwaitingConfirm -> Color.parseColor("#F59E0B")
        is AgentState.SecurePaused, is AgentState.UserOverride -> Color.parseColor("#EF4444")
        is AgentState.Idle -> Color.parseColor("#38BDF8")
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

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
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
}
