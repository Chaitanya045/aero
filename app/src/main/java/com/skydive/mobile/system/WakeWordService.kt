package com.skydive.mobile.system

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.skydive.mobile.core.router.WakeMatchResult
import com.skydive.mobile.core.router.WakeWordMatcher
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 14-16 compliant microphone foreground service providing zero-cost, silent
 * on-device custom wake-word detection with clean mic handoff to AERO's active session.
 */
class WakeWordService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopping = AtomicBoolean(false)
    private val pausedForSession = AtomicBoolean(false)
    private val listenGeneration = AtomicLong(0L)

    private var recognizer: SpeechRecognizer? = null
    private var recognizerActive = false
    private var sessionStartedElapsedMs = 0L
    private var lastTriggerElapsedMs = 0L
    private var consecutiveErrors = 0

    private var pendingRestartRunnable: Runnable? = null
    private var pendingPartialCommitRunnable: Runnable? = null
    private var pendingPartialTrailingCommand: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_WAKE -> {
                stopServiceCleanly(notifyUserStop = true)
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                stopServiceCleanly(notifyUserStop = false)
                return START_NOT_STICKY
            }
        }

        val incomingName = intent?.getStringExtra(EXTRA_WAKE_NAME)?.trim()
        if (!incomingName.isNullOrEmpty()) {
            currentWakeName = incomingName
        }

        if (!hasRecordAudioPermission(this)) {
            Log.w(TAG, "Missing RECORD_AUDIO permission; stopping WakeWordService")
            stopServiceCleanly(notifyUserStop = false)
            return START_NOT_STICKY
        }

        stopping.set(false)
        if (!promoteToForeground()) {
            stopServiceCleanly(notifyUserStop = false)
            return START_NOT_STICKY
        }

        instance = this
        isRunning = true

        if (intent?.action == ACTION_UPDATE_WAKE_NAME) {
            updateNotification()
            if (!pausedForSession.get() && !recognizerActive && pendingRestartRunnable == null) {
                scheduleRestartLocked(NORMAL_RESTART_DELAY_MS)
            }
            return START_STICKY
        }

        pausedForSession.set(false)
        runOnMain {
            if (!stopping.get() && !pausedForSession.get()) {
                if (!recognizerActive) {
                    startListeningLoopLocked()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping.set(true)
        isRunning = false
        if (instance === this) {
            instance = null
        }
        cancelAllCallbacksAndDestroyRecognizer()
        super.onDestroy()
    }

    fun pauseListening() {
        pausedForSession.set(true)
        listenGeneration.incrementAndGet()
        runOnMain {
            cancelScheduledRunnablesLocked()
            destroyRecognizerLocked()
        }
    }

    fun resumeListeningIfEnabled() {
        if (stopping.get() || !isRunning) return
        val wasPaused = pausedForSession.getAndSet(false)
        runOnMain {
            if (stopping.get() || pausedForSession.get() || !isRunning) return@runOnMain
            if (!wasPaused && (recognizerActive || pendingRestartRunnable != null)) {
                return@runOnMain
            }
            scheduleRestartLocked(RESUME_SETTLE_DELAY_MS)
        }
    }

    fun updateWakeName(name: String) {
        val cleaned = name.trim().ifEmpty { DEFAULT_WAKE_NAME }
        currentWakeName = cleaned
        runOnMain {
            if (!stopping.get() && isRunning) {
                updateNotification()
            }
        }
    }

    private fun promoteToForeground(): Boolean {
        ensureNotificationChannel()
        val notification = buildWakeNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to enter microphone foreground service state", t)
            false
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps AERO listening on-device for your custom wake word."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel()
        runCatching {
            manager.notify(NOTIFICATION_ID, buildWakeNotification())
        }
    }

    private fun buildWakeNotification(): Notification {
        val stopIntent = Intent(this, WakeWordService::class.java).apply {
            action = ACTION_STOP_WAKE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val triggerPhrase = WakeWordMatcher.displayTriggerPhrase(currentWakeName)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AERO Hands-Free Wake")
            .setContentText("Listening for '$triggerPhrase'")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPendingIntent,
            )
            .build()
    }

    private fun startListeningLoopLocked() {
        if (stopping.get() || pausedForSession.get() || !isRunning) return
        if (!hasRecordAudioPermission(this)) {
            stopServiceCleanly(notifyUserStop = false)
            return
        }

        cancelScheduledRunnablesLocked()
        val generation = listenGeneration.incrementAndGet()

        val sr = recognizer ?: createSpeechRecognizerInstance()?.also { recognizer = it }
        if (sr == null) {
            consecutiveErrors++
            scheduleRestartLocked(errorBackoffDelayMs(consecutiveErrors))
            return
        }

        sr.setRecognitionListener(createRecognitionListener(generation))
        sessionStartedElapsedMs = SystemClock.elapsedRealtime()
        recognizerActive = true

        val intent = buildRecognizerIntent()
        runCatching {
            sr.startListening(intent)
        }.onFailure { err ->
            Log.w(TAG, "Failed to start wake SpeechRecognizer", err)
            recognizerActive = false
            destroyRecognizerLocked()
            if (!stopping.get() && !pausedForSession.get() && listenGeneration.get() == generation) {
                consecutiveErrors++
                scheduleRestartLocked(errorBackoffDelayMs(consecutiveErrors))
            }
        }
    }

    private fun createSpeechRecognizerInstance(): SpeechRecognizer? {
        val appCtx = applicationContext ?: this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx)
        ) {
            val onDevice = runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx)
            }.getOrNull()
            if (onDevice != null) {
                return onDevice
            }
        }
        if (SpeechRecognizer.isRecognitionAvailable(appCtx)) {
            return runCatching {
                SpeechRecognizer.createSpeechRecognizer(appCtx)
            }.getOrNull()
        }
        return null
    }

    private fun buildRecognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_000L)
        }

    private fun createRecognitionListener(generation: Long): RecognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() {
                if (!isCurrentSession(generation)) return
                consecutiveErrors = 0
            }

            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (!isCurrentSession(generation)) return
                recognizerActive = false

                val buffered = pendingPartialTrailingCommand
                if (buffered != null) {
                    cancelPartialCommitLocked()
                    triggerWakeLocked(buffered)
                    return
                }

                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    Log.w(TAG, "Recognizer reported missing mic permission; stopping wake service")
                    stopServiceCleanly(notifyUserStop = false)
                    return
                }

                val elapsedSinceStart = SystemClock.elapsedRealtime() - sessionStartedElapsedMs
                val isNormalTimeout = (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                    elapsedSinceStart >= FAST_ERROR_WINDOW_MS

                if (isNormalTimeout) {
                    consecutiveErrors = 0
                    scheduleRestartLocked(NORMAL_RESTART_DELAY_MS)
                } else {
                    consecutiveErrors++
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_CLIENT
                    ) {
                        destroyRecognizerLocked()
                    }
                    scheduleRestartLocked(errorBackoffDelayMs(consecutiveErrors))
                }
            }

            override fun onResults(results: Bundle?) {
                if (!isCurrentSession(generation)) return
                recognizerActive = false

                val candidates = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                if (candidates.any { it.isNotBlank() }) {
                    consecutiveErrors = 0
                }

                val match = matchBestCandidate(candidates, currentWakeName)
                if (match != null) {
                    cancelPartialCommitLocked()
                    triggerWakeLocked(match.trailingCommand)
                    return
                }

                val buffered = pendingPartialTrailingCommand
                if (buffered != null) {
                    cancelPartialCommitLocked()
                    triggerWakeLocked(buffered)
                    return
                }

                scheduleRestartLocked(NORMAL_RESTART_DELAY_MS)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isCurrentSession(generation)) return
                val candidates = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                if (candidates.none { it.isNotBlank() }) return
                consecutiveErrors = 0

                val match = matchBestCandidate(candidates, currentWakeName) ?: return
                if (isWithinTriggerCooldown()) return

                if (match.trailingCommand.isBlank()) {
                    // Instant low-latency wake when only the wake phrase was spoken.
                    cancelPartialCommitLocked()
                    triggerWakeLocked("")
                } else {
                    // One-breath command still streaming in partials: allow a brief settle
                    // window so the complete trailing command arrives before dispatching.
                    pendingPartialTrailingCommand = match.trailingCommand
                    schedulePartialCommitLocked(generation, match.trailingCommand)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

    private fun matchBestCandidate(
        candidates: List<String>,
        wakeName: String,
    ): WakeMatchResult? {
        var best: WakeMatchResult? = null
        for (text in candidates) {
            if (text.isBlank()) continue
            val result = WakeWordMatcher.match(text, wakeName)
            if (result.matched) {
                if (best == null || result.trailingCommand.length > best.trailingCommand.length) {
                    best = result
                }
            }
        }
        return best
    }

    private fun triggerWakeLocked(trailingCommand: String) {
        if (stopping.get() || pausedForSession.get() || isWithinTriggerCooldown()) return
        lastTriggerElapsedMs = SystemClock.elapsedRealtime()
        consecutiveErrors = 0

        // Immediately pause and destroy recognizer so MicRecorderVad gets exclusive mic ownership.
        pausedForSession.set(true)
        listenGeneration.incrementAndGet()
        cancelScheduledRunnablesLocked()
        destroyRecognizerLocked()

        onWakeTriggered?.invoke(trailingCommand)
    }

    private fun isWithinTriggerCooldown(): Boolean {
        val last = lastTriggerElapsedMs
        return last > 0L && (SystemClock.elapsedRealtime() - last) < TRIGGER_COOLDOWN_MS
    }

    private fun isCurrentSession(generation: Long): Boolean {
        return !stopping.get() &&
            !pausedForSession.get() &&
            isRunning &&
            listenGeneration.get() == generation
    }

    private fun scheduleRestartLocked(delayMs: Long) {
        if (stopping.get() || pausedForSession.get() || !isRunning) return
        pendingRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingRestartRunnable = null
            startListeningLoopLocked()
        }
        pendingRestartRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
    }

    private fun schedulePartialCommitLocked(generation: Long, trailingCommand: String) {
        pendingPartialCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingPartialCommitRunnable = null
            if (!isCurrentSession(generation)) return@Runnable
            val command = pendingPartialTrailingCommand ?: trailingCommand
            pendingPartialTrailingCommand = null
            triggerWakeLocked(command)
        }
        pendingPartialCommitRunnable = runnable
        mainHandler.postDelayed(runnable, PARTIAL_COMMAND_SETTLE_MS)
    }

    private fun cancelPartialCommitLocked() {
        pendingPartialCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPartialCommitRunnable = null
        pendingPartialTrailingCommand = null
    }

    private fun cancelScheduledRunnablesLocked() {
        pendingRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRestartRunnable = null
        cancelPartialCommitLocked()
    }

    private fun destroyRecognizerLocked() {
        recognizerActive = false
        val sr = recognizer
        recognizer = null
        if (sr != null) {
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
    }

    private fun cancelAllCallbacksAndDestroyRecognizer() {
        listenGeneration.incrementAndGet()
        runOnMain {
            cancelScheduledRunnablesLocked()
            destroyRecognizerLocked()
        }
    }

    private fun stopServiceCleanly(notifyUserStop: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        isRunning = false
        if (instance === this) {
            instance = null
        }
        cancelAllCallbacksAndDestroyRecognizer()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
        if (notifyUserStop) {
            onStoppedByUser?.invoke()
        }
    }

    private fun errorBackoffDelayMs(errorCount: Int): Long = when {
        errorCount <= 1 -> ERROR_BACKOFF_FIRST_MS
        errorCount == 2 -> ERROR_BACKOFF_SECOND_MS
        else -> ERROR_BACKOFF_MAX_MS
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "WakeWordService"
        private const val CHANNEL_ID = "aero_wake_word"
        private const val CHANNEL_NAME = "AERO Hands-Free Wake"
        private const val NOTIFICATION_ID = 4301
        private const val STOP_REQUEST_CODE = 4302
        private const val DEFAULT_WAKE_NAME = "Aero"

        private const val ACTION_START = "com.skydive.mobile.action.START_WAKE"
        private const val ACTION_STOP = "com.skydive.mobile.action.STOP_WAKE_PROGRAMMATIC"
        const val ACTION_STOP_WAKE = "com.skydive.mobile.action.STOP_WAKE"
        private const val ACTION_UPDATE_WAKE_NAME = "com.skydive.mobile.action.UPDATE_WAKE_NAME"
        private const val EXTRA_WAKE_NAME = "extra_wake_name"

        private const val TRIGGER_COOLDOWN_MS = 1_500L
        private const val RESUME_SETTLE_DELAY_MS = 400L
        private const val NORMAL_RESTART_DELAY_MS = 400L
        private const val PARTIAL_COMMAND_SETTLE_MS = 450L
        private const val FAST_ERROR_WINDOW_MS = 600L
        private const val ERROR_BACKOFF_FIRST_MS = 1_200L
        private const val ERROR_BACKOFF_SECOND_MS = 3_000L
        private const val ERROR_BACKOFF_MAX_MS = 5_000L

        @Volatile
        private var instance: WakeWordService? = null

        @Volatile
        private var currentWakeName: String = DEFAULT_WAKE_NAME

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var onWakeTriggered: ((trailingCommand: String) -> Unit)? = null

        @Volatile
        var onStoppedByUser: (() -> Unit)? = null

        fun start(context: Context, wakeName: String) {
            val appCtx = context.applicationContext ?: context
            if (!hasRecordAudioPermission(appCtx)) {
                Log.w(TAG, "Cannot start WakeWordService without RECORD_AUDIO permission")
                return
            }
            val cleaned = wakeName.trim().ifEmpty { DEFAULT_WAKE_NAME }
            currentWakeName = cleaned
            val intent = Intent(appCtx, WakeWordService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_WAKE_NAME, cleaned)
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext ?: context
            val active = instance
            if (active != null) {
                active.stopServiceCleanly(notifyUserStop = false)
                return
            }
            val intent = Intent(appCtx, WakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            if (isRunning) {
                runCatching { appCtx.startService(intent) }
                    .onFailure { appCtx.stopService(Intent(appCtx, WakeWordService::class.java)) }
            } else {
                runCatching { appCtx.stopService(Intent(appCtx, WakeWordService::class.java)) }
            }
        }

        fun pauseForActiveSession() {
            instance?.pauseListening()
        }

        fun pauseListening() {
            pauseForActiveSession()
        }

        fun resumeAfterActiveSession() {
            instance?.resumeListeningIfEnabled()
        }

        fun resumeListeningIfEnabled() {
            resumeAfterActiveSession()
        }

        fun updateWakeName(context: Context, wakeName: String) {
            val cleaned = wakeName.trim().ifEmpty { DEFAULT_WAKE_NAME }
            currentWakeName = cleaned
            val active = instance
            if (active != null && isRunning) {
                active.updateWakeName(cleaned)
                return
            }
            if (isRunning) {
                val appCtx = context.applicationContext ?: context
                val intent = Intent(appCtx, WakeWordService::class.java).apply {
                    action = ACTION_UPDATE_WAKE_NAME
                    putExtra(EXTRA_WAKE_NAME, cleaned)
                }
                runCatching { appCtx.startService(intent) }
            }
        }

        fun updateWakeName(wakeName: String) {
            val cleaned = wakeName.trim().ifEmpty { DEFAULT_WAKE_NAME }
            currentWakeName = cleaned
            instance?.updateWakeName(cleaned)
        }

        private fun hasRecordAudioPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
