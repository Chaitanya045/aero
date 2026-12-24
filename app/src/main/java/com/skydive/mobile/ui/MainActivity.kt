package com.skydive.mobile.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.StepLogEntry
import com.skydive.mobile.core.model.SttBackend
import com.skydive.mobile.ui.components.AeroCard
import com.skydive.mobile.ui.components.AeroDeltaMark
import com.skydive.mobile.ui.components.AeroIcons
import com.skydive.mobile.ui.components.AeroNeoPopButton
import com.skydive.mobile.ui.components.AeroReactiveOrb
import com.skydive.mobile.ui.components.AeroSegmentedControl
import com.skydive.mobile.ui.components.AeroStatusPill
import com.skydive.mobile.ui.components.NeoPopVariant
import com.skydive.mobile.ui.components.stateAccentColor
import com.skydive.mobile.ui.theme.AeroColors
import com.skydive.mobile.ui.theme.AeroRadius
import com.skydive.mobile.ui.theme.AeroSpace
import com.skydive.mobile.ui.theme.AeroTheme
import com.skydive.mobile.ui.theme.AeroType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

private enum class CockpitTab {
    COCKPIT,
    ACTIVITY,
}

class MainActivity : AppCompatActivity() {

    private var host: MainAppHost? = null
    private lateinit var fallbackConfigStore: ConfigStore

    private val hasMicState = mutableStateOf(false)
    private val configRevisionState = mutableIntStateOf(0)

    private var lastBiometricPromptId: String? = null
    private var activeConfirmDialog: AlertDialog? = null
    private var pendingVoiceAfterMicGrant = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            host?.startScreenCapture(result.resultCode, data)
            toast("Screen vision active")
        } else {
            toast("Screen sharing cancelled")
        }
        host?.refreshSystemStatus()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicState.value = hasMicPermission()
        if (granted) {
            toast("Microphone ready")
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
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        host = skydiveHost()
        fallbackConfigStore = host?.configStore ?: ConfigStore(this)
        hasMicState.value = hasMicPermission()
        requestNotificationsIfNeeded()

        val fallbackSessionFlow = MutableStateFlow(
            SessionSnapshot(
                mode = configStore().executionMode,
                activeModelId = configStore().modelId,
                activeSttLabel = configStore().sttBackend.shortLabel,
            ),
        )
        val fallbackRmsFlow = MutableStateFlow(0f)

        setContent {
            AeroTheme {
                val activeHost = host
                val snapshot by (activeHost?.sessionFlow ?: fallbackSessionFlow)
                    .collectAsStateWithLifecycle()
                val micRms by (activeHost?.micRmsFlow ?: fallbackRmsFlow)
                    .collectAsStateWithLifecycle()
                val hasMic by hasMicState
                val configRev by configRevisionState

                // Trigger BiometricPrompt automatically when an irreversible action awaits confirmation.
                val confirmReq = (snapshot.state as? AgentState.AwaitingConfirm)?.request
                LaunchedEffect(confirmReq?.id) {
                    if (confirmReq != null) {
                        if (confirmReq.requiresBiometric && lastBiometricPromptId != confirmReq.id) {
                            lastBiometricPromptId = confirmReq.id
                            launchBiometricConfirmation(confirmReq)
                        }
                    } else {
                        lastBiometricPromptId = null
                        activeConfirmDialog?.dismiss()
                        activeConfirmDialog = null
                    }
                }

                AeroCockpitScreen(
                    snapshot = snapshot,
                    micRms = micRms,
                    hasMic = hasMic,
                    configRevision = configRev,
                    configStore = configStore(),
                    onSpeakToggle = { handleSpeakAction(snapshot.state) },
                    onStopOperator = { host?.hardStop("Stopped by user from app") },
                    onSubmitCommand = { cmd ->
                        val cleaned = cmd.trim()
                        if (cleaned.isEmpty()) {
                            toast("Type a request or tap Speak")
                        } else {
                            host?.submitCommand(cleaned)
                        }
                    },
                    onSelectMode = { mode ->
                        configStore().executionMode = mode
                        host?.setMode(mode)
                        configRevisionState.intValue += 1
                    },
                    onOpenAccessibility = { openAccessibilitySettings() },
                    onOpenAppInfo = { openAppInfoSettings() },
                    onToggleScreenCapture = {
                        if (snapshot.screenCaptureActive) {
                            host?.stopScreenCapture()
                            toast("Screen vision stopped")
                        } else {
                            launchScreenCapturePrompt()
                        }
                    },
                    onRequestMic = {
                        if (!hasMicPermission()) {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            toast("Microphone is already allowed")
                        }
                    },
                    onOpenTestLab = {
                        startActivity(Intent(this@MainActivity, FixtureActivity::class.java))
                    },
                    onRunDryRun = {
                        host?.runDryRunDemo() ?: toast("Runtime not attached yet")
                    },
                    onApproveConfirm = { req ->
                        if (req != null) {
                            launchBiometricConfirmation(req)
                        } else {
                            host?.approvePendingConfirm()
                        }
                    },
                    onCancelConfirm = { host?.cancelPendingConfirm() },
                    onSelectModel = { modelId ->
                        configStore().modelId = modelId
                        host?.setModel(modelId)
                        configRevisionState.intValue += 1
                    },
                    onSelectStt = { backend ->
                        configStore().sttBackend = backend
                        host?.setSttBackend(backend)
                        configRevisionState.intValue += 1
                    },
                    onSaveApiKey = { raw ->
                        val entered = raw.trim()
                        if (entered.isEmpty()) {
                            configStore().clearApiKeyOverride()
                            toast("Reverted to default local key")
                        } else {
                            configStore().apiKey = entered
                            toast("Custom API key saved")
                        }
                        configRevisionState.intValue += 1
                    },
                    onSaveGroqKey = { raw ->
                        configStore().groqApiKey = raw.trim()
                        toast(if (raw.isBlank()) "Groq key cleared" else "Groq key saved")
                        configRevisionState.intValue += 1
                    },
                    onTestConnection = {
                        val h = host
                        if (h == null) {
                            Result.failure(IllegalStateException("App runtime is still starting"))
                        } else {
                            h.testOpenCodeGoConnection()
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        hasMicState.value = hasMicPermission()
        configRevisionState.intValue += 1
        host?.refreshSystemStatus()
        host?.onMainActivityForegroundChanged()
    }

    override fun onPause() {
        isForeground = false
        host?.onMainActivityForegroundChanged()
        super.onPause()
    }

    override fun onDestroy() {
        activeConfirmDialog?.dismiss()
        activeConfirmDialog = null
        super.onDestroy()
    }

    private fun configStore(): ConfigStore = host?.configStore ?: fallbackConfigStore

    private fun handleSpeakAction(state: AgentState) {
        val isVoiceRecording = (state as? AgentState.Listening)?.isMicActive == true
        if (isVoiceRecording) {
            host?.stopVoiceListen()
            return
        }
        if (hasMicPermission()) {
            host?.startVoiceListen()
        } else {
            pendingVoiceAfterMicGrant = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            toast("Open Settings > Accessibility > AERO")
        }
    }

    private fun openAppInfoSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.onFailure {
            toast("Open App Info in Android Settings")
        }
    }

    private fun launchBiometricConfirmation(request: ConfirmRequest) {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val canAuth = BiometricManager.from(this).canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        @Volatile
        var isForeground: Boolean = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AeroCockpitScreen(
    snapshot: SessionSnapshot,
    micRms: Float,
    hasMic: Boolean,
    configRevision: Int,
    configStore: ConfigStore,
    onSpeakToggle: () -> Unit,
    onStopOperator: () -> Unit,
    onSubmitCommand: (String) -> Unit,
    onSelectMode: (ExecutionMode) -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onToggleScreenCapture: () -> Unit,
    onRequestMic: () -> Unit,
    onOpenTestLab: () -> Unit,
    onRunDryRun: () -> Unit,
    onApproveConfirm: (ConfirmRequest?) -> Unit,
    onCancelConfirm: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectStt: (SttBackend) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onSaveGroqKey: (String) -> Unit,
    onTestConnection: suspend () -> Result<Pair<String, Long>>,
) {
    var selectedTab by rememberSaveable { mutableStateOf(CockpitTab.COCKPIT) }
    var showEngineSheet by rememberSaveable { mutableStateOf(false) }

    val cloudConfig = remember(configRevision) { configStore.currentCloudConfig() }
    val needsAttention = !snapshot.accessibilityConnected || !cloudConfig.isConfigured

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AeroColors.BgCanvas),
    ) {
        // Sticky obsidian top bar with solid status-bar scrim so content never collides with clock.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(AeroColors.BgCanvas)
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(AeroSpace.CtaHeight)
                    .padding(horizontal = AeroSpace.Space16),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AeroDeltaMark(size = 24.dp)
                Spacer(Modifier.width(AeroSpace.Space8))
                Text(
                    text = "AERO",
                    style = AeroType.wordmark,
                )
                Spacer(Modifier.weight(1f))
                AeroStatusPill(snapshot = snapshot)
                Spacer(Modifier.width(AeroSpace.Space8))
                SettingsIconButton(
                    showAttentionDot = needsAttention,
                    onClick = { showEngineSheet = true },
                )
            }
            HorizontalDivider(thickness = 1.dp, color = AeroColors.BorderSubtle)
        }

        // Clean 2-tab shadcn switcher: Cockpit | Activity
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AeroSpace.Space16, vertical = AeroSpace.Space8),
        ) {
            AeroSegmentedControl(
                items = listOf(
                    CockpitTab.COCKPIT to "Cockpit",
                    CockpitTab.ACTIVITY to "Activity",
                ),
                selected = selectedTab,
                onSelect = { selectedTab = it },
                badgeFor = { tab ->
                    if (tab == CockpitTab.ACTIVITY && snapshot.steps.isNotEmpty()) {
                        snapshot.steps.size.toString()
                    } else {
                        null
                    }
                },
            )
        }

        // Tab content
        when (selectedTab) {
            CockpitTab.COCKPIT -> CockpitTabContent(
                snapshot = snapshot,
                micRms = micRms,
                hasMic = hasMic,
                onSpeakToggle = onSpeakToggle,
                onStopOperator = onStopOperator,
                onSubmitCommand = onSubmitCommand,
                onSelectMode = onSelectMode,
                onOpenAccessibility = onOpenAccessibility,
                onOpenAppInfo = onOpenAppInfo,
                onToggleScreenCapture = onToggleScreenCapture,
                onRequestMic = onRequestMic,
                onOpenTestLab = onOpenTestLab,
                onRunDryRun = onRunDryRun,
                onOpenEngineSheet = { showEngineSheet = true },
                onApproveConfirm = onApproveConfirm,
                onCancelConfirm = onCancelConfirm,
            )

            CockpitTab.ACTIVITY -> ActivityTabContent(
                steps = snapshot.steps,
                onGoToCockpit = { selectedTab = CockpitTab.COCKPIT },
            )
        }
    }

    if (showEngineSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showEngineSheet = false },
            sheetState = sheetState,
            containerColor = AeroColors.BgSurface1,
            contentColor = AeroColors.TextPrimary,
            shape = RoundedCornerShape(topStart = AeroRadius.RadiusXl, topEnd = AeroRadius.RadiusXl),
            dragHandle = {
                Box(
                    modifier = Modifier
                        .padding(vertical = 12.dp)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(AeroColors.BorderCrisp),
                )
            },
        ) {
            EngineSetupSheetContent(
                activeModelId = snapshot.activeModelId,
                configRevision = configRevision,
                configStore = configStore,
                onSelectModel = onSelectModel,
                onSelectStt = onSelectStt,
                onSaveApiKey = onSaveApiKey,
                onSaveGroqKey = onSaveGroqKey,
                onTestConnection = onTestConnection,
            )
        }
    }
}

@Composable
private fun SettingsIconButton(
    showAttentionDot: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(AeroRadius.RadiusMd)
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(shape)
            .background(AeroColors.BgSurface2)
            .border(BorderStroke(1.dp, AeroColors.BorderSubtle), shape)
            .semantics { contentDescription = "Engine & Setup" }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = AeroIcons.Tune,
            contentDescription = null,
            tint = AeroColors.TextPrimary,
            modifier = Modifier.size(18.dp),
        )
        if (showAttentionDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AeroColors.AccentConfirm),
            )
        }
    }
}

@Composable
private fun CockpitTabContent(
    snapshot: SessionSnapshot,
    micRms: Float,
    hasMic: Boolean,
    onSpeakToggle: () -> Unit,
    onStopOperator: () -> Unit,
    onSubmitCommand: (String) -> Unit,
    onSelectMode: (ExecutionMode) -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onToggleScreenCapture: () -> Unit,
    onRequestMic: () -> Unit,
    onOpenTestLab: () -> Unit,
    onRunDryRun: () -> Unit,
    onOpenEngineSheet: () -> Unit,
    onApproveConfirm: (ConfirmRequest?) -> Unit,
    onCancelConfirm: () -> Unit,
) {
    var commandText by rememberSaveable { mutableStateOf("") }
    var readinessExpanded by rememberSaveable { mutableStateOf(false) }
    var restrictedHelpExpanded by rememberSaveable { mutableStateOf(false) }

    val scrollState = rememberScrollState()
    val allArmed = snapshot.accessibilityConnected && snapshot.screenCaptureActive && hasMic

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = AeroSpace.Space16)
            .navigationBarsPadding()
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(AeroSpace.Space16),
    ) {
        Spacer(Modifier.height(0.dp))

        // 1. Conditional Inline Confirmation Card
        val confirmRequest = (snapshot.state as? AgentState.AwaitingConfirm)?.request
        if (confirmRequest != null) {
            InlineConfirmationCard(
                request = confirmRequest,
                onCancel = onCancelConfirm,
                onApprove = { onApproveConfirm(confirmRequest) },
            )
        }

        // 2. Hero Voice Stage
        HeroVoiceStageCard(
            snapshot = snapshot,
            micRms = micRms,
            commandText = commandText,
            onCommandChange = { commandText = it },
            onSpeakToggle = onSpeakToggle,
            onStopOperator = onStopOperator,
            onSubmit = {
                val cmd = commandText.trim()
                if (cmd.isNotEmpty()) {
                    onSubmitCommand(cmd)
                    commandText = ""
                } else {
                    onSubmitCommand("")
                }
            },
        )

        // 3. Execution Mode Segmented Control
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            AeroSegmentedControl(
                items = listOf(
                    ExecutionMode.ACT to "Act",
                    ExecutionMode.GUIDE to "Guide",
                    ExecutionMode.DRY_RUN to "Dry-Run",
                ),
                selected = snapshot.mode,
                onSelect = onSelectMode,
            )
            Text(
                text = when (snapshot.mode) {
                    ExecutionMode.ACT -> "Executes taps, typing, and multi-step workflows autonomously."
                    ExecutionMode.GUIDE -> "Highlights the target button on screen without tapping."
                    ExecutionMode.DRY_RUN -> "Previews planned actions with zero screen touches."
                },
                style = AeroType.caption,
                modifier = Modifier.padding(horizontal = AeroSpace.Space4),
            )
        }

        // 4. Smart Readiness Strip
        SmartReadinessStrip(
            allArmed = allArmed,
            expanded = !allArmed || readinessExpanded,
            restrictedHelpExpanded = restrictedHelpExpanded,
            accessibilityConnected = snapshot.accessibilityConnected,
            screenCaptureActive = snapshot.screenCaptureActive,
            hasMic = hasMic,
            onToggleExpanded = { readinessExpanded = !readinessExpanded },
            onToggleRestrictedHelp = { restrictedHelpExpanded = !restrictedHelpExpanded },
            onOpenAccessibility = onOpenAccessibility,
            onOpenAppInfo = onOpenAppInfo,
            onToggleScreenCapture = onToggleScreenCapture,
            onRequestMic = onRequestMic,
        )

        // 5. Compact 2-Column Metric & Engine Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
        ) {
            val metrics = snapshot.lastMetrics
            AeroCard(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(AeroSpace.Space16),
            ) {
                Text(text = "LAST LATENCY", style = AeroType.kicker)
                Spacer(Modifier.height(AeroSpace.Space8))
                Text(
                    text = if (metrics != null) "${formatInteger(metrics.totalMs)} ms" else "—",
                    style = AeroType.monoValue,
                    maxLines = 1,
                )
                Spacer(Modifier.height(AeroSpace.Space8))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                        .background(
                            if (metrics != null) AeroColors.AccentNeoLime.copy(alpha = 0.14f)
                            else AeroColors.BgSurface2,
                        )
                        .border(
                            width = 1.dp,
                            color = if (metrics != null) AeroColors.AccentNeoLime.copy(alpha = 0.4f)
                            else AeroColors.BorderSubtle,
                            shape = RoundedCornerShape(AeroRadius.RadiusSm),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = (metrics?.route ?: "STANDBY").uppercase(Locale.US),
                        style = AeroType.mono.copy(fontSize = 10.sp),
                        color = if (metrics != null) AeroColors.AccentNeoLime else AeroColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val modelSpec = OpenCodeGoModels.specFor(snapshot.activeModelId)
            AeroCard(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(AeroSpace.Space16),
                onClick = onOpenEngineSheet,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(text = "BRAIN & VOICE", style = AeroType.kicker)
                    Icon(
                        imageVector = AeroIcons.Tune,
                        contentDescription = null,
                        tint = AeroColors.TextMuted,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Spacer(Modifier.height(AeroSpace.Space8))
                Text(
                    text = modelSpec?.shortName ?: "DeepSeek Flash",
                    style = AeroType.sectionTitle.copy(fontSize = 15.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(AeroSpace.Space8))
                Text(
                    text = snapshot.activeSttLabel,
                    style = AeroType.caption,
                    color = AeroColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 6. Secondary Action Row: Test Lab + 1-Tap Dry-Run
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
        ) {
            AeroNeoPopButton(
                text = "TEST LAB",
                onClick = onOpenTestLab,
                variant = NeoPopVariant.OBSIDIAN,
                icon = AeroIcons.Science,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(1f),
                contentDescriptionText = "Open Test Lab",
            )
            AeroNeoPopButton(
                text = "1-TAP DRY-RUN",
                onClick = onRunDryRun,
                variant = NeoPopVariant.OBSIDIAN,
                icon = Icons.Rounded.PlayArrow,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(1f),
                contentDescriptionText = "Try 1-Tap Dry-Run Preview",
            )
        }

        Spacer(Modifier.height(AeroSpace.Space24))
    }
}

@Composable
private fun InlineConfirmationCard(
    request: ConfirmRequest,
    onCancel: () -> Unit,
    onApprove: () -> Unit,
) {
    AeroCard(
        backgroundColor = Color(0xFF1C1610),
        borderColor = AeroColors.AccentConfirm,
        contentPadding = PaddingValues(AeroSpace.Space16),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "ACTION CONFIRMATION",
                style = AeroType.kicker,
                color = AeroColors.AccentConfirm,
            )
            if (request.appLabel.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                        .background(AeroColors.BgSurface2)
                        .border(1.dp, AeroColors.BorderSubtle, RoundedCornerShape(AeroRadius.RadiusSm))
                        .padding(horizontal = AeroSpace.Space8, vertical = 2.dp),
                ) {
                    Text(
                        text = request.appLabel,
                        style = AeroType.mono.copy(fontSize = 10.sp),
                        color = AeroColors.TextPrimary,
                    )
                }
            }
        }

        Spacer(Modifier.height(AeroSpace.Space8))
        Text(
            text = request.summaryTitle,
            style = AeroType.sectionTitle,
            color = AeroColors.TextPrimary,
        )

        if (request.fields.isNotEmpty()) {
            Spacer(Modifier.height(AeroSpace.Space8))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AeroRadius.RadiusMd))
                    .background(AeroColors.BgInput)
                    .border(1.dp, AeroColors.BorderSubtle, RoundedCornerShape(AeroRadius.RadiusMd))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                request.fields.forEach { (key, value) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(text = key, style = AeroType.caption, color = AeroColors.TextSecondary)
                        Spacer(Modifier.width(AeroSpace.Space8))
                        Text(
                            text = value,
                            style = AeroType.bodyMedium,
                            color = AeroColors.TextPrimary,
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(AeroSpace.Space16))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
        ) {
            AeroNeoPopButton(
                text = "CANCEL",
                onClick = onCancel,
                variant = NeoPopVariant.OBSIDIAN,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(0.85f),
                contentDescriptionText = "Cancel",
            )
            AeroNeoPopButton(
                text = "VERIFY & APPROVE",
                onClick = onApprove,
                variant = NeoPopVariant.EMERALD,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(1.15f),
                contentDescriptionText = "Verify & Approve",
            )
        }
    }
}

@Composable
private fun HeroVoiceStageCard(
    snapshot: SessionSnapshot,
    micRms: Float,
    commandText: String,
    onCommandChange: (String) -> Unit,
    onSpeakToggle: () -> Unit,
    onStopOperator: () -> Unit,
    onSubmit: () -> Unit,
) {
    val state = snapshot.state
    val isVoiceRecording = (state as? AgentState.Listening)?.isMicActive == true
    val isRunning = state is AgentState.Thinking ||
        state is AgentState.Acting ||
        state is AgentState.Guiding

    val activeStep = when (state) {
        is AgentState.Thinking -> state.stepIndex to state.maxSteps
        is AgentState.Acting -> state.stepIndex to state.maxSteps
        else -> snapshot.currentStepIndex to snapshot.maxSteps
    }
    val showStepChip = (isRunning && activeStep.second > 0) ||
        (snapshot.maxSteps > 1 && snapshot.currentStepIndex > 0)

    val stageCaption = when (state) {
        is AgentState.Idle -> {
            if (snapshot.accessibilityConnected) {
                "Tap the orb or speak a single or multi-step request."
            } else {
                "Enable Assistant Control below to arm hands-free control."
            }
        }

        is AgentState.Listening -> state.caption.ifBlank {
            if (state.isMicActive) "Listening — tap again to send" else "Ready — tap Speak or type a command."
        }
        is AgentState.Thinking -> state.caption.ifBlank { "Planning next step..." }
        is AgentState.Acting -> state.caption.ifBlank { "Executing action on screen..." }
        is AgentState.Guiding -> state.caption.ifBlank { "Tap highlighted target: ${state.label}" }
        is AgentState.AwaitingConfirm -> state.request.summaryTitle
        is AgentState.SecurePaused -> state.reason
        is AgentState.UserOverride -> "Operator paused — ${state.reason}"
    }

    AeroCard(
        contentPadding = PaddingValues(horizontal = AeroSpace.Space16, vertical = AeroSpace.Space24),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showStepChip) {
                val accent = stateAccentColor(state)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(AeroColors.BgSurface2)
                        .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                ) {
                    Text(
                        text = "STEP ${activeStep.first.coerceAtLeast(1)} OF ${activeStep.second.coerceAtLeast(1)}",
                        style = AeroType.mono,
                        color = accent,
                    )
                    val goal = snapshot.activeGoal
                    if (!goal.isNullOrBlank()) {
                        Text(
                            text = goal,
                            style = AeroType.caption,
                            color = AeroColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(AeroSpace.Space16))
            }

            // Centered 80dp Voice Orb + 12-bar reactive waveform
            AeroReactiveOrb(
                state = state,
                micRms = if (isVoiceRecording) micRms else 0f,
                onClick = {
                    if (isRunning) {
                        onStopOperator()
                    } else {
                        onSpeakToggle()
                    }
                },
            )

            Spacer(Modifier.height(AeroSpace.Space16))

            Text(
                text = stageCaption,
                style = AeroType.body,
                color = if (state is AgentState.Idle) AeroColors.TextSecondary else AeroColors.TextPrimary,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AeroSpace.Space8),
            )

            Spacer(Modifier.height(AeroSpace.Space24))

            // Primary tactile NeoPOP CTA
            when {
                isVoiceRecording -> AeroNeoPopButton(
                    text = "SEND VOICE",
                    onClick = onSpeakToggle,
                    variant = NeoPopVariant.PRIMARY,
                    icon = Icons.AutoMirrored.Rounded.Send,
                    height = 52.dp,
                    modifier = Modifier.fillMaxWidth(),
                    contentDescriptionText = "Send Voice",
                )

                isRunning -> AeroNeoPopButton(
                    text = "STOP OPERATOR",
                    onClick = onStopOperator,
                    variant = NeoPopVariant.DANGER,
                    icon = AeroIcons.Stop,
                    height = 52.dp,
                    modifier = Modifier.fillMaxWidth(),
                    contentDescriptionText = "Stop Operator",
                )

                else -> AeroNeoPopButton(
                    text = "SPEAK",
                    onClick = onSpeakToggle,
                    variant = NeoPopVariant.PRIMARY,
                    icon = AeroIcons.Mic,
                    height = 52.dp,
                    modifier = Modifier.fillMaxWidth(),
                    contentDescriptionText = "Speak",
                )
            }

            Spacer(Modifier.height(AeroSpace.Space16))

            // Recessed #0A0A0C command input well with inline Send icon button
            var inputFocused by remember { mutableStateOf(false) }
            val inputShape = RoundedCornerShape(AeroRadius.RadiusMd)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(AeroSpace.TouchTarget)
                    .clip(inputShape)
                    .background(AeroColors.BgInput)
                    .border(
                        width = 1.dp,
                        color = if (inputFocused) AeroColors.BorderCrisp else AeroColors.BorderSubtle,
                        shape = inputShape,
                    )
                    .padding(start = 12.dp, end = AeroSpace.Space4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (commandText.isEmpty()) {
                        Text(
                            text = "Ask AERO anything — even multi-step...",
                            style = AeroType.body,
                            color = AeroColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = commandText,
                        onValueChange = onCommandChange,
                        singleLine = true,
                        textStyle = AeroType.body.copy(color = AeroColors.TextPrimary),
                        cursorBrush = SolidColor(AeroColors.AccentListening),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { inputFocused = it.isFocused },
                    )
                }

                Spacer(Modifier.width(AeroSpace.Space4))

                val sendActive = commandText.isNotBlank()
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                        .background(if (sendActive) AeroColors.PrimaryFill else AeroColors.BgSurface2)
                        .semantics { contentDescription = "Run" }
                        .clickable(role = Role.Button, onClick = onSubmit),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        tint = if (sendActive) AeroColors.PrimaryOnFill else AeroColors.TextMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Spacer(Modifier.height(AeroSpace.Space8))

            // Horizontal scrollable multi-step suggestion chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
            ) {
                SUGGESTION_CHIPS.forEach { sample ->
                    val chipShape = RoundedCornerShape(999.dp)
                    Box(
                        modifier = Modifier
                            .clip(chipShape)
                            .background(AeroColors.BgSurface2)
                            .border(1.dp, AeroColors.BorderSubtle, chipShape)
                            .clickable { onCommandChange(sample) }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = sample,
                            style = AeroType.caption,
                            color = AeroColors.TextSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartReadinessStrip(
    allArmed: Boolean,
    expanded: Boolean,
    restrictedHelpExpanded: Boolean,
    accessibilityConnected: Boolean,
    screenCaptureActive: Boolean,
    hasMic: Boolean,
    onToggleExpanded: () -> Unit,
    onToggleRestrictedHelp: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onToggleScreenCapture: () -> Unit,
    onRequestMic: () -> Unit,
) {
    if (allArmed && !expanded) {
        val barShape = RoundedCornerShape(AeroRadius.RadiusLg)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(AeroSpace.TouchTarget)
                .clip(barShape)
                .background(AeroColors.BgSurface1)
                .border(
                    width = 1.dp,
                    color = AeroColors.AccentActing.copy(alpha = 0.45f),
                    shape = barShape,
                )
                .clickable(onClick = onToggleExpanded)
                .padding(horizontal = AeroSpace.Space16),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(AeroColors.AccentActing),
            )
            Spacer(Modifier.width(AeroSpace.Space8))
            Text(
                text = "ALL SYSTEMS ARMED · A11Y · VISION · MIC",
                style = AeroType.mono,
                color = AeroColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = "Expand system readiness",
                tint = AeroColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        return
    }

    AeroCard(
        borderColor = if (allArmed) AeroColors.AccentActing.copy(alpha = 0.4f) else AeroColors.BorderSubtle,
        contentPadding = PaddingValues(AeroSpace.Space16),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (allArmed) "ALL SYSTEMS ARMED" else "SYSTEM READINESS",
                style = AeroType.kicker,
                color = if (allArmed) AeroColors.AccentActing else AeroColors.TextMuted,
            )
            if (allArmed) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Collapse system readiness",
                    tint = AeroColors.TextSecondary,
                    modifier = Modifier
                        .size(20.dp)
                        .clickable(onClick = onToggleExpanded),
                )
            }
        }

        Spacer(Modifier.height(AeroSpace.Space16))

        // Row 1: Assistant Control (Accessibility)
        ReadinessChecklistRow(
            title = "Assistant Control",
            subtitle = "Reads buttons & renders floating overlay",
            statusLabel = if (accessibilityConnected) "ON" else "OFF",
            isReady = accessibilityConnected,
            actionText = if (accessibilityConnected) "Manage" else "Enable",
            onAction = onOpenAccessibility,
        )

        Spacer(Modifier.height(AeroSpace.Space8))

        // Collapsible Restricted Settings Help Accordion
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                .clickable(onClick = onToggleRestrictedHelp)
                .padding(vertical = AeroSpace.Space4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Restricted Settings Help",
                style = AeroType.caption.copy(fontWeight = FontWeight.SemiBold),
                color = AeroColors.AccentListening,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (restrictedHelpExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = AeroColors.AccentListening,
                modifier = Modifier.size(16.dp),
            )
        }

        AnimatedVisibility(visible = restrictedHelpExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = AeroSpace.Space8)
                    .clip(RoundedCornerShape(AeroRadius.RadiusMd))
                    .background(AeroColors.BgInput)
                    .border(1.dp, AeroColors.BorderSubtle, RoundedCornerShape(AeroRadius.RadiusMd))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
            ) {
                Text(
                    text = "If Android grays out AERO in Accessibility:\n" +
                        "1. Tap Open App Info below.\n" +
                        "2. Tap the 3-dot menu (⋮) in the top-right corner.\n" +
                        "3. Tap Allow restricted settings, then enable AERO.",
                    style = AeroType.caption,
                    color = AeroColors.TextSecondary,
                )
                CompactActionButton(
                    label = "Open App Info",
                    emphasized = false,
                    onClick = onOpenAppInfo,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            thickness = 1.dp,
            color = AeroColors.BorderSubtle,
        )

        // Row 2: Screen Vision (MediaProjection)
        ReadinessChecklistRow(
            title = "Screen Vision",
            subtitle = "Lets Cloud AI inspect icons & visual layouts",
            statusLabel = if (screenCaptureActive) "ACTIVE" else "OFF",
            isReady = screenCaptureActive,
            actionText = if (screenCaptureActive) "Stop" else "Start",
            onAction = onToggleScreenCapture,
        )

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            thickness = 1.dp,
            color = AeroColors.BorderSubtle,
        )

        // Row 3: Microphone
        ReadinessChecklistRow(
            title = "Microphone",
            subtitle = "Hands-free voice commands & cloud STT",
            statusLabel = if (hasMic) "READY" else "NEEDED",
            isReady = hasMic,
            actionText = if (hasMic) "Ready" else "Allow",
            onAction = onRequestMic,
        )
    }
}

@Composable
private fun ReadinessChecklistRow(
    title: String,
    subtitle: String,
    statusLabel: String,
    isReady: Boolean,
    actionText: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
            ) {
                Text(
                    text = title,
                    style = AeroType.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AeroColors.TextPrimary,
                )
                Text(
                    text = statusLabel,
                    style = AeroType.mono.copy(fontSize = 10.sp),
                    color = if (isReady) AeroColors.AccentActing else AeroColors.AccentConfirm,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = AeroType.caption,
                color = AeroColors.TextSecondary,
            )
        }
        Spacer(Modifier.width(AeroSpace.Space8))
        CompactActionButton(
            label = actionText,
            emphasized = !isReady,
            onClick = onAction,
        )
    }
}

@Composable
private fun CompactActionButton(
    label: String,
    emphasized: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(AeroRadius.RadiusSm)
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .background(if (emphasized) AeroColors.PrimaryFill else AeroColors.BgSurface2)
            .border(
                width = 1.dp,
                color = if (emphasized) AeroColors.PrimaryFill else AeroColors.BorderSubtle,
                shape = shape,
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = AeroType.caption.copy(fontWeight = FontWeight.Bold),
            color = if (emphasized) AeroColors.PrimaryOnFill else AeroColors.TextPrimary,
            maxLines = 1,
        )
    }
}

@Composable
private fun ActivityTabContent(
    steps: List<StepLogEntry>,
    onGoToCockpit: () -> Unit,
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = AeroSpace.Space16)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
    ) {
        Spacer(Modifier.height(AeroSpace.Space8))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "EXECUTION TIMELINE", style = AeroType.kicker)
            Text(
                text = "${steps.size} STEPS",
                style = AeroType.mono,
                color = AeroColors.TextSecondary,
            )
        }

        Spacer(Modifier.height(AeroSpace.Space4))

        if (steps.isEmpty()) {
            AeroCard(
                contentPadding = PaddingValues(AeroSpace.Space24),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(AeroColors.BgSurface2)
                            .border(1.dp, AeroColors.BorderSubtle, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = AeroIcons.History,
                            contentDescription = null,
                            tint = AeroColors.TextMuted,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.height(AeroSpace.Space16))
                    Text(
                        text = "No operator activity yet",
                        style = AeroType.sectionTitle,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(AeroSpace.Space8))
                    Text(
                        text = "Speak a request, submit a multi-step command, or run 1-Tap Dry-Run from the Cockpit.",
                        style = AeroType.caption,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(AeroSpace.Space16))
                    AeroNeoPopButton(
                        text = "RETURN TO COCKPIT",
                        onClick = onGoToCockpit,
                        variant = NeoPopVariant.OBSIDIAN,
                        height = AeroSpace.TouchTarget,
                    )
                }
            }
        } else {
            steps.reversed().forEach { step ->
                AeroCard(
                    contentPadding = PaddingValues(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (step.succeeded) AeroColors.AccentActing else AeroColors.AccentDanger,
                                ),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = step.summary,
                                style = AeroType.body,
                                color = if (step.succeeded) AeroColors.TextPrimary else Color(0xFFFCA5A5),
                            )
                            Spacer(Modifier.height(AeroSpace.Space8))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                                            .background(AeroColors.BgSurface2)
                                            .border(
                                                1.dp,
                                                AeroColors.BorderSubtle,
                                                RoundedCornerShape(AeroRadius.RadiusSm),
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = step.routeBadge.uppercase(Locale.US),
                                            style = AeroType.mono.copy(fontSize = 10.sp),
                                            color = AeroColors.TextSecondary,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                                            .background(
                                                if (step.succeeded) AeroColors.AccentActing.copy(alpha = 0.14f)
                                                else AeroColors.AccentDanger.copy(alpha = 0.16f),
                                            )
                                            .border(
                                                1.dp,
                                                if (step.succeeded) AeroColors.AccentActing.copy(alpha = 0.45f)
                                                else AeroColors.AccentDanger.copy(alpha = 0.45f),
                                                RoundedCornerShape(AeroRadius.RadiusSm),
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = if (step.succeeded) "OK" else "FAILED",
                                            style = AeroType.mono.copy(fontSize = 10.sp),
                                            color = if (step.succeeded) AeroColors.AccentActing else AeroColors.AccentDanger,
                                        )
                                    }
                                }
                                Text(
                                    text = "${formatInteger(step.latencyMs)} ms",
                                    style = AeroType.mono,
                                    color = AeroColors.TextMuted,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(AeroSpace.Space24))
    }
}

@Composable
private fun EngineSetupSheetContent(
    activeModelId: String,
    configRevision: Int,
    configStore: ConfigStore,
    onSelectModel: (String) -> Unit,
    onSelectStt: (SttBackend) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onSaveGroqKey: (String) -> Unit,
    onTestConnection: suspend () -> Result<Pair<String, Long>>,
) {
    val scope = rememberCoroutineScope()
    val currentStt = remember(configRevision) { configStore.sttBackend }
    val hasOverride = remember(configRevision) { configStore.hasUserApiKeyOverride }
    val hasBundled = remember(configRevision) { configStore.hasBundledApiKey }
    val hasGroqKey = remember(configRevision) { configStore.groqApiKey.isNotBlank() }

    var apiKeyDraft by remember { mutableStateOf("") }
    var groqKeyDraft by remember { mutableStateOf("") }
    var showGroqOverride by remember { mutableStateOf(false) }
    var testingConnection by remember { mutableStateOf(false) }
    var connectionResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AeroSpace.Space16)
            .navigationBarsPadding()
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(AeroSpace.Space16),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space4)) {
            Text(text = "ENGINE & SETUP", style = AeroType.kicker)
            Text(text = "Brain, Voice & Cloud Keys", style = AeroType.sectionTitle.copy(fontSize = 18.sp))
        }

        // 1. Brain Model 2x2 Grid
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Text(text = "CLOUD VISION BRAIN", style = AeroType.kicker)
            OpenCodeGoModels.catalog.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                ) {
                    pair.forEach { spec ->
                        val selected = spec.id == activeModelId
                        val tileShape = RoundedCornerShape(AeroRadius.RadiusMd)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(tileShape)
                                .background(if (selected) AeroColors.PrimaryFill else AeroColors.BgSurface2)
                                .border(
                                    width = 1.dp,
                                    color = if (selected) AeroColors.PrimaryFill else AeroColors.BorderSubtle,
                                    shape = tileShape,
                                )
                                .clickable { onSelectModel(spec.id) }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = spec.shortName,
                                    style = AeroType.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (selected) AeroColors.PrimaryOnFill else AeroColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = AeroColors.PrimaryOnFill,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = spec.displayName,
                                style = AeroType.caption.copy(fontSize = 11.sp),
                                color = if (selected) AeroColors.PrimaryOnFill.copy(alpha = 0.72f) else AeroColors.TextMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            val selectedSpec = OpenCodeGoModels.specFor(activeModelId)
            Text(
                text = selectedSpec?.roleHint ?: "Vision & tool model",
                style = AeroType.caption,
                color = AeroColors.TextSecondary,
            )
        }

        HorizontalDivider(thickness = 1.dp, color = AeroColors.BorderSubtle)

        // 2. Voice STT Selector
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Text(text = "VOICE SPEECH-TO-TEXT", style = AeroType.kicker)
            AeroSegmentedControl(
                items = SttBackend.entries.map { it to it.shortLabel },
                selected = currentStt,
                onSelect = onSelectStt,
            )
            Text(
                text = when (currentStt) {
                    SttBackend.AUTO_CLOUD_AUDIO -> "Cloud audio transcription powered by your OpenCode Go key."
                    SttBackend.GROQ_WHISPER -> "Whisper Large v3 Turbo via Groq API (optional key below)."
                    SttBackend.DEVICE_OFFLINE -> "On-device Android speech recognizer with zero cloud upload."
                },
                style = AeroType.caption,
                color = AeroColors.TextSecondary,
            )
        }

        HorizontalDivider(thickness = 1.dp, color = AeroColors.BorderSubtle)

        // 3. OpenCode Go API Key + Test Connection
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "OPENCODE GO API KEY", style = AeroType.kicker)
                val (statusText, statusColor) = when {
                    hasOverride -> "Custom API key active ✓" to AeroColors.AccentActing
                    hasBundled -> "Key loaded from local config ✓" to AeroColors.AccentActing
                    else -> "API key needed" to AeroColors.AccentConfirm
                }
                Text(
                    text = statusText,
                    style = AeroType.caption.copy(fontWeight = FontWeight.SemiBold),
                    color = statusColor,
                )
            }

            MaskedKeyInputRow(
                value = apiKeyDraft,
                onValueChange = { apiKeyDraft = it },
                placeholder = "Paste custom key (leave blank for local)",
                onSave = {
                    onSaveApiKey(apiKeyDraft)
                    apiKeyDraft = ""
                },
            )

            AeroNeoPopButton(
                text = if (testingConnection) "TESTING CONNECTION..." else "TEST CONNECTION",
                onClick = {
                    if (!testingConnection) {
                        testingConnection = true
                        connectionResult = null
                        scope.launch {
                            val res = onTestConnection()
                            testingConnection = false
                            connectionResult = res.fold(
                                onSuccess = { (label, ms) ->
                                    true to "Connected in ${formatInteger(ms)} ms ✓ ($label)"
                                },
                                onFailure = { err ->
                                    false to "Failed: ${err.message ?: "Check key & internet"}"
                                },
                            )
                        }
                    }
                },
                variant = NeoPopVariant.PRIMARY,
                height = AeroSpace.TouchTarget,
                enabled = !testingConnection,
                modifier = Modifier.fillMaxWidth(),
                contentDescriptionText = "Test Connection",
            )

            connectionResult?.let { (ok, message) ->
                Text(
                    text = message,
                    style = AeroType.mono.copy(fontSize = 12.sp),
                    color = if (ok) AeroColors.AccentActing else AeroColors.AccentDanger,
                )
            }
        }

        // 4. Optional Groq Whisper Key
        val groqVisible = currentStt == SttBackend.GROQ_WHISPER || showGroqOverride
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showGroqOverride = !showGroqOverride },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "GROQ WHISPER KEY (OPTIONAL)", style = AeroType.kicker)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (hasGroqKey) "Saved ✓" else "Optional",
                        style = AeroType.caption,
                        color = if (hasGroqKey) AeroColors.AccentActing else AeroColors.TextMuted,
                    )
                    if (currentStt != SttBackend.GROQ_WHISPER) {
                        Icon(
                            imageVector = if (groqVisible) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            tint = AeroColors.TextMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = groqVisible) {
                MaskedKeyInputRow(
                    value = groqKeyDraft,
                    onValueChange = { groqKeyDraft = it },
                    placeholder = "gsk_... (leave blank to clear)",
                    onSave = {
                        onSaveGroqKey(groqKeyDraft)
                        groqKeyDraft = ""
                    },
                )
            }
        }

        Spacer(Modifier.height(AeroSpace.Space24))
    }
}

@Composable
private fun MaskedKeyInputRow(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    onSave: () -> Unit,
) {
    val inputShape = RoundedCornerShape(AeroRadius.RadiusMd)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(AeroSpace.TouchTarget)
                .clip(inputShape)
                .background(AeroColors.BgInput)
                .border(1.dp, AeroColors.BorderSubtle, inputShape)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = AeroType.caption,
                    color = AeroColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = AeroType.body.copy(color = AeroColors.TextPrimary),
                cursorBrush = SolidColor(AeroColors.AccentListening),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSave() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Surface(
            modifier = Modifier
                .height(AeroSpace.TouchTarget)
                .clip(inputShape)
                .clickable(role = Role.Button, onClick = onSave),
            shape = inputShape,
            color = AeroColors.BgSurface2,
            border = BorderStroke(1.dp, AeroColors.BorderCrisp),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = AeroSpace.Space16),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Save",
                    style = AeroType.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = AeroColors.TextPrimary,
                )
            }
        }
    }
}

private fun formatInteger(value: Long): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

private val SUGGESTION_CHIPS = listOf(
    "Open Test Lab & Dark Theme off",
    "Open Settings & Display",
    "Open Maps coffee",
    "Scroll down",
)
