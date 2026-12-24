package com.skydive.mobile.system

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.SttBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pluggable speech-to-text boundary supporting Cloud Voice AI, Groq Whisper,
 * and on-device Android SpeechRecognizer without touching callers.
 */
interface VoiceInputEngine {
    val isListening: Boolean
    val micRmsFlow: StateFlow<Float>
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun finishListeningAndTranscribe() {
        stopListening()
    }
    fun stopListening()
    fun release()
}

/**
 * Speakerphone vs. headphone duplex coordination for TTS and STT.
 */
interface AudioCoordinator {
    val isSpeakerHalfDuplex: Boolean
    val micRmsFlow: StateFlow<Float>
    fun isHeadsetConnected(): Boolean
    fun speak(text: String, onDone: (() -> Unit)? = null)
    fun stopSpeaking()
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun finishListeningAndTranscribe()
    fun stopListening()
    fun release()
}

class AndroidSpeechRecognizerEngine(
    private val context: Context,
) : VoiceInputEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeningFlag = AtomicBoolean(false)
    private val listenGeneration = AtomicLong(0L)
    private val _micRmsFlow = MutableStateFlow(0f)
    private var recognizer: SpeechRecognizer? = null

    override val isListening: Boolean
        get() = listeningFlag.get()

    override val micRmsFlow: StateFlow<Float> = _micRmsFlow.asStateFlow()

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val generation = listenGeneration.incrementAndGet()
        runOnMain {
            if (listenGeneration.get() != generation) return@runOnMain

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                listeningFlag.set(false)
                _micRmsFlow.value = 0f
                onError("Speech recognition service unavailable on this device")
                return@runOnMain
            }

            val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context.applicationContext).also {
                recognizer = it
            }

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    if (listenGeneration.get() == generation && listeningFlag.get()) {
                        // Android SpeechRecognizer rmsdB typically spans -2..10 dB.
                        _micRmsFlow.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (listenGeneration.get() == generation) {
                        _micRmsFlow.value = 0f
                    }
                }

                override fun onError(error: Int) {
                    if (listenGeneration.get() != generation || !listeningFlag.compareAndSet(true, false)) {
                        return
                    }
                    _micRmsFlow.value = 0f
                    onError(describeError(error))
                }

                override fun onResults(results: Bundle?) {
                    if (listenGeneration.get() != generation || !listeningFlag.compareAndSet(true, false)) {
                        return
                    }
                    _micRmsFlow.value = 0f
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) {
                        onFinal(text)
                    } else {
                        onError("No speech detected")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (listenGeneration.get() != generation || !listeningFlag.get()) {
                        return
                    }
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        onPartial(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1_500L)
            }

            listeningFlag.set(true)
            runCatching {
                sr.startListening(intent)
            }.onFailure { err ->
                if (listenGeneration.get() == generation && listeningFlag.compareAndSet(true, false)) {
                    _micRmsFlow.value = 0f
                    onError(err.message ?: "Failed to start listening")
                }
            }
        }
    }

    override fun finishListeningAndTranscribe() {
        if (!listeningFlag.get()) return
        _micRmsFlow.value = 0f
        runOnMain {
            runCatching { recognizer?.stopListening() }
        }
    }

    override fun stopListening() {
        listenGeneration.incrementAndGet()
        listeningFlag.set(false)
        _micRmsFlow.value = 0f
        runOnMain {
            runCatching { recognizer?.cancel() }
        }
    }

    override fun release() {
        listenGeneration.incrementAndGet()
        listeningFlag.set(false)
        _micRmsFlow.value = 0f
        runOnMain {
            runCatching {
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
    }

    private fun describeError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — try speaking again"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        -> "Speech recognition network unavailable"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy"
        SpeechRecognizer.ERROR_CLIENT -> "Voice input cancelled"
        SpeechRecognizer.ERROR_SERVER -> "Speech recognition service error"
        else -> "Voice input error (code $error)"
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

/**
 * High-accuracy hybrid STT engine routing between:
 * - [SttBackend.AUTO_CLOUD_AUDIO]: MicRecorderVad + OpenCode Go multimodal audio STT (auto-fallback to device speech)
 * - [SttBackend.GROQ_WHISPER]: MicRecorderVad + Groq Whisper Large v3 Turbo (fallback to OpenCode Go / device)
 * - [SttBackend.DEVICE_OFFLINE]: Hardened Android SpeechRecognizer
 */
class HybridVoiceInputEngine(
    context: Context,
    private val configProvider: () -> CloudConfig,
    private val openCodeStt: AudioTranscriber = OpenCodeGoAudioSttEngine(configProvider),
    private val groqStt: AudioTranscriber = GroqWhisperSttEngine(configProvider),
    private val deviceEngine: AndroidSpeechRecognizerEngine = AndroidSpeechRecognizerEngine(
        context.applicationContext ?: context,
    ),
    private val appVocabularyProvider: () -> List<String> = { emptyList() },
    private val micRecorder: MicRecorderVad = MicRecorderVad(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : VoiceInputEngine {

    private enum class ActiveMode {
        NONE,
        CLOUD_MIC,
        DEVICE_SR,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeningFlag = AtomicBoolean(false)
    private val listenGeneration = AtomicLong(0L)
    private val _micRmsFlow = MutableStateFlow(0f)
    private val cloudPipelineMutex = Mutex()
    private val cloudJobLock = Any()

    @Volatile
    private var activeMode: ActiveMode = ActiveMode.NONE

    @Volatile
    private var activeCloudJob: Job? = null

    init {
        scope.launch {
            micRecorder.micRmsFlow.collect { rms ->
                if (activeMode == ActiveMode.CLOUD_MIC) {
                    _micRmsFlow.value = rms
                }
            }
        }
        scope.launch {
            deviceEngine.micRmsFlow.collect { rms ->
                if (activeMode == ActiveMode.DEVICE_SR) {
                    _micRmsFlow.value = rms
                }
            }
        }
    }

    override val isListening: Boolean
        get() = listeningFlag.get() || deviceEngine.isListening

    override val micRmsFlow: StateFlow<Float> = _micRmsFlow.asStateFlow()

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val generation = listenGeneration.incrementAndGet()
        val previousJob = detachAndCancelCloudPipeline()
        deviceEngine.stopListening()
        _micRmsFlow.value = 0f

        val config = configProvider()
        val backend = config.sttBackend

        when (backend) {
            SttBackend.DEVICE_OFFLINE -> {
                startDeviceEngineAfterCloudStop(generation, previousJob, onPartial, onFinal, onError)
            }

            SttBackend.GROQ_WHISPER -> {
                when {
                    config.groqApiKey.isNotBlank() -> {
                        val fallback = if (config.isConfigured) openCodeStt else null
                        startCloudPipeline(
                            generation = generation,
                            previousJob = previousJob,
                            primary = groqStt,
                            secondary = fallback,
                            allowDeviceFallbackOnNetworkError = false,
                            onPartial = onPartial,
                            onFinal = onFinal,
                            onError = onError,
                        )
                    }
                    config.isConfigured -> {
                        startCloudPipeline(
                            generation = generation,
                            previousJob = previousJob,
                            primary = openCodeStt,
                            secondary = null,
                            allowDeviceFallbackOnNetworkError = true,
                            onPartial = onPartial,
                            onFinal = onFinal,
                            onError = onError,
                        )
                    }
                    else -> {
                        startDeviceEngineAfterCloudStop(generation, previousJob, onPartial, onFinal, onError)
                    }
                }
            }

            SttBackend.AUTO_CLOUD_AUDIO -> {
                when {
                    config.isConfigured -> {
                        startCloudPipeline(
                            generation = generation,
                            previousJob = previousJob,
                            primary = openCodeStt,
                            secondary = null,
                            allowDeviceFallbackOnNetworkError = true,
                            onPartial = onPartial,
                            onFinal = onFinal,
                            onError = onError,
                        )
                    }
                    config.groqApiKey.isNotBlank() -> {
                        startCloudPipeline(
                            generation = generation,
                            previousJob = previousJob,
                            primary = groqStt,
                            secondary = null,
                            allowDeviceFallbackOnNetworkError = true,
                            onPartial = onPartial,
                            onFinal = onFinal,
                            onError = onError,
                        )
                    }
                    else -> {
                        startDeviceEngineAfterCloudStop(generation, previousJob, onPartial, onFinal, onError)
                    }
                }
            }
        }
    }

    override fun finishListeningAndTranscribe() {
        when (activeMode) {
            ActiveMode.CLOUD_MIC -> micRecorder.finishNow()
            ActiveMode.DEVICE_SR -> deviceEngine.finishListeningAndTranscribe()
            ActiveMode.NONE -> Unit
        }
    }

    override fun stopListening() {
        listenGeneration.incrementAndGet()
        listeningFlag.set(false)
        activeMode = ActiveMode.NONE
        _micRmsFlow.value = 0f
        detachAndCancelCloudPipeline()
        deviceEngine.stopListening()
    }

    override fun release() {
        stopListening()
        deviceEngine.release()
        runCatching { scope.cancel() }
    }

    private fun startCloudPipeline(
        generation: Long,
        previousJob: Job?,
        primary: AudioTranscriber,
        secondary: AudioTranscriber?,
        allowDeviceFallbackOnNetworkError: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        activeMode = ActiveMode.CLOUD_MIC
        listeningFlag.set(true)
        dispatchMain {
            if (listenGeneration.get() == generation) {
                onPartial(CAPTION_LISTENING)
            }
        }

        val job = scope.launch {
            if (previousJob != null) {
                micRecorder.cancel()
                runCatching { previousJob.cancelAndJoin() }
            }
            if (listenGeneration.get() != generation) return@launch

            cloudPipelineMutex.withLock {
                if (listenGeneration.get() != generation) return@withLock

                try {
                    val wavBytes = try {
                        micRecorder.recordUntilEndpoint(
                            onSpeechStarted = {
                                if (listenGeneration.get() == generation) {
                                    dispatchMain { onPartial(CAPTION_HEARING) }
                                }
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Microphone init failed — fall back cleanly to Android SpeechRecognizer.
                        if (listenGeneration.get() == generation) {
                            activeMode = ActiveMode.NONE
                            startDeviceEngine(generation, onPartial, onFinal, onError)
                        }
                        return@withLock
                    }

                    if (listenGeneration.get() != generation) return@withLock

                    if (wavBytes.isEmpty()) {
                        listeningFlag.set(false)
                        activeMode = ActiveMode.NONE
                        _micRmsFlow.value = 0f
                        dispatchMain { onError("No speech detected") }
                        return@withLock
                    }

                    dispatchMain {
                        if (listenGeneration.get() == generation) {
                            onPartial(CAPTION_TRANSCRIBING)
                        }
                    }

                    val vocab = runCatching { appVocabularyProvider() }.getOrDefault(emptyList())
                    var result = primary.transcribeWav(wavBytes, vocab)
                    val primaryErr = result.exceptionOrNull()
                    val isPrimaryAuthError = primaryErr is HttpStatusException &&
                        (primaryErr.statusCode == 401 || primaryErr.statusCode == 403)
                    if (result.isFailure && !isPrimaryAuthError && secondary != null && listenGeneration.get() == generation) {
                        result = secondary.transcribeWav(wavBytes, vocab)
                    }

                    if (listenGeneration.get() != generation) return@withLock

                    result.fold(
                        onSuccess = { transcript ->
                            listeningFlag.set(false)
                            activeMode = ActiveMode.NONE
                            _micRmsFlow.value = 0f
                            val cleaned = transcript.trim()
                            dispatchMain {
                                if (cleaned.isNotEmpty()) {
                                    onFinal(cleaned)
                                } else {
                                    onError("No speech detected")
                                }
                            }
                        },
                        onFailure = { err ->
                            when {
                                err is HttpStatusException && (err.statusCode == 401 || err.statusCode == 403) -> {
                                    listeningFlag.set(false)
                                    activeMode = ActiveMode.NONE
                                    _micRmsFlow.value = 0f
                                    dispatchMain { onError("Check API key in Settings") }
                                }
                                err is HttpStatusException -> {
                                    listeningFlag.set(false)
                                    activeMode = ActiveMode.NONE
                                    _micRmsFlow.value = 0f
                                    val msg = err.message?.takeIf { it.isNotBlank() }
                                        ?: "Voice service error (HTTP ${err.statusCode})"
                                    dispatchMain { onError(msg) }
                                }
                                allowDeviceFallbackOnNetworkError && err is IOException -> {
                                    activeMode = ActiveMode.NONE
                                    _micRmsFlow.value = 0f
                                    dispatchMain {
                                        if (listenGeneration.get() == generation) {
                                            onPartial("Offline — speak again")
                                        }
                                    }
                                    startDeviceEngine(generation, onPartial, onFinal, onError)
                                }
                                else -> {
                                    listeningFlag.set(false)
                                    activeMode = ActiveMode.NONE
                                    _micRmsFlow.value = 0f
                                    val msg = err.message?.takeIf { it.isNotBlank() }
                                        ?: "Could not transcribe voice command"
                                    dispatchMain { onError(msg) }
                                }
                            }
                        },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (listenGeneration.get() == generation) {
                        listeningFlag.set(false)
                        activeMode = ActiveMode.NONE
                        _micRmsFlow.value = 0f
                        dispatchMain { onError(t.message ?: "Voice transcription failed") }
                    }
                }
            }
        }
        synchronized(cloudJobLock) {
            if (listenGeneration.get() == generation) {
                activeCloudJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun startDeviceEngineAfterCloudStop(
        generation: Long,
        previousJob: Job?,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (previousJob == null || !previousJob.isActive) {
            startDeviceEngine(generation, onPartial, onFinal, onError)
            return
        }
        scope.launch {
            micRecorder.cancel()
            runCatching { previousJob.cancelAndJoin() }
            if (listenGeneration.get() == generation) {
                startDeviceEngine(generation, onPartial, onFinal, onError)
            }
        }
    }

    private fun startDeviceEngine(
        generation: Long,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (listenGeneration.get() != generation) return
        activeMode = ActiveMode.DEVICE_SR
        listeningFlag.set(true)
        deviceEngine.startListening(
            onPartial = { partial ->
                if (listenGeneration.get() == generation) {
                    onPartial(partial)
                }
            },
            onFinal = { finalText ->
                if (listenGeneration.get() == generation) {
                    listeningFlag.set(false)
                    activeMode = ActiveMode.NONE
                    _micRmsFlow.value = 0f
                    onFinal(finalText)
                }
            },
            onError = { err ->
                if (listenGeneration.get() == generation) {
                    listeningFlag.set(false)
                    activeMode = ActiveMode.NONE
                    _micRmsFlow.value = 0f
                    onError(err)
                }
            },
        )
    }

    private fun detachAndCancelCloudPipeline(): Job? {
        micRecorder.cancel()
        val prev = synchronized(cloudJobLock) {
            val current = activeCloudJob
            activeCloudJob = null
            current
        }
        prev?.cancel()
        return prev
    }

    private fun dispatchMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        const val CAPTION_LISTENING = "Listening..."
        const val CAPTION_HEARING = "Hearing you..."
        const val CAPTION_TRANSCRIBING = "Transcribing..."
    }
}

class VoiceCoordinator(
    context: Context,
    private val voiceInputEngine: VoiceInputEngine = AndroidSpeechRecognizerEngine(
        context.applicationContext ?: context,
    ),
) : AudioCoordinator {

    private val appContext = context.applicationContext ?: context
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val ttsReady = AtomicBoolean(false)
    private val speaking = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val listenSessionId = AtomicLong(0L)
    private val ttsLock = Any()
    private val audioFocusLock = Any()

    @Volatile
    private var pendingUtterance: Pair<String, (() -> Unit)?>? = null

    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    private var activeDoneCallback: (() -> Unit)? = null

    private var activeAudioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { _ -> }

    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (released.get()) return@TextToSpeech
            if (status == TextToSpeech.SUCCESS) {
                runCatching { tts?.language = Locale.getDefault() }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        synchronized(ttsLock) {
                            if (utteranceId != null && utteranceId == activeUtteranceId) {
                                speaking.set(true)
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        onTtsFinished(utteranceId)
                    }

                    @Deprecated("Deprecated in API 21")
                    override fun onError(utteranceId: String?) {
                        onTtsFinished(utteranceId)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        onTtsFinished(utteranceId)
                    }
                })
                ttsReady.set(true)
                val queued = synchronized(ttsLock) {
                    val pending = pendingUtterance
                    pendingUtterance = null
                    pending
                }
                if (queued != null) {
                    speak(queued.first, queued.second)
                }
            }
        }
    }

    override val isSpeakerHalfDuplex: Boolean
        get() = !isHeadsetConnected()

    override val micRmsFlow: StateFlow<Float>
        get() = voiceInputEngine.micRmsFlow

    override fun isHeadsetConnected(): Boolean {
        val manager = audioManager ?: return false
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { device -> isPrivateHeadsetType(device.type) }
    }

    override fun speak(text: String, onDone: (() -> Unit)?) {
        if (released.get()) return
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            onDone?.invoke()
            return
        }

        // Speakerphone half-duplex echo guard: mute STT while TTS speaks.
        if (isSpeakerHalfDuplex && voiceInputEngine.isListening) {
            listenSessionId.incrementAndGet()
            voiceInputEngine.stopListening()
            abandonVoiceAudioFocus()
        }

        if (!ttsReady.get()) {
            synchronized(ttsLock) {
                pendingUtterance = cleaned to onDone
            }
            return
        }

        val utteranceId = "skydive-${UUID.randomUUID()}"
        synchronized(ttsLock) {
            activeUtteranceId = utteranceId
            activeDoneCallback = onDone
            speaking.set(true)
        }
        val result = runCatching {
            tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrNull()

        if (result != TextToSpeech.SUCCESS) {
            onTtsFinished(utteranceId)
        }
    }

    override fun stopSpeaking() {
        synchronized(ttsLock) {
            pendingUtterance = null
            activeUtteranceId = null
            speaking.set(false)
            activeDoneCallback = null
        }
        runCatching { tts?.stop() }
    }

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (released.get()) return

        // User explicitly invoked listening: stop any active TTS immediately so UI never stalls.
        stopSpeaking()
        val sessionId = listenSessionId.incrementAndGet()
        requestVoiceAudioFocus()
        startEngineWithBargeIn(sessionId, onPartial, onFinal, onError)
    }

    override fun finishListeningAndTranscribe() {
        voiceInputEngine.finishListeningAndTranscribe()
    }

    override fun stopListening() {
        listenSessionId.incrementAndGet()
        voiceInputEngine.stopListening()
        abandonVoiceAudioFocus()
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        listenSessionId.incrementAndGet()
        synchronized(ttsLock) {
            pendingUtterance = null
            activeUtteranceId = null
            activeDoneCallback = null
            speaking.set(false)
        }
        voiceInputEngine.release()
        abandonVoiceAudioFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    private fun startEngineWithBargeIn(
        sessionId: Long,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        voiceInputEngine.startListening(
            onPartial = { partial ->
                // On headphones, full-duplex barge-in stops TTS immediately once user speech begins.
                val isStatusCaption = partial == HybridVoiceInputEngine.CAPTION_LISTENING ||
                    partial == HybridVoiceInputEngine.CAPTION_TRANSCRIBING
                if (!isStatusCaption && !isSpeakerHalfDuplex && speaking.get()) {
                    stopSpeaking()
                }
                onPartial(partial)
            },
            onFinal = { finalText ->
                if (listenSessionId.get() == sessionId) {
                    abandonVoiceAudioFocus()
                }
                if (!isSpeakerHalfDuplex && speaking.get()) {
                    stopSpeaking()
                }
                onFinal(finalText)
            },
            onError = { err ->
                if (listenSessionId.get() == sessionId) {
                    abandonVoiceAudioFocus()
                }
                onError(err)
            },
        )
    }

    private fun requestVoiceAudioFocus() {
        val manager = audioManager ?: return
        synchronized(audioFocusLock) {
            if (hasAudioFocus) return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(audioFocusChangeListener)
                        .build()
                    if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        activeAudioFocusRequest = request
                        hasAudioFocus = true
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val result = manager.requestAudioFocus(
                        audioFocusChangeListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                    )
                    if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        hasAudioFocus = true
                    }
                }
            }
        }
    }

    private fun abandonVoiceAudioFocus() {
        val manager = audioManager ?: return
        synchronized(audioFocusLock) {
            if (!hasAudioFocus && activeAudioFocusRequest == null) return
            val request = activeAudioFocusRequest
            activeAudioFocusRequest = null
            hasAudioFocus = false
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request != null) {
                    manager.abandonAudioFocusRequest(request)
                } else {
                    @Suppress("DEPRECATION")
                    manager.abandonAudioFocus(audioFocusChangeListener)
                }
            }
        }
    }

    private fun onTtsFinished(utteranceId: String?) {
        val callback: (() -> Unit)?
        synchronized(ttsLock) {
            if (utteranceId == null || utteranceId != activeUtteranceId) {
                return
            }
            activeUtteranceId = null
            speaking.set(false)
            callback = activeDoneCallback
            activeDoneCallback = null
        }

        mainHandler.post {
            callback?.invoke()
        }
    }

    private fun isPrivateHeadsetType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return true
        }
        return false
    }
}
