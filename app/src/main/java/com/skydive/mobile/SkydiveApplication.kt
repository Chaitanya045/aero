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
import com.skydive.mobile.system.WakeWordService
import com.skydive.mobile.ui.BiometricApprovalRegistry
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
                BiometricApprovalRegistry.clearAll()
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
        sessionController.setWakeWordConfig(configStore.wakeWordEnabled, configStore.wakeWordName)

        wireSystemCallbacks()
        observeOverlayUpdates()
        refreshSystemStatus()

        if (configStore.wakeWordEnabled && hasRecordAudioPermission()) {
            runCatching {
                WakeWordService.start(this, configStore.wakeWordName)
            }.onFailure { err ->
                Log.w(TAG, "Deferred wake-word service start until app is foregrounded", err)
            }
        }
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
            BiometricApprovalRegistry.clearAll()
            sessionController.handleSecureScreen(pkg, reason)
        }
        SkydiveAccessibilityService.onServiceConnectionChanged = {
            refreshSystemStatus()
        }

        ScreenCaptureService.onCaptureStateChanged = {
            refreshSystemStatus()
        }
        ScreenCaptureService.onSecureFrameDetected = {
            BiometricApprovalRegistry.clearAll()
            val pkg = SkydiveAccessibilityService.instance
                ?.currentForegroundPackage()
                .orEmpty()
                .ifBlank { "secure_app" }
            sessionController.handleSecureScreen(
                packageName = pkg,
                reason = "Banking/private screen detected — paused for your privacy",
            )
        }

        WakeWordService.onWakeTriggered = { trailingCommand ->
            if (trailingCommand.isNotBlank()) {
                submitCommand(trailingCommand)
            } else {
                startVoiceListen()
            }
        }
        WakeWordService.onStoppedByUser = {
            configStore.wakeWordEnabled = false
            sessionController.setWakeWordConfig(false, configStore.wakeWordName)
        }
    }

    private fun observeOverlayUpdates() {
        appScope.launch {
            sessionController.snapshot.collect { snap ->
                overlayManager.renderSnapshot(snap)
                val state = snap.state
                when {
                    state is AgentState.Thinking ||
                        state is AgentState.Acting ||
                        (state is AgentState.Listening && state.isMicActive) -> {
                        WakeWordService.pauseForActiveSession()
                        SkydiveAccessibilityService.instance?.onSessionActiveChanged(true)
                    }

                    state is AgentState.Idle ||
                        (state is AgentState.Listening && !state.isMicActive) -> {
                        SkydiveAccessibilityService.instance?.onSessionActiveChanged(false)
                        if (configStore.wakeWordEnabled && WakeWordService.isRunning) {
                            WakeWordService.resumeAfterActiveSession()
                        }
                    }
                }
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
        val currentState = sessionController.snapshot.value.state
        if (currentState is AgentState.Thinking || currentState is AgentState.Acting) {
            sessionController.steer(command, allowOwnPackage = effectiveAllowOwn)
        } else {
            sessionController.submitUserCommand(command, allowOwnPackage = effectiveAllowOwn)
        }
    }

    override fun steer(instruction: String, allowOwnPackage: Boolean) {
        val effectiveAllowOwn = allowOwnPackage || FixtureActivity.isForeground
        sessionController.steer(instruction, allowOwnPackage = effectiveAllowOwn)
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

    override fun setWakeWordConfig(enabled: Boolean, name: String) {
        configStore.wakeWordEnabled = enabled
        configStore.wakeWordName = name
        val effectiveName = configStore.wakeWordName
        sessionController.setWakeWordConfig(enabled, effectiveName)

        if (enabled) {
            if (hasRecordAudioPermission()) {
                if (WakeWordService.isRunning) {
                    WakeWordService.updateWakeName(this, effectiveName)
                    val state = sessionController.snapshot.value.state
                    if (state is AgentState.Idle || (state is AgentState.Listening && !state.isMicActive)) {
                        WakeWordService.resumeAfterActiveSession()
                    }
                } else {
                    runCatching {
                        WakeWordService.start(this, effectiveName)
                    }.onFailure { err ->
                        Log.w(TAG, "Unable to start WakeWordService", err)
                    }
                }
            }
        } else {
            WakeWordService.stop(this)
        }
    }

    override fun hardStop(reason: String) {
        BiometricApprovalRegistry.clearAll()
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
        if (!hasRecordAudioPermission()) {
            sessionController.showStatus("Allow Microphone permission in AERO app")
            return
        }

        WakeWordService.pauseForActiveSession()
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
        if (configStore.wakeWordEnabled && !WakeWordService.isRunning && hasRecordAudioPermission()) {
            runCatching {
                WakeWordService.start(this, configStore.wakeWordName)
            }.onFailure { err ->
                Log.w(TAG, "Unable to start WakeWordService on foreground transition", err)
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun approvePendingConfirm() {
        sessionController.approvePendingConfirm()
    }

    override fun cancelPendingConfirm() {
        BiometricApprovalRegistry.clearAll()
        sessionController.cancelPendingConfirm()
    }

    private companion object {
        const val TAG = "SkydiveApp"
    }
}
