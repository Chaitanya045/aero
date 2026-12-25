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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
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
import com.skydive.mobile.ui.components.AeroEaseOut
import com.skydive.mobile.ui.components.AeroHaptics
import com.skydive.mobile.ui.components.AeroHeroOrb
import com.skydive.mobile.ui.components.AeroIcons
import com.skydive.mobile.ui.components.AeroMetallicDivider
import com.skydive.mobile.ui.components.AeroNeoPopButton
import com.skydive.mobile.ui.components.AeroNeoPopCommandBar
import com.skydive.mobile.ui.components.AeroSegmentedControl
import com.skydive.mobile.ui.components.AeroSheetTopChrome
import com.skydive.mobile.ui.components.AeroStaggeredEntrance
import com.skydive.mobile.ui.components.AeroToggle
import com.skydive.mobile.ui.components.AeroViewfinderBackdrop
import com.skydive.mobile.ui.components.NeoPopVariant
import com.skydive.mobile.ui.components.stateAccentColor
import com.skydive.mobile.ui.theme.AeroColors
import com.skydive.mobile.ui.theme.AeroSpace
import com.skydive.mobile.ui.theme.AeroTheme
import com.skydive.mobile.ui.theme.AeroType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var host: MainAppHost? = null
    private lateinit var fallbackConfigStore: ConfigStore

    private val hasMicState = mutableStateOf(false)
    private val configRevisionState = mutableIntStateOf(0)

    private var lastBiometricPromptId: String? = null
    private var activeConfirmDialog: AlertDialog? = null
    private var pendingVoiceAfterMicGrant = false
    private var pendingWakeWordAfterMicGrant = false
    private var pendingWakeWordName = ConfigStore.DEFAULT_WAKE_WORD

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
            if (pendingWakeWordAfterMicGrant) {
                pendingWakeWordAfterMicGrant = false
                applyWakeWordConfig(enabled = true, rawName = pendingWakeWordName)
            } else if (pendingVoiceAfterMicGrant) {
                pendingVoiceAfterMicGrant = false
                toast("Microphone ready")
                host?.startVoiceListen()
            } else {
                toast("Microphone ready")
            }
        } else {
            pendingVoiceAfterMicGrant = false
            pendingWakeWordAfterMicGrant = false
            toast("Microphone permission is needed for voice & wake word")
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
                wakeWordEnabled = configStore().wakeWordEnabled,
                wakeWordName = configStore().wakeWordName,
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

                AeroAmbientHomeScreen(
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
                            toast("Type a command or tap the orb")
                        } else {
                            host?.submitCommand(cleaned)
                        }
                    },
                    onUpdateWakeWord = { enabled, rawName ->
                        val cleaned = rawName.trim().take(24).ifEmpty { ConfigStore.DEFAULT_WAKE_WORD }
                        if (enabled && !hasMicPermission()) {
                            pendingWakeWordName = cleaned
                            pendingWakeWordAfterMicGrant = true
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            applyWakeWordConfig(enabled = enabled, rawName = cleaned)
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
                            toast("Microphone is ready")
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

    private fun applyWakeWordConfig(enabled: Boolean, rawName: String) {
        val cleaned = rawName.trim().take(24).ifEmpty { ConfigStore.DEFAULT_WAKE_WORD }
        configStore().wakeWordEnabled = enabled
        configStore().wakeWordName = cleaned
        host?.setWakeWordConfig(enabled, cleaned)
        configRevisionState.intValue += 1
        toast(
            if (enabled) "Listening for \"Hey $cleaned\""
            else "Wake word saved (\"Hey $cleaned\" off)",
        )
    }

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
private fun AeroAmbientHomeScreen(
    snapshot: SessionSnapshot,
    micRms: Float,
    hasMic: Boolean,
    configRevision: Int,
    configStore: ConfigStore,
    onSpeakToggle: () -> Unit,
    onStopOperator: () -> Unit,
    onSubmitCommand: (String) -> Unit,
    onUpdateWakeWord: (Boolean, String) -> Unit,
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
    val view = LocalView.current
    var commandText by rememberSaveable { mutableStateOf("") }
    var showActivitySheet by rememberSaveable { mutableStateOf(false) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }

    val state = snapshot.state
    val isVoiceRecording = (state as? AgentState.Listening)?.isMicActive == true
    val isRunning = state is AgentState.Thinking ||
        state is AgentState.Acting ||
        state is AgentState.Guiding
    val needsSetup = !snapshot.accessibilityConnected || !hasMic

    val targetGlowColor = when (state) {
        is AgentState.Listening -> if (state.isMicActive) AeroColors.AccentListening else AeroColors.AccentActing
        is AgentState.Thinking -> AeroColors.AccentThinking
        is AgentState.Acting -> AeroColors.AccentActing
        is AgentState.Guiding -> AeroColors.AccentListening
        is AgentState.AwaitingConfirm -> AeroColors.AccentConfirm
        is AgentState.SecurePaused, is AgentState.UserOverride -> AeroColors.AccentDanger
        is AgentState.Idle -> AeroColors.AccentListening
    }
    val glowColor by animateColorAsState(
        targetValue = targetGlowColor,
        animationSpec = tween(420, easing = AeroEaseOut),
        label = "ambient_glow_color",
    )
    val glowIntensity by animateFloatAsState(
        targetValue = when {
            isVoiceRecording -> (0.16f + micRms.coerceIn(0f, 1f) * 0.10f)
            isRunning || state is AgentState.AwaitingConfirm -> 0.15f
            state is AgentState.SecurePaused || state is AgentState.UserOverride -> 0.13f
            else -> 0.055f
        },
        animationSpec = tween(320, easing = AeroEaseOut),
        label = "ambient_glow_intensity",
    )

    val topDotColor = when {
        isVoiceRecording -> AeroColors.AccentListening
        state is AgentState.Thinking -> AeroColors.AccentThinking
        state is AgentState.Acting -> AeroColors.AccentActing
        state is AgentState.SecurePaused || state is AgentState.UserOverride -> AeroColors.AccentDanger
        needsSetup -> AeroColors.AccentConfirm
        else -> AeroColors.AccentActing
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AeroColors.BgCanvas),
    ) {
        // Original AERO breathing horizon bloom + subtle optical viewfinder frame
        AeroViewfinderBackdrop(
            accentColor = glowColor,
            intensity = glowIntensity,
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // Minimal Architectural Top Bar
            AeroStaggeredEntrance(index = 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(AeroSpace.CtaHeight)
                        .padding(horizontal = AeroSpace.Space16),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AeroDeltaMark(
                        size = 20.dp,
                        strokeColor = AeroColors.TextPure,
                        coreColor = topDotColor,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "AERO",
                        style = AeroType.brandTrack,
                    )

                    Spacer(Modifier.weight(1f))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                    ) {
                        if (needsSetup) {
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .background(AeroColors.AccentConfirm.copy(alpha = 0.14f), RectangleShape)
                                    .border(1.dp, AeroColors.AccentConfirm.copy(alpha = 0.60f), RectangleShape)
                                    .clickable(role = Role.Button) {
                                        AeroHaptics.tick(view)
                                        showSettingsSheet = true
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "SETUP",
                                    style = AeroType.mono.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                    color = AeroColors.AccentConfirm,
                                    maxLines = 1,
                                )
                            }
                        }

                        TopBarIconButton(
                            icon = AeroIcons.History,
                            description = "Activity",
                            showDot = snapshot.steps.isNotEmpty(),
                            dotColor = AeroColors.AccentActing,
                            onClick = { showActivitySheet = true },
                        )

                        TopBarIconButton(
                            icon = AeroIcons.Tune,
                            description = "Engine & Setup",
                            showDot = false,
                            dotColor = AeroColors.AccentConfirm,
                            onClick = { showSettingsSheet = true },
                        )
                    }
                }
            }

            // CENTER HERO STAGE (one living optical centerpiece, generous negative space)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AeroSpace.Space24),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                // Clickable Architectural Wake-Word Beacon Tag
                AeroStaggeredEntrance(index = 1) {
                    WakeWordBeaconTag(
                        enabled = snapshot.wakeWordEnabled,
                        wakeWordName = snapshot.wakeWordName,
                        onClick = {
                            AeroHaptics.tick(view)
                            showSettingsSheet = true
                        },
                    )
                }

                Spacer(Modifier.height(AeroSpace.Space24))

                // Smoothly Cross-Morphing Editorial Headline / Live Caption
                AeroStaggeredEntrance(index = 2) {
                    AnimatedContent(
                        targetState = state is AgentState.Idle,
                        transitionSpec = {
                            (fadeIn(tween(280, easing = AeroEaseOut)) +
                                slideInVertically(tween(280, easing = AeroEaseOut)) { it / 6 })
                                .togetherWith(
                                    fadeOut(tween(180)) +
                                        slideOutVertically(tween(180)) { -it / 8 },
                                )
                        },
                        label = "hero_stage_copy",
                    ) { isIdle ->
                        if (isIdle) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "say it once.",
                                    style = AeroType.heroDisplay,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = "done end to end.",
                                    style = AeroType.heroSub,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val stepChipText = buildStepChipLabel(snapshot)
                                if (stepChipText != null) {
                                    val chipAccent = stateAccentColor(state)
                                    Box(
                                        modifier = Modifier
                                            .background(AeroColors.BgSurface1, RectangleShape)
                                            .border(1.dp, chipAccent.copy(alpha = 0.55f), RectangleShape)
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            text = stepChipText,
                                            style = AeroType.mono.copy(fontSize = 10.sp),
                                            color = chipAccent,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.height(12.dp))
                                }

                                Text(
                                    text = liveStageCaption(state),
                                    style = AeroType.heroCaption,
                                    textAlign = TextAlign.Center,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(AeroSpace.Space24))

                // ONE Single Centered Living Kinetic Acoustic Radar Core
                AeroStaggeredEntrance(index = 3) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        AeroHeroOrb(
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

                        val orbMicroHint = when {
                            isVoiceRecording -> "TAP TO SEND"
                            isRunning -> "TAP TO STOP"
                            else -> "TAP TO SPEAK"
                        }
                        Spacer(Modifier.height(AeroSpace.Space8))
                        Text(
                            text = orbMicroHint,
                            style = AeroType.kicker.copy(fontSize = 9.5.sp),
                            color = AeroColors.TextSubtle,
                        )
                    }
                }

                // Conditional Inline Confirmation Card ONLY when AwaitingConfirm
                val confirmRequest = (state as? AgentState.AwaitingConfirm)?.request
                if (confirmRequest != null) {
                    Spacer(Modifier.height(AeroSpace.Space24))
                    InlineConfirmationCard(
                        request = confirmRequest,
                        onCancel = onCancelConfirm,
                        onApprove = { onApproveConfirm(confirmRequest) },
                    )
                }
            }

            // SLEEK BOTTOM COMMAND BAY (Sharp 0dp Quick Prompts + 45-Degree Beveled Command Plinth)
            AeroStaggeredEntrance(index = 4) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AeroSpace.Space16)
                        .padding(top = AeroSpace.Space8, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                    ) {
                        CONSUMER_QUICK_CHIPS.forEach { sample ->
                            Box(
                                modifier = Modifier
                                    .background(AeroColors.BgSurface1, RectangleShape)
                                    .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                                    .clickable {
                                        AeroHaptics.tick(view)
                                        commandText = sample
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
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

                    AeroNeoPopCommandBar(
                        value = commandText,
                        onValueChange = { commandText = it },
                        onSubmit = {
                            val trimmed = commandText.trim()
                            if (trimmed.isNotEmpty()) {
                                onSubmitCommand(trimmed)
                                commandText = ""
                            } else {
                                onSubmitCommand("")
                            }
                        },
                    )
                }
            }
        }
    }

    // MODAL SHEET 1: Activity Timeline (Sharp 0dp + 45-degree Chamfered Top Rim)
    if (showActivitySheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showActivitySheet = false },
            sheetState = sheetState,
            modifier = Modifier.statusBarsPadding(),
            containerColor = AeroColors.BgSurface1,
            contentColor = AeroColors.TextPrimary,
            scrimColor = AeroColors.SheetScrim,
            shape = RectangleShape,
            dragHandle = { AeroSheetTopChrome() },
        ) {
            ActivitySheetContent(steps = snapshot.steps)
        }
    }

    // MODAL SHEET 2: Control Center (Wake Word, Permissions, Mode, Cloud Brain & Keys)
    if (showSettingsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSettingsSheet = false },
            sheetState = sheetState,
            modifier = Modifier.statusBarsPadding(),
            containerColor = AeroColors.BgSurface1,
            contentColor = AeroColors.TextPrimary,
            scrimColor = AeroColors.SheetScrim,
            shape = RectangleShape,
            dragHandle = { AeroSheetTopChrome() },
        ) {
            SettingsAndSetupSheetContent(
                snapshot = snapshot,
                hasMic = hasMic,
                configRevision = configRevision,
                configStore = configStore,
                onUpdateWakeWord = onUpdateWakeWord,
                onOpenAccessibility = onOpenAccessibility,
                onOpenAppInfo = onOpenAppInfo,
                onToggleScreenCapture = onToggleScreenCapture,
                onRequestMic = onRequestMic,
                onSelectMode = onSelectMode,
                onSelectModel = onSelectModel,
                onSelectStt = onSelectStt,
                onSaveApiKey = onSaveApiKey,
                onSaveGroqKey = onSaveGroqKey,
                onTestConnection = onTestConnection,
                onOpenTestLab = {
                    showSettingsSheet = false
                    onOpenTestLab()
                },
                onRunDryRun = {
                    showSettingsSheet = false
                    onRunDryRun()
                },
            )
        }
    }
}

@Composable
private fun TopBarIconButton(
    icon: ImageVector,
    description: String,
    showDot: Boolean,
    dotColor: Color,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    Box(
        modifier = Modifier
            .size(40.dp)
            .background(AeroColors.BgSurface1, RectangleShape)
            .border(BorderStroke(1.dp, AeroColors.BorderSubtle), RectangleShape)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button) {
                AeroHaptics.tick(view)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = AeroColors.TextPrimary,
            modifier = Modifier.size(17.dp),
        )
        if (showDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(5.dp)
                    .background(dotColor, RectangleShape),
            )
        }
    }
}

@Composable
private fun WakeWordBeaconTag(
    enabled: Boolean,
    wakeWordName: String,
    onClick: () -> Unit,
) {
    val displayName = wakeWordName.trim().ifEmpty { ConfigStore.DEFAULT_WAKE_WORD }.uppercase(Locale.US)
    val label = if (enabled) "HANDS-FREE · HEY $displayName" else "TAP TO SET WAKE WORD"
    val dotColor = if (enabled) AeroColors.AccentActing else AeroColors.TextSubtle
    val borderColor = if (enabled) AeroColors.AccentActing.copy(alpha = 0.42f) else AeroColors.BorderSubtle

    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .background(AeroColors.BgSurface1, RectangleShape)
            .border(1.dp, borderColor, RectangleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
    ) {
        Box(
            modifier = Modifier.size(10.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (enabled) {
                val pulseTransition = rememberInfiniteTransition(label = "wake_led_pulse")
                val ledScale by pulseTransition.animateFloat(
                    initialValue = 0.75f,
                    targetValue = 1.25f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 1800, easing = LinearEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "wake_led_scale",
                )
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .graphicsLayer {
                            scaleX = ledScale
                            scaleY = ledScale
                            alpha = 0.32f
                        }
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
        Text(
            text = label,
            style = AeroType.mono.copy(fontSize = 10.sp, letterSpacing = 0.14.sp),
            color = if (enabled) AeroColors.TextPure else AeroColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun buildStepChipLabel(snapshot: SessionSnapshot): String? {
    val st = snapshot.state
    val modelShort = OpenCodeGoModels.specFor(snapshot.activeModelId)
        ?.shortName
        ?.uppercase(Locale.US)
        ?: "CLOUD"
    return when (st) {
        is AgentState.Thinking -> {
            if (st.maxSteps > 1) "STEP ${st.stepIndex} OF ${st.maxSteps} · $modelShort"
            else "THINKING · $modelShort"
        }

        is AgentState.Acting -> {
            if (st.maxSteps > 1) "STEP ${st.stepIndex} OF ${st.maxSteps} · ACTING"
            else "ACTING"
        }

        is AgentState.Guiding -> "GUIDE MODE"
        is AgentState.Listening -> if (st.isMicActive) "LISTENING" else null
        is AgentState.AwaitingConfirm -> "CONFIRMATION REQUIRED"
        is AgentState.SecurePaused -> "PRIVACY PAUSE"
        is AgentState.UserOverride -> "PAUSED"
        is AgentState.Idle -> null
    }
}

private fun liveStageCaption(state: AgentState): String = when (state) {
    is AgentState.Idle -> ""
    is AgentState.Listening -> state.caption.ifBlank {
        if (state.isMicActive) "Listening..." else "Done."
    }

    is AgentState.Thinking -> state.caption.ifBlank { "Planning next step..." }
    is AgentState.Acting -> state.caption.ifBlank { "Executing on screen..." }
    is AgentState.Guiding -> state.caption.ifBlank { "Tap ${state.label}" }
    is AgentState.AwaitingConfirm -> state.request.summaryTitle
    is AgentState.SecurePaused -> state.reason
    is AgentState.UserOverride -> "Paused — ${state.reason}"
}

@Composable
private fun InlineConfirmationCard(
    request: ConfirmRequest,
    onCancel: () -> Unit,
    onApprove: () -> Unit,
) {
    val view = LocalView.current
    AeroCard(
        backgroundColor = AeroColors.BgSurface1,
        borderColor = AeroColors.AccentConfirm,
        contentPadding = PaddingValues(AeroSpace.Space16),
        modifier = Modifier.fillMaxWidth(),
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
                        .background(AeroColors.BgSurface2, RectangleShape)
                        .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                        .padding(horizontal = AeroSpace.Space8, vertical = 2.dp),
                ) {
                    Text(
                        text = request.appLabel.uppercase(Locale.US),
                        style = AeroType.mono.copy(fontSize = 9.5.sp),
                        color = AeroColors.TextPrimary,
                    )
                }
            }
        }

        Spacer(Modifier.height(AeroSpace.Space8))
        Text(
            text = request.summaryTitle,
            style = AeroType.sectionTitle,
            color = AeroColors.TextPure,
        )

        if (request.fields.isNotEmpty()) {
            Spacer(Modifier.height(AeroSpace.Space8))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AeroColors.BgInput, RectangleShape)
                    .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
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
                            color = AeroColors.TextPure,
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
                onClick = {
                    AeroHaptics.rejectError(view)
                    onCancel()
                },
                variant = NeoPopVariant.OBSIDIAN,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(0.9f),
                contentDescriptionText = "Cancel",
            )
            AeroNeoPopButton(
                text = "APPROVE",
                onClick = {
                    AeroHaptics.confirmSuccess(view)
                    onApprove()
                },
                variant = NeoPopVariant.EMERALD,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.weight(1.1f),
                contentDescriptionText = "Approve",
            )
        }
    }
}

@Composable
private fun ActivitySheetContent(steps: List<StepLogEntry>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AeroSpace.Space16)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
    ) {
        Spacer(Modifier.height(AeroSpace.Space12))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = "EXECUTION LOG", style = AeroType.kicker)
                Text(text = "Activity", style = AeroType.sheetTitle)
            }
            Box(
                modifier = Modifier
                    .background(AeroColors.BgSurface2, RectangleShape)
                    .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = "${steps.size} STEPS",
                    style = AeroType.mono,
                    color = AeroColors.TextSecondary,
                )
            }
        }

        Spacer(Modifier.height(AeroSpace.Space8))
        AeroMetallicDivider()
        Spacer(Modifier.height(AeroSpace.Space8))

        if (steps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AeroColors.BgSurface2, RectangleShape)
                    .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                    .padding(AeroSpace.Space24),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = AeroIcons.History,
                        contentDescription = null,
                        tint = AeroColors.TextMuted,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "No actions yet",
                        style = AeroType.sectionTitle,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(AeroSpace.Space4))
                    Text(
                        text = "Speak or type a command to trace every step and latency here.",
                        style = AeroType.caption,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            steps.reversed().forEachIndexed { idx, step ->
                AeroStaggeredEntrance(index = idx.coerceAtMost(5)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AeroColors.BgSurface2, RectangleShape)
                            .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                            .padding(14.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .size(7.dp)
                                .background(
                                    if (step.succeeded) AeroColors.AccentActing else AeroColors.AccentDanger,
                                    RectangleShape,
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
                                Box(
                                    modifier = Modifier
                                        .background(AeroColors.BgSurface1, RectangleShape)
                                        .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = step.routeBadge.uppercase(Locale.US),
                                        style = AeroType.mono.copy(fontSize = 9.5.sp),
                                        color = AeroColors.TextSecondary,
                                    )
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
private fun SettingsAndSetupSheetContent(
    snapshot: SessionSnapshot,
    hasMic: Boolean,
    configRevision: Int,
    configStore: ConfigStore,
    onUpdateWakeWord: (Boolean, String) -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onToggleScreenCapture: () -> Unit,
    onRequestMic: () -> Unit,
    onSelectMode: (ExecutionMode) -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectStt: (SttBackend) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onSaveGroqKey: (String) -> Unit,
    onTestConnection: suspend () -> Result<Pair<String, Long>>,
    onOpenTestLab: () -> Unit,
    onRunDryRun: () -> Unit,
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val currentStt = remember(configRevision) { configStore.sttBackend }
    val hasOverride = remember(configRevision) { configStore.hasUserApiKeyOverride }
    val hasBundled = remember(configRevision) { configStore.hasBundledApiKey }
    val hasGroqKey = remember(configRevision) { configStore.groqApiKey.isNotBlank() }

    var wakeNameDraft by remember(snapshot.wakeWordName) { mutableStateOf(snapshot.wakeWordName) }
    var restrictedHelpExpanded by rememberSaveable { mutableStateOf(false) }
    var apiKeyDraft by remember { mutableStateOf("") }
    var groqKeyDraft by remember { mutableStateOf("") }
    var showGroqOverride by remember { mutableStateOf(false) }
    var testingConnection by remember { mutableStateOf(false) }
    var connectionResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val previewWakeName = wakeNameDraft.trim().ifEmpty { ConfigStore.DEFAULT_WAKE_WORD }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AeroSpace.Space16)
            .navigationBarsPadding()
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(AeroSpace.Space16),
    ) {
        Spacer(Modifier.height(AeroSpace.Space8))

        // Editorial Sheet Header
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = "ENGINE & ACCESS", style = AeroType.kicker)
            Text(text = "Control Center", style = AeroType.sheetTitle)
        }

        AeroMetallicDivider()

        // SECTION 1: HANDS-FREE WAKE WORD
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text = "HANDS-FREE WAKE WORD", style = AeroType.kicker)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AeroColors.BgSurface2, RectangleShape)
                    .border(
                        width = 1.dp,
                        color = if (snapshot.wakeWordEnabled) {
                            AeroColors.AccentActing.copy(alpha = 0.50f)
                        } else {
                            AeroColors.BorderSubtle
                        },
                        shape = RectangleShape,
                    )
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Hands-Free Activation"
                    }
                    .toggleable(
                        value = snapshot.wakeWordEnabled,
                        role = Role.Switch,
                        onValueChange = { next ->
                            AeroHaptics.toggle(view, next)
                            onUpdateWakeWord(next, previewWakeName)
                        },
                    )
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Hands-Free Activation",
                        style = AeroType.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = AeroColors.TextPure,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Say 'Hey $previewWakeName' from any screen",
                        style = AeroType.caption,
                        color = if (snapshot.wakeWordEnabled) AeroColors.AccentActing else AeroColors.TextSecondary,
                    )
                }
                Spacer(Modifier.width(AeroSpace.Space8))
                AeroToggle(
                    checked = snapshot.wakeWordEnabled,
                    onCheckedChange = null,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
            ) {
                BasicTextField(
                    value = wakeNameDraft,
                    onValueChange = { wakeNameDraft = it.take(24) },
                    singleLine = true,
                    textStyle = AeroType.body.copy(color = AeroColors.TextPure),
                    cursorBrush = SolidColor(AeroColors.AccentListening),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = { onUpdateWakeWord(snapshot.wakeWordEnabled, previewWakeName) },
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(AeroSpace.TouchTarget)
                        .semantics { contentDescription = "Wake word name" },
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(AeroColors.BgInput, RectangleShape)
                                .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (wakeNameDraft.isEmpty()) {
                                Text(
                                    text = "Call me... (e.g. Aero, Jarvis, Nova)",
                                    style = AeroType.caption,
                                    color = AeroColors.TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )

                AeroNeoPopButton(
                    text = "SAVE",
                    onClick = { onUpdateWakeWord(snapshot.wakeWordEnabled, previewWakeName) },
                    variant = NeoPopVariant.PRIMARY,
                    height = 45.dp,
                    modifier = Modifier.width(96.dp),
                    contentDescriptionText = "Save Wake Word",
                )
            }
        }

        AeroMetallicDivider()

        // SECTION 2: SYSTEM SETUP
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text = "SYSTEM SETUP", style = AeroType.kicker)

            SetupRow(
                title = "Assistant Control",
                subtitle = "Reads UI & powers the Dynamic Island",
                statusLabel = if (snapshot.accessibilityConnected) "ON" else "OFF",
                isReady = snapshot.accessibilityConnected,
                actionText = if (snapshot.accessibilityConnected) "Manage" else "Enable",
                onAction = onOpenAccessibility,
            )

            // Collapsible Restricted Settings Help Accordion
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable {
                            AeroHaptics.tick(view)
                            restrictedHelpExpanded = !restrictedHelpExpanded
                        }
                        .padding(vertical = AeroSpace.Space8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Restricted Settings Help",
                        style = AeroType.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = AeroColors.AccentListening,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (restrictedHelpExpanded) {
                            Icons.Rounded.KeyboardArrowUp
                        } else {
                            Icons.Rounded.KeyboardArrowDown
                        },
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
                            .background(AeroColors.BgInput, RectangleShape)
                            .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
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
            }

            SetupRow(
                title = "Screen Vision",
                subtitle = "Lets Cloud AI inspect icons & visual layouts",
                statusLabel = if (snapshot.screenCaptureActive) "ACTIVE" else "OFF",
                isReady = snapshot.screenCaptureActive,
                actionText = if (snapshot.screenCaptureActive) "Stop" else "Start",
                onAction = onToggleScreenCapture,
            )

            SetupRow(
                title = "Microphone",
                subtitle = "Voice commands & hands-free wake word",
                statusLabel = if (hasMic) "READY" else "NEEDED",
                isReady = hasMic,
                actionText = if (hasMic) "Ready" else "Allow",
                onAction = onRequestMic,
            )
        }

        AeroMetallicDivider()

        // SECTION 3: EXECUTION MODE
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Text(text = "EXECUTION MODE", style = AeroType.kicker)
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
                    ExecutionMode.ACT -> "Executes taps, typing, and multi-step flows end to end."
                    ExecutionMode.GUIDE -> "Highlights targets on screen without tapping."
                    ExecutionMode.DRY_RUN -> "Previews planned actions with zero screen touches."
                },
                style = AeroType.caption,
                color = AeroColors.TextSecondary,
            )
        }

        AeroMetallicDivider()

        // SECTION 4: BRAIN, VOICE & KEYS
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Text(text = "CLOUD VISION BRAIN", style = AeroType.kicker)
            OpenCodeGoModels.catalog.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                ) {
                    pair.forEach { spec ->
                        val selected = spec.id == snapshot.activeModelId
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .background(
                                    if (selected) AeroColors.PrimaryFill else AeroColors.BgSurface2,
                                    RectangleShape,
                                )
                                .border(
                                    width = 1.dp,
                                    color = if (selected) AeroColors.PrimaryFill else AeroColors.BorderSubtle,
                                    shape = RectangleShape,
                                )
                                .clickable {
                                    AeroHaptics.tick(view)
                                    onSelectModel(spec.id)
                                }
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
                                    color = if (selected) AeroColors.PrimaryOnFill else AeroColors.TextPure,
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
            val selectedSpec = OpenCodeGoModels.specFor(snapshot.activeModelId)
            Text(
                text = selectedSpec?.roleHint ?: "Vision & tool model",
                style = AeroType.caption,
                color = AeroColors.TextSecondary,
            )
        }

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

        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "OPENCODE GO API KEY", style = AeroType.kicker)
                val (statusText, statusColor) = when {
                    hasOverride -> "CUSTOM ACTIVE" to AeroColors.AccentActing
                    hasBundled -> "LOCAL CONFIG" to AeroColors.AccentActing
                    else -> "KEY NEEDED" to AeroColors.AccentConfirm
                }
                Text(
                    text = statusText,
                    style = AeroType.mono.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                    color = statusColor,
                )
            }

            MaskedKeyInputRow(
                value = apiKeyDraft,
                onValueChange = { apiKeyDraft = it },
                placeholder = "Paste custom key (blank for local)",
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
                                    AeroHaptics.confirmSuccess(view)
                                    true to "Connected in ${formatInteger(ms)} ms ($label)"
                                },
                                onFailure = { err ->
                                    AeroHaptics.rejectError(view)
                                    false to "Failed: ${err.message ?: "Check key & internet"}"
                                },
                            )
                        }
                    }
                },
                variant = NeoPopVariant.PRIMARY,
                height = AeroSpace.TouchTarget,
                enabled = !testingConnection,
                shimmerEnabled = !testingConnection,
                modifier = Modifier.fillMaxWidth(),
                contentDescriptionText = "Test Connection",
            )

            connectionResult?.let { (ok, message) ->
                Text(
                    text = message,
                    style = AeroType.mono.copy(fontSize = 11.sp),
                    color = if (ok) AeroColors.AccentActing else AeroColors.AccentDanger,
                )
            }
        }

        val groqVisible = currentStt == SttBackend.GROQ_WHISPER || showGroqOverride
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clickable {
                        AeroHaptics.tick(view)
                        showGroqOverride = !showGroqOverride
                    }
                    .padding(vertical = AeroSpace.Space8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = "GROQ WHISPER KEY (OPTIONAL)", style = AeroType.kicker)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (hasGroqKey) "SAVED" else "OPTIONAL",
                        style = AeroType.mono.copy(fontSize = 9.5.sp),
                        color = if (hasGroqKey) AeroColors.AccentActing else AeroColors.TextMuted,
                    )
                    if (currentStt != SttBackend.GROQ_WHISPER) {
                        Icon(
                            imageVector = if (groqVisible) {
                                Icons.Rounded.KeyboardArrowUp
                            } else {
                                Icons.Rounded.KeyboardArrowDown
                            },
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
                    placeholder = "gsk_... (blank to clear)",
                    onSave = {
                        onSaveGroqKey(groqKeyDraft)
                        groqKeyDraft = ""
                    },
                )
            }
        }

        AeroMetallicDivider()

        // Developer Footer Row: Open Test Lab + 1-Tap Dry-Run
        Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
            Text(text = "DEVELOPER TOOLS", style = AeroType.kicker)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
            ) {
                AeroNeoPopButton(
                    text = "OPEN TEST LAB",
                    onClick = onOpenTestLab,
                    variant = NeoPopVariant.OBSIDIAN,
                    icon = AeroIcons.Science,
                    height = 44.dp,
                    modifier = Modifier.weight(1f),
                    contentDescriptionText = "Open Test Lab",
                )
                AeroNeoPopButton(
                    text = "1-TAP DRY-RUN",
                    onClick = onRunDryRun,
                    variant = NeoPopVariant.OBSIDIAN,
                    icon = Icons.Rounded.PlayArrow,
                    height = 44.dp,
                    modifier = Modifier.weight(1f),
                    contentDescriptionText = "1-Tap Dry-Run",
                )
            }
        }

        Spacer(Modifier.height(AeroSpace.Space24))
    }
}

@Composable
private fun SetupRow(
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
                    style = AeroType.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = AeroColors.TextPure,
                )
                Box(
                    modifier = Modifier
                        .background(
                            if (isReady) AeroColors.AccentActing.copy(alpha = 0.14f)
                            else AeroColors.AccentConfirm.copy(alpha = 0.14f),
                            RectangleShape,
                        )
                        .border(
                            width = 1.dp,
                            color = if (isReady) AeroColors.AccentActing.copy(alpha = 0.45f)
                            else AeroColors.AccentConfirm.copy(alpha = 0.45f),
                            shape = RectangleShape,
                        )
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = statusLabel,
                        style = AeroType.mono.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                        color = if (isReady) AeroColors.AccentActing else AeroColors.AccentConfirm,
                    )
                }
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
    val view = LocalView.current
    Box(
        modifier = modifier
            .height(36.dp)
            .background(if (emphasized) AeroColors.PrimaryFill else AeroColors.BgSurface2, RectangleShape)
            .border(
                width = 1.dp,
                color = if (emphasized) AeroColors.PrimaryFill else AeroColors.BorderCrisp,
                shape = RectangleShape,
            )
            .clickable(role = Role.Button) {
                AeroHaptics.tick(view)
                onClick()
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label.uppercase(Locale.US),
            style = AeroType.button.copy(fontSize = 10.5.sp),
            color = if (emphasized) AeroColors.PrimaryOnFill else AeroColors.TextPure,
            maxLines = 1,
        )
    }
}

@Composable
private fun MaskedKeyInputRow(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    onSave: () -> Unit,
) {
    val view = LocalView.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = AeroType.body.copy(color = AeroColors.TextPure),
            cursorBrush = SolidColor(AeroColors.AccentListening),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSave() }),
            modifier = Modifier
                .weight(1f)
                .height(AeroSpace.TouchTarget)
                .semantics { contentDescription = placeholder },
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AeroColors.BgInput, RectangleShape)
                        .border(1.dp, AeroColors.BorderSubtle, RectangleShape)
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
                    innerTextField()
                }
            },
        )

        Surface(
            modifier = Modifier
                .height(AeroSpace.TouchTarget)
                .clickable(role = Role.Button) {
                    AeroHaptics.tick(view)
                    onSave()
                },
            shape = RectangleShape,
            color = AeroColors.BgSurface2,
            border = BorderStroke(1.dp, AeroColors.BorderCrisp),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = AeroSpace.Space16),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "SAVE",
                    style = AeroType.button.copy(fontSize = 11.sp),
                    color = AeroColors.TextPure,
                )
            }
        }
    }
}

private fun formatInteger(value: Long): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

private val CONSUMER_QUICK_CHIPS = listOf(
    "Play lo-fi on YouTube",
    "Open Display settings",
    "Find coffee nearby",
)
