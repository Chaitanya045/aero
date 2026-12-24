package com.skydive.mobile.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.SessionSnapshot
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var host: MainAppHost? = null
    private lateinit var fallbackConfigStore: ConfigStore

    // Dynamic UI references updated from SessionSnapshot.
    private lateinit var statusPillView: TextView
    private lateinit var a11yStatusBadge: TextView
    private lateinit var a11yActionBtn: TextView
    private lateinit var sideloadHelpPanel: LinearLayout
    private lateinit var sideloadToggleBtn: TextView

    private lateinit var captureStatusBadge: TextView
    private lateinit var captureActionBtn: TextView

    private lateinit var micStatusBadge: TextView
    private lateinit var micActionBtn: TextView

    private val modeButtons = mutableMapOf<ExecutionMode, TextView>()
    private lateinit var commandInput: EditText
    private lateinit var inlineConfirmBanner: LinearLayout
    private lateinit var inlineConfirmTitle: TextView
    private lateinit var inlineConfirmDetails: TextView

    private val modelChips = mutableMapOf<String, TextView>()
    private lateinit var modelHintView: TextView
    private lateinit var apiKeyStatusView: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var testConnectionBtn: TextView
    private lateinit var connectionResultView: TextView

    private lateinit var latencyValueView: TextView
    private lateinit var routeValueView: TextView
    private lateinit var stepsContainer: LinearLayout

    private var sideloadExpanded = false
    private var lastSnapshot: SessionSnapshot = SessionSnapshot()
    private var lastBiometricPromptId: String? = null
    private var activeConfirmDialog: AlertDialog? = null
    private var pendingVoiceAfterMicGrant = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            host?.startScreenCapture(result.resultCode, data)
            toast("Screen sharing started")
        } else {
            toast("Screen sharing was cancelled")
        }
        host?.refreshSystemStatus()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        updateMicRow()
        if (granted) {
            toast("Microphone allowed")
            if (pendingVoiceAfterMicGrant) {
                pendingVoiceAfterMicGrant = false
                host?.startVoiceListen()
            }
        } else {
            pendingVoiceAfterMicGrant = false
            toast("Microphone permission is needed for voice commands")
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional notification permission for API 33+ */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = skydiveHost()
        fallbackConfigStore = host?.configStore ?: ConfigStore(this)

        setContentView(buildRootLayout())
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        requestNotificationsIfNeeded()

        val activeHost = host
        if (activeHost != null) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    activeHost.sessionFlow.collect { snapshot ->
                        renderSnapshot(snapshot)
                    }
                }
            }
        } else {
            renderSnapshot(
                SessionSnapshot(
                    mode = configStore().executionMode,
                    activeModelId = configStore().modelId,
                ),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        updateMicRow()
        updateApiKeyStatus()
        host?.refreshSystemStatus()
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
    }

    override fun onDestroy() {
        activeConfirmDialog?.dismiss()
        activeConfirmDialog = null
        super.onDestroy()
    }

    private fun configStore(): ConfigStore = host?.configStore ?: fallbackConfigStore

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
        }
        val baseLeft = dp(18)
        val baseTop = dp(22)
        val baseRight = dp(18)
        val baseBottom = dp(36)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(baseLeft, baseTop, baseRight, baseBottom)
        }

        content.addView(buildHeader())
        content.addView(buildInlineConfirmBanner())
        content.addView(buildSetupChecklistCard())
        content.addView(buildQuickActionCard())
        content.addView(buildOpenCodeGoCard())
        content.addView(buildSpeedAndActivityCard())

        scroll.addView(content)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            content.setPadding(
                baseLeft + insets.left,
                baseTop + insets.top,
                baseRight + insets.right,
                baseBottom + insets.bottom,
            )
            windowInsets
        }
        return scroll
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(18)
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(this).apply {
                text = "Skydive Mobile"
                setTextColor(Color.WHITE)
                textSize = 24f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            },
        )
        titleCol.addView(
            TextView(this).apply {
                text = "Hands-free screen assistant"
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 14f
            },
        )

        statusPillView = TextView(this).apply {
            text = "Setup Needed"
            setTextColor(Color.parseColor("#FEF3C7"))
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedRect(Color.parseColor("#78350F"), dp(16), Color.parseColor("#F59E0B"), dp(1))
        }

        row.addView(titleCol)
        row.addView(statusPillView)
        return row
    }

    private fun buildInlineConfirmBanner(): View {
        inlineConfirmBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(
                fillColor = Color.parseColor("#2A1F0D"),
                radiusPx = dp(16),
                strokeColor = Color.parseColor("#F59E0B"),
                strokeWidthPx = dp(1.5f),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(14)
            }
        }

        inlineConfirmTitle = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 16f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        inlineConfirmDetails = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, dp(4), 0, dp(12))
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            makeButton("Cancel", Color.parseColor("#334155"), Color.WHITE) {
                host?.cancelPendingConfirm()
            },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) },
        )
        btnRow.addView(
            makeButton("Verify & Approve", Color.parseColor("#10B981"), Color.parseColor("#052E16")) {
                val req = (lastSnapshot.state as? AgentState.AwaitingConfirm)?.request
                if (req != null) {
                    launchBiometricConfirmation(req)
                } else {
                    host?.approvePendingConfirm()
                }
            },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(8) },
        )

        inlineConfirmBanner.addView(inlineConfirmTitle)
        inlineConfirmBanner.addView(inlineConfirmDetails)
        inlineConfirmBanner.addView(btnRow)
        return inlineConfirmBanner
    }

    private fun buildSetupChecklistCard(): View {
        val card = makeCard("3-Tap Setup")

        // 1. Accessibility Service row
        val (a11yRow, a11yBadge, a11yBtn) = makeChecklistRow(
            title = "1. Assistant Control",
            subtitle = "Reads buttons & shows floating Guide overlay",
            actionText = "Enable",
        ) {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                toast("Open Settings > Accessibility > Skydive Mobile")
            }
        }
        a11yStatusBadge = a11yBadge
        a11yActionBtn = a11yBtn
        card.addView(a11yRow)

        // Sideload Help expandable tip
        sideloadToggleBtn = TextView(this).apply {
            text = "Sideload Help (Restricted Settings) ▾"
            setTextColor(COLOR_ACCENT_SKY)
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener {
                sideloadExpanded = !sideloadExpanded
                sideloadHelpPanel.visibility = if (sideloadExpanded) View.VISIBLE else View.GONE
                sideloadToggleBtn.text = if (sideloadExpanded) {
                    "Sideload Help (Restricted Settings) ▴"
                } else {
                    "Sideload Help (Restricted Settings) ▾"
                }
            }
        }
        card.addView(sideloadToggleBtn)

        sideloadHelpPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = roundedRect(Color.parseColor("#0F172A"), dp(12), Color.parseColor("#1E3A5F"), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10)
            }
        }
        sideloadHelpPanel.addView(
            TextView(this).apply {
                text = "If Android grays out Skydive in Accessibility:\n" +
                    "1. Tap Open App Info below.\n" +
                    "2. Tap the 3-dot menu (⋮) in the top-right corner.\n" +
                    "3. Tap Allow restricted settings, then enable Accessibility."
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13f
                setLineSpacing(dp(3).toFloat(), 1f)
            },
        )
        sideloadHelpPanel.addView(
            makeButton("Open App Info", Color.parseColor("#1E3A5F"), Color.parseColor("#E0F2FE")) {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                )
                startActivity(intent)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(40),
                ).apply { topMargin = dp(10) }
            },
        )
        card.addView(sideloadHelpPanel)

        card.addView(makeDivider())

        // 2. Screen Sharing row
        val (capRow, capBadge, capBtn) = makeChecklistRow(
            title = "2. Screen Sharing",
            subtitle = "Lets Cloud AI see visual icons & images",
            actionText = "Start Screen Share",
        ) {
            if (lastSnapshot.screenCaptureActive) {
                host?.stopScreenCapture()
                toast("Screen sharing stopped")
            } else {
                launchScreenCapturePrompt()
            }
        }
        captureStatusBadge = capBadge
        captureActionBtn = capBtn
        card.addView(capRow)

        card.addView(makeDivider())

        // 3. Microphone row
        val (micRow, micBadge, micBtn) = makeChecklistRow(
            title = "3. Microphone",
            subtitle = "Speak natural requests hands-free",
            actionText = "Allow Mic",
        ) {
            if (!hasMicPermission()) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                toast("Microphone is already allowed")
            }
        }
        micStatusBadge = micBadge
        micActionBtn = micBtn
        card.addView(micRow)

        updateMicRow()
        return card
    }

    private fun buildQuickActionCard(): View {
        val card = makeCard("Quick Action & Preview")

        // Mode pills: Act | Guide (Point Only) | Dry-Run (0 Taps)
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        val modeOptions = listOf(
            ExecutionMode.ACT to "Act",
            ExecutionMode.GUIDE to "Guide (Point Only)",
            ExecutionMode.DRY_RUN to "Dry-Run (0 Taps)",
        )
        modeOptions.forEachIndexed { idx, (mode, label) ->
            val pill = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    configStore().executionMode = mode
                    host?.setMode(mode)
                    updateModePills(mode)
                }
            }
            modeButtons[mode] = pill
            modeRow.addView(
                pill,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                },
            )
        }
        card.addView(modeRow)

        // 1-Tap Dry-Run Preview + Open Test Lab buttons
        val demoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }
        demoRow.addView(
            makeButton("Try 1-Tap Dry-Run Preview", Color.parseColor("#0284C7"), Color.WHITE) {
                host?.runDryRunDemo() ?: toast("Runtime not attached yet")
            },
            LinearLayout.LayoutParams(0, dp(44), 1.25f).apply { marginEnd = dp(8) },
        )
        demoRow.addView(
            makeButton("Open Test Lab", Color.parseColor("#1E293B"), Color.parseColor("#E2E8F0"), Color.parseColor("#38BDF8")) {
                startActivity(Intent(this, FixtureActivity::class.java))
            },
            LinearLayout.LayoutParams(0, dp(44), 0.85f),
        )
        card.addView(demoRow)

        // Text command input
        commandInput = EditText(this).apply {
            hint = "Try: Open Maps, Scroll down, Show me Dark Theme"
            setHintTextColor(COLOR_TEXT_MUTED)
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedRect(Color.parseColor("#0F172A"), dp(12), COLOR_CARD_BORDER, dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(commandInput)

        // Sample quick-command suggestions
        val sampleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        listOf("Open Maps", "Scroll down", "Show me Dark Theme").forEachIndexed { idx, sample ->
            val chip = TextView(this).apply {
                text = sample
                setTextColor(Color.parseColor("#BAE6FD"))
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedRect(Color.parseColor("#0F172A"), dp(14), Color.parseColor("#1E3A5F"), dp(1))
                setOnClickListener {
                    commandInput.setText(sample)
                    commandInput.setSelection(sample.length)
                }
            }
            sampleRow.addView(
                chip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = dp(6)
                },
            )
        }
        card.addView(sampleRow)

        // Action row: Speak | Run | Stop
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(
            makeButton("Speak", Color.parseColor("#0891B2"), Color.WHITE) {
                if (hasMicPermission()) {
                    host?.startVoiceListen()
                } else {
                    pendingVoiceAfterMicGrant = true
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) },
        )
        actionRow.addView(
            makeButton("Run", Color.parseColor("#2563EB"), Color.WHITE) {
                val cmd = commandInput.text?.toString()?.trim().orEmpty()
                if (cmd.isEmpty()) {
                    toast("Type a request or tap Speak")
                } else {
                    host?.submitCommand(cmd)
                }
            },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) },
        )
        actionRow.addView(
            makeButton("Stop", Color.parseColor("#DC2626"), Color.WHITE) {
                host?.hardStop("Stopped by user from app")
            },
            LinearLayout.LayoutParams(0, dp(44), 0.9f),
        )
        card.addView(actionRow)

        return card
    }

    private fun buildOpenCodeGoCard(): View {
        val card = makeCard("OpenCode Go Cloud AI")

        // Model chips in a clean 2x2 grid so every model name reads comfortably.
        val shortLabels = mapOf(
            OpenCodeGoModels.DEFAULT_VISION_MODEL to "GPT-6 Luna",
            OpenCodeGoModels.FAST_VISION_MODEL to "GLM-5.3 Flash",
            OpenCodeGoModels.BUDGET_VISION_MODEL to "DeepSeek V4.1 Flash",
            OpenCodeGoModels.MULTIMODAL_MODEL to "Gemini 4 Argon",
        )
        val specs = OpenCodeGoModels.catalog
        specs.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            }
            pair.forEachIndexed { idx, spec ->
                val chip = TextView(this).apply {
                    text = shortLabels[spec.id] ?: spec.displayName
                    textSize = 13f
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener {
                        configStore().modelId = spec.id
                        host?.setModel(spec.id)
                        updateModelChips(spec.id)
                    }
                }
                modelChips[spec.id] = chip
                row.addView(
                    chip,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(8)
                    },
                )
            }
            card.addView(row)
        }

        modelHintView = TextView(this).apply {
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 13f
            setPadding(0, dp(2), 0, dp(12))
        }
        card.addView(modelHintView)

        // Masked API key status + optional override field
        apiKeyStatusView = TextView(this).apply {
            textSize = 13.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(apiKeyStatusView)

        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        apiKeyInput = EditText(this).apply {
            hint = "Paste custom API key (optional)"
            setHintTextColor(COLOR_TEXT_MUTED)
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(Color.parseColor("#0F172A"), dp(10), COLOR_CARD_BORDER, dp(1))
        }
        val saveKeyBtn = makeButton("Save", Color.parseColor("#1E293B"), Color.WHITE, COLOR_CARD_BORDER) {
            val entered = apiKeyInput.text?.toString()?.trim().orEmpty()
            if (entered.isEmpty()) {
                configStore().clearApiKeyOverride()
                toast("Reverted to default local key")
            } else {
                configStore().apiKey = entered
                apiKeyInput.setText("")
                toast("Custom API key saved")
            }
            updateApiKeyStatus()
        }
        keyRow.addView(apiKeyInput, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        keyRow.addView(saveKeyBtn, LinearLayout.LayoutParams(dp(76), dp(42)))
        card.addView(keyRow)

        // Test OpenCode Go Connection button
        testConnectionBtn = makeButton("Test OpenCode Go Connection", Color.parseColor("#1D4ED8"), Color.WHITE) {
            runConnectionTest()
        }
        card.addView(
            testConnectionBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)),
        )

        connectionResultView = TextView(this).apply {
            textSize = 13.5f
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        card.addView(connectionResultView)

        updateApiKeyStatus()
        return card
    }

    private fun buildSpeedAndActivityCard(): View {
        val card = makeCard("Live Speed & Activity")

        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        val (latBox, latVal) = makeMetricTile("Last Latency", "—")
        val (routeBox, routeVal) = makeMetricTile("Route", "Ready")
        latencyValueView = latVal
        routeValueView = routeVal

        metricsRow.addView(latBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        metricsRow.addView(routeBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(metricsRow)

        card.addView(
            TextView(this).apply {
                text = "Recent Steps"
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 13f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            },
        )

        stepsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(stepsContainer)

        return card
    }

    private fun renderSnapshot(snapshot: SessionSnapshot) {
        lastSnapshot = snapshot

        // Header status pill
        val (pillText, pillBg, pillStroke, pillFg) = when (snapshot.state) {
            is AgentState.Acting -> Quad("Acting", "#064E3B", "#10B981", "#A7F3D0")
            is AgentState.Listening -> Quad("Listening", "#164E63", "#22D3EE", "#CFFAFE")
            is AgentState.Thinking -> Quad("Thinking", "#3B0764", "#A78BFA", "#EDE9FE")
            is AgentState.Guiding -> Quad("Guiding", "#0C4A6E", "#38BDF8", "#E0F2FE")
            is AgentState.AwaitingConfirm -> Quad("Confirming", "#78350F", "#F59E0B", "#FEF3C7")
            is AgentState.SecurePaused -> Quad("Private Paused", "#7F1D1D", "#EF4444", "#FEE2E2")
            is AgentState.UserOverride -> Quad("Paused", "#7F1D1D", "#EF4444", "#FEE2E2")
            is AgentState.Idle -> if (snapshot.accessibilityConnected) {
                Quad("Ready", "#064E3B", "#10B981", "#A7F3D0")
            } else {
                Quad("Setup Needed", "#78350F", "#F59E0B", "#FEF3C7")
            }
        }
        statusPillView.text = pillText
        statusPillView.setTextColor(Color.parseColor(pillFg))
        statusPillView.background = roundedRect(
            Color.parseColor(pillBg),
            dp(16),
            Color.parseColor(pillStroke),
            dp(1),
        )

        // Accessibility row
        if (snapshot.accessibilityConnected) {
            a11yStatusBadge.text = "ON"
            a11yStatusBadge.setTextColor(Color.parseColor("#6EE7B7"))
            a11yActionBtn.text = "Settings"
            a11yActionBtn.background = roundedRect(Color.parseColor("#1E293B"), dp(10))
        } else {
            a11yStatusBadge.text = "OFF"
            a11yStatusBadge.setTextColor(Color.parseColor("#FCD34D"))
            a11yActionBtn.text = "Enable"
            a11yActionBtn.background = roundedRect(Color.parseColor("#2563EB"), dp(10))
        }

        // Screen sharing row
        if (snapshot.screenCaptureActive) {
            captureStatusBadge.text = "Active"
            captureStatusBadge.setTextColor(Color.parseColor("#6EE7B7"))
            captureActionBtn.text = "Stop"
            captureActionBtn.background = roundedRect(Color.parseColor("#334155"), dp(10))
        } else {
            captureStatusBadge.text = "Off"
            captureStatusBadge.setTextColor(Color.parseColor("#94A3B8"))
            captureActionBtn.text = "Start Screen Share"
            captureActionBtn.background = roundedRect(Color.parseColor("#2563EB"), dp(10))
        }

        updateModePills(snapshot.mode)
        updateModelChips(snapshot.activeModelId)

        // Metrics & recent steps
        val metrics = snapshot.lastMetrics
        if (metrics != null) {
            latencyValueView.text = "${formatNumber(metrics.totalMs)} ms"
            routeValueView.text = metrics.route
        } else {
            latencyValueView.text = "—"
            routeValueView.text = "Ready"
        }

        stepsContainer.removeAllViews()
        if (snapshot.steps.isEmpty()) {
            stepsContainer.addView(
                TextView(this).apply {
                    text = "No actions run yet. Try 1-Tap Dry-Run Preview or Open Test Lab."
                    setTextColor(COLOR_TEXT_MUTED)
                    textSize = 13.5f
                },
            )
        } else {
            snapshot.steps.takeLast(6).reversed().forEach { step ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(6))
                }
                row.addView(
                    TextView(this).apply {
                        val icon = if (step.succeeded) "✓" else "•"
                        text = "$icon ${step.summary}"
                        setTextColor(if (step.succeeded) Color.WHITE else Color.parseColor("#FCA5A5"))
                        textSize = 14f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                row.addView(
                    TextView(this).apply {
                        text = "${step.routeBadge} · ${step.latencyMs}ms"
                        setTextColor(COLOR_TEXT_MUTED)
                        textSize = 12f
                    },
                )
                stepsContainer.addView(row)
            }
        }

        // Inline confirmation & BiometricPrompt handling
        val confirmState = snapshot.state as? AgentState.AwaitingConfirm
        if (confirmState != null) {
            val req = confirmState.request
            inlineConfirmBanner.visibility = View.VISIBLE
            inlineConfirmTitle.text = "${req.summaryTitle} (${req.appLabel})"
            inlineConfirmDetails.text = req.fields.joinToString("\n") { (k, v) -> "$k: $v" }
            if (req.requiresBiometric && lastBiometricPromptId != req.id) {
                lastBiometricPromptId = req.id
                launchBiometricConfirmation(req)
            }
        } else {
            inlineConfirmBanner.visibility = View.GONE
            lastBiometricPromptId = null
            activeConfirmDialog?.dismiss()
            activeConfirmDialog = null
        }
    }

    private fun launchBiometricConfirmation(request: ConfirmRequest) {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val canAuth = BiometricManager.from(this).canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // Fallback confirmation dialog on devices/emulators without enrolled screen lock.
            val body = buildString {
                append(request.summaryTitle)
                if (request.fields.isNotEmpty()) {
                    append("\n\n")
                    request.fields.forEach { (k, v) -> append("$k: $v\n") }
                }
            }.trim()
            activeConfirmDialog?.dismiss()
            activeConfirmDialog = AlertDialog.Builder(this)
                .setTitle("Confirm ${request.appLabel}")
                .setMessage(body)
                .setPositiveButton("Approve") { _, _ ->
                    activeConfirmDialog = null
                    host?.approvePendingConfirm()
                }
                .setNegativeButton("Cancel") { _, _ ->
                    activeConfirmDialog = null
                    host?.cancelPendingConfirm()
                }
                .setOnCancelListener {
                    activeConfirmDialog = null
                    host?.cancelPendingConfirm()
                }
                .show()
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    host?.approvePendingConfirm()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) {
                        host?.cancelPendingConfirm()
                    }
                }
            },
        )

        val subtitle = request.fields.joinToString(" · ") { "${it.first}: ${it.second}" }
            .ifBlank { request.appLabel }
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(request.summaryTitle)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun launchScreenCapturePrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            toast("Screen sharing service unavailable")
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    private fun runConnectionTest() {
        val activeHost = host
        if (activeHost == null) {
            connectionResultView.visibility = View.VISIBLE
            connectionResultView.text = "App runtime is still starting"
            connectionResultView.setTextColor(Color.parseColor("#FCD34D"))
            return
        }
        testConnectionBtn.isEnabled = false
        testConnectionBtn.text = "Testing connection..."
        connectionResultView.visibility = View.VISIBLE
        connectionResultView.text = "Contacting OpenCode Go..."
        connectionResultView.setTextColor(COLOR_TEXT_MUTED)

        lifecycleScope.launch {
            val result = activeHost.testOpenCodeGoConnection()
            testConnectionBtn.isEnabled = true
            testConnectionBtn.text = "Test OpenCode Go Connection"
            result.onSuccess { (modelLabel, latencyMs) ->
                connectionResultView.text = "Connected in ${formatNumber(latencyMs)} ms ✓ ($modelLabel)"
                connectionResultView.setTextColor(Color.parseColor("#34D399"))
            }.onFailure { err ->
                connectionResultView.text = "Connection failed: ${err.message ?: "Check key & internet"}"
                connectionResultView.setTextColor(Color.parseColor("#F87171"))
            }
        }
    }

    private fun updateMicRow() {
        if (hasMicPermission()) {
            micStatusBadge.text = "Allowed"
            micStatusBadge.setTextColor(Color.parseColor("#6EE7B7"))
            micActionBtn.text = "Ready"
            micActionBtn.background = roundedRect(Color.parseColor("#1E293B"), dp(10))
        } else {
            micStatusBadge.text = "Needed"
            micStatusBadge.setTextColor(Color.parseColor("#FCD34D"))
            micActionBtn.text = "Allow Mic"
            micActionBtn.background = roundedRect(Color.parseColor("#2563EB"), dp(10))
        }
    }

    private fun updateModePills(activeMode: ExecutionMode) {
        modeButtons.forEach { (mode, view) ->
            val selected = mode == activeMode
            view.setTextColor(if (selected) Color.WHITE else Color.parseColor("#94A3B8"))
            view.background = if (selected) {
                roundedRect(Color.parseColor("#1D4ED8"), dp(12), Color.parseColor("#60A5FA"), dp(1))
            } else {
                roundedRect(Color.parseColor("#0F172A"), dp(12), COLOR_CARD_BORDER, dp(1))
            }
        }
    }

    private fun updateModelChips(activeModelId: String) {
        modelChips.forEach { (id, view) ->
            val selected = id == activeModelId
            view.setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
            view.background = if (selected) {
                roundedRect(Color.parseColor("#1E3A8A"), dp(12), Color.parseColor("#38BDF8"), dp(1.5f))
            } else {
                roundedRect(Color.parseColor("#0F172A"), dp(12), COLOR_CARD_BORDER, dp(1))
            }
        }
        val spec = OpenCodeGoModels.catalog.firstOrNull { it.id == activeModelId }
        modelHintView.text = spec?.roleHint ?: "Vision & tool model"
    }

    private fun updateApiKeyStatus() {
        val store = configStore()
        when {
            store.hasUserApiKeyOverride -> {
                apiKeyStatusView.text = "Custom API key active ✓"
                apiKeyStatusView.setTextColor(Color.parseColor("#34D399"))
            }

            store.hasBundledApiKey -> {
                apiKeyStatusView.text = "Key loaded from local config ✓"
                apiKeyStatusView.setTextColor(Color.parseColor("#34D399"))
            }

            else -> {
                apiKeyStatusView.text = "No API key set — paste one below"
                apiKeyStatusView.setTextColor(Color.parseColor("#FBBF24"))
            }
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun makeCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRect(COLOR_CARD_BG, dp(18), COLOR_CARD_BORDER, dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(14)
            }
        }
        card.addView(
            TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 16.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setPadding(0, 0, 0, dp(12))
            },
        )
        return card
    }

    private fun makeChecklistRow(
        title: String,
        subtitle: String,
        actionText: String,
        onClick: () -> Unit,
    ): Triple<LinearLayout, TextView, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            },
        )
        val badge = TextView(this).apply {
            text = "OFF"
            textSize = 12f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        }
        titleRow.addView(badge)
        textCol.addView(titleRow)
        textCol.addView(
            TextView(this).apply {
                text = subtitle
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 13f
            },
        )

        val actionBtn = TextView(this).apply {
            text = actionText
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedRect(Color.parseColor("#2563EB"), dp(10))
            setOnClickListener { onClick() }
        }

        row.addView(textCol)
        row.addView(actionBtn)
        return Triple(row, badge, actionBtn)
    }

    private fun makeMetricTile(label: String, initialValue: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(Color.parseColor("#0F172A"), dp(12), COLOR_CARD_BORDER, dp(1))
        }
        box.addView(
            TextView(this).apply {
                text = label
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 12f
            },
        )
        val valueView = TextView(this).apply {
            text = initialValue
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, dp(3), 0, 0)
        }
        box.addView(valueView)
        return box to valueView
    }

    private fun makeButton(
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int? = null,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        textSize = 14f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = roundedRect(fillColor, dp(12), strokeColor, if (strokeColor != null) dp(1) else 0)
        setOnClickListener { onClick() }
    }

    private fun makeDivider(): View = View(this).apply {
        setBackgroundColor(COLOR_CARD_BORDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        }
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

    private fun formatNumber(value: Long): String =
        NumberFormat.getIntegerInstance(Locale.US).format(value)

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private data class Quad(val a: String, val b: String, val c: String, val d: String)

    companion object {
        @Volatile
        var isForeground: Boolean = false

        private val COLOR_BG = Color.parseColor("#0B101B")
        private val COLOR_CARD_BG = Color.parseColor("#141C2B")
        private val COLOR_CARD_BORDER = Color.parseColor("#24314A")
        private val COLOR_TEXT_MUTED = Color.parseColor("#94A3B8")
        private val COLOR_ACCENT_SKY = Color.parseColor("#38BDF8")
    }
}
