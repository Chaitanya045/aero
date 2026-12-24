package com.skydive.mobile

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.skydive.mobile.core.cloud.OpenCodeGoClient
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.SttBackend
import com.skydive.mobile.core.state.AgentSessionController
import com.skydive.mobile.system.AndroidDeviceDriver
import com.skydive.mobile.system.AndroidSpeechRecognizerEngine
import com.skydive.mobile.system.GroqWhisperSttEngine
import com.skydive.mobile.system.HybridVoiceInputEngine
import com.skydive.mobile.system.IntentShortcutRunner
import com.skydive.mobile.system.OpenCodeGoAudioSttEngine
import com.skydive.mobile.system.ScreenCaptureService
import com.skydive.mobile.system.SkydiveAccessibilityService
import com.skydive.mobile.system.SkydiveImeService
import com.skydive.mobile.system.VoiceCoordinator
import com.skydive.mobile.ui.ConfigStore
import com.skydive.mobile.ui.FixtureActivity
import com.skydive.mobile.ui.MainAppHost
import com.skydive.mobile.ui.overlay.SkydiveOverlayManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SkydiveApplication : Application(), MainAppHost {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Recovered uncaught coroutine exception", throwable)
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    override lateinit var configStore: ConfigStore
        private set

    private lateinit var intentShortcutRunner: IntentShortcutRunner
    private lateinit var voiceCoordinator: VoiceCoordinator
    private lateinit var overlayManager: SkydiveOverlayManager
    private lateinit var cloudClient: OpenCodeGoClient
    private lateinit var deviceDriver: AndroidDeviceDriver
    private lateinit var sessionController: AgentSessionController

    override val sessionFlow: StateFlow<SessionSnapshot>
        get() = sessionController.snapshot

    override val micRmsFlow: StateFlow<Float>
        get() = voiceCoordinator.micRmsFlow

    override fun onCreate() {
        super.onCreate()

        configStore = ConfigStore(this)
        intentShortcutRunner = IntentShortcutRunner(this)

        val configProvider = { configStore.currentCloudConfig() }
        val openCodeAudioStt = OpenCodeGoAudioSttEngine(configProvider = configProvider)
        val groqWhisperStt = GroqWhisperSttEngine(configProvider = configProvider)
        val deviceSpeechEngine = AndroidSpeechRecognizerEngine(this)
        val hybridVoiceEngine = HybridVoiceInputEngine(
            context = this,
            configProvider = configProvider,
            openCodeStt = openCodeAudioStt,
            groqStt = groqWhisperStt,
            deviceEngine = deviceSpeechEngine,
            appVocabularyProvider = { intentShortcutRunner.listTopAppNames() },
        )
        voiceCoordinator = VoiceCoordinator(
            context = this,
            voiceInputEngine = hybridVoiceEngine,
        )

        overlayManager = SkydiveOverlayManager(
            onWakeListening = { startVoiceListen() },
            onStopVoiceListen = { stopVoiceListen() },
            onCollapseToIdle = {
                voiceCoordinator.stopListening()
                sessionController.collapseToIdle()
            },
            onHardStop = { reason -> hardStop(reason) },
            onApproveConfirm = { approvePendingConfirm() },
            onCancelConfirm = { cancelPendingConfirm() },
            onQuickCommand = { cmd -> submitCommand(cmd) },
        )

        cloudClient = OpenCodeGoClient(configProvider = configProvider)

        deviceDriver = AndroidDeviceDriver(
            context = this,
            intentShortcutRunner = intentShortcutRunner,
            voiceCoordinator = voiceCoordinator,
            overlayRenderer = overlayManager,
        )

        sessionController = AgentSessionController(
            driver = deviceDriver,
            cloudPlanner = cloudClient,
            scope = appScope,
            isOwnPackageAllowed = { FixtureActivity.isForeground },
        )

        sessionController.setMode(configStore.executionMode)
        sessionController.setActiveModel(configStore.modelId)
        sessionController.setActiveSttLabel(configStore.sttBackend.shortLabel)

        wireSystemCallbacks()
        observeOverlayUpdates()
        refreshSystemStatus()
    }

    private fun wireSystemCallbacks() {
        SkydiveAccessibilityService.overlayRenderer = overlayManager
        SkydiveAccessibilityService.isActivelyRunning = {
            val st = sessionController.snapshot.value.state
            st is AgentState.Thinking ||
                st is AgentState.Acting ||
                (st is AgentState.Listening && st.isMicActive) ||
                st is AgentState.AwaitingConfirm ||
                st is AgentState.Guiding
        }
        SkydiveAccessibilityService.onHardStopRequested = { reason ->
            hardStop(reason)
        }
        SkydiveAccessibilityService.onSecureScreenDetected = { pkg, reason ->
            sessionController.handleSecureScreen(pkg, reason)
        }
        SkydiveAccessibilityService.onServiceConnectionChanged = {
            refreshSystemStatus()
        }

        ScreenCaptureService.onCaptureStateChanged = {
            refreshSystemStatus()
        }
        ScreenCaptureService.onSecureFrameDetected = {
            val pkg = SkydiveAccessibilityService.instance
                ?.currentForegroundPackage()
                .orEmpty()
                .ifBlank { "secure_app" }
            sessionController.handleSecureScreen(
                packageName = pkg,
                reason = "Banking/private screen detected — paused for your privacy",
            )
        }
    }

    private fun observeOverlayUpdates() {
        appScope.launch {
            sessionController.snapshot.collect { snap ->
                overlayManager.renderSnapshot(snap)
            }
        }
        appScope.launch {
            voiceCoordinator.micRmsFlow.collect { rms ->
                overlayManager.updateMicLevel(rms)
            }
        }
    }

    override fun submitCommand(command: String, allowOwnPackage: Boolean) {
        val effectiveAllowOwn = allowOwnPackage || FixtureActivity.isForeground
        sessionController.submitUserCommand(command, allowOwnPackage = effectiveAllowOwn)
    }

    override fun runDryRunDemo() {
        if (SkydiveAccessibilityService.instance == null) {
            sessionController.showStatus("Enable Assistant Control above to preview on screen")
            return
        }
        sessionController.submitUserCommand(
            command = "open maps",
            allowOwnPackage = true,
            modeOverride = ExecutionMode.DRY_RUN,
        )
    }

    override fun setMode(mode: ExecutionMode) {
        configStore.executionMode = mode
        sessionController.setMode(mode)
    }

    override fun setModel(modelId: String) {
        configStore.modelId = modelId
        sessionController.setActiveModel(modelId)
    }

    override fun setSttBackend(backend: SttBackend) {
        configStore.sttBackend = backend
        sessionController.setActiveSttLabel(backend.shortLabel)
    }

    override fun hardStop(reason: String) {
        voiceCoordinator.stopListening()
        voiceCoordinator.stopSpeaking()
        sessionController.hardStop(reason)
    }

    override fun startScreenCapture(resultCode: Int, data: Intent) {
        ScreenCaptureService.start(this, resultCode, data)
        refreshSystemStatus()
    }

    override fun stopScreenCapture() {
        ScreenCaptureService.stop(this)
        refreshSystemStatus()
    }

    override fun startVoiceListen() {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            sessionController.showStatus("Allow Microphone permission in AERO app")
            return
        }

        sessionController.startListeningSession("Listening...")
        voiceCoordinator.startListening(
            onPartial = { partial ->
                if (partial.isNotBlank()) {
                    sessionController.updateListeningCaption(partial)
                }
            },
            onFinal = { finalText ->
                if (finalText.isNotBlank()) {
                    submitCommand(finalText)
                }
            },
            onError = { err ->
                val current = sessionController.snapshot.value.state
                if (current is AgentState.Listening && current.isMicActive) {
                    if (err.contains("API key", ignoreCase = true)) {
                        sessionController.showStatus(err)
                    } else {
                        sessionController.collapseToIdle()
                    }
                }
                Log.d(TAG, "Voice listen ended: $err")
            },
        )
    }

    override fun stopVoiceListen() {
        voiceCoordinator.finishListeningAndTranscribe()
    }

    override suspend fun testOpenCodeGoConnection(): Result<Pair<String, Long>> =
        cloudClient.testConnection()

    override fun refreshSystemStatus() {
        sessionController.updateSystemStatus(
            accessibilityConnected = SkydiveAccessibilityService.instance != null,
            screenCaptureActive = ScreenCaptureService.isRunning,
            imeEnabled = SkydiveImeService.isActive(),
            speakerHalfDuplex = voiceCoordinator.isSpeakerHalfDuplex,
        )
    }

    override fun onMainActivityForegroundChanged() {
        overlayManager.onMainActivityForegroundChanged()
    }

    override fun approvePendingConfirm() {
        sessionController.approvePendingConfirm()
    }

    override fun cancelPendingConfirm() {
        sessionController.cancelPendingConfirm()
    }

    private companion object {
        const val TAG = "SkydiveApp"
    }
}
