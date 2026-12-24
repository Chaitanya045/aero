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
import com.skydive.mobile.core.state.AgentSessionController
import com.skydive.mobile.system.AndroidDeviceDriver
import com.skydive.mobile.system.IntentShortcutRunner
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

    private lateinit var voiceCoordinator: VoiceCoordinator
    private lateinit var overlayManager: SkydiveOverlayManager
    private lateinit var cloudClient: OpenCodeGoClient
    private lateinit var deviceDriver: AndroidDeviceDriver
    private lateinit var sessionController: AgentSessionController

    override val sessionFlow: StateFlow<SessionSnapshot>
        get() = sessionController.snapshot

    override fun onCreate() {
        super.onCreate()

        configStore = ConfigStore(this)
        voiceCoordinator = VoiceCoordinator(this)

        overlayManager = SkydiveOverlayManager(
            onWakeListening = { startVoiceListen() },
            onCollapseToIdle = {
                voiceCoordinator.stopListening()
                sessionController.collapseToIdle()
            },
            onHardStop = { reason -> hardStop(reason) },
            onApproveConfirm = { approvePendingConfirm() },
            onCancelConfirm = { cancelPendingConfirm() },
            onQuickCommand = { cmd -> submitCommand(cmd) },
        )

        cloudClient = OpenCodeGoClient(configProvider = { configStore.currentCloudConfig() })

        deviceDriver = AndroidDeviceDriver(
            context = this,
            intentShortcutRunner = IntentShortcutRunner(this),
            voiceCoordinator = voiceCoordinator,
            overlayRenderer = overlayManager,
        )

        sessionController = AgentSessionController(
            driver = deviceDriver,
            cloudPlanner = cloudClient,
            scope = appScope,
        )

        sessionController.setMode(configStore.executionMode)
        sessionController.setActiveModel(configStore.modelId)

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
                st is AgentState.Listening ||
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
    }

    override fun submitCommand(command: String, allowOwnPackage: Boolean) {
        val effectiveAllowOwn = allowOwnPackage || FixtureActivity.isForeground
        sessionController.submitUserCommand(command, allowOwnPackage = effectiveAllowOwn)
    }

    override fun runDryRunDemo() {
        if (SkydiveAccessibilityService.instance == null) {
            sessionController.wakeListening("Enable Assistant Control above to preview on screen")
            return
        }
        val previous = sessionController.snapshot.value.mode
        sessionController.setMode(ExecutionMode.DRY_RUN)
        sessionController.submitUserCommand("open maps", allowOwnPackage = true)
        if (previous != ExecutionMode.DRY_RUN) {
            appScope.launch {
                kotlinx.coroutines.delay(300)
                if (sessionController.snapshot.value.mode == ExecutionMode.DRY_RUN) {
                    sessionController.setMode(previous)
                }
            }
        }
    }

    override fun setMode(mode: ExecutionMode) {
        configStore.executionMode = mode
        sessionController.setMode(mode)
    }

    override fun setModel(modelId: String) {
        configStore.modelId = modelId
        sessionController.setActiveModel(modelId)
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
            sessionController.wakeListening("Allow Microphone permission in Skydive app")
            return
        }

        sessionController.wakeListening("Listening...")
        voiceCoordinator.startListening(
            onPartial = { partial ->
                if (partial.isNotBlank()) {
                    sessionController.wakeListening(partial)
                }
            },
            onFinal = { finalText ->
                if (finalText.isNotBlank()) {
                    submitCommand(finalText)
                }
            },
            onError = { err ->
                if (sessionController.snapshot.value.state is AgentState.Listening) {
                    sessionController.collapseToIdle()
                }
                Log.d(TAG, "Voice listen ended: $err")
            },
        )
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
