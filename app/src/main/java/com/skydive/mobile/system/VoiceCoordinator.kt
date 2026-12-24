package com.skydive.mobile.system

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pluggable speech-to-text boundary so Android SpeechRecognizer can be swapped
 * for an offline engine (e.g. Sherpa-ONNX) without touching callers.
 */
interface VoiceInputEngine {
    val isListening: Boolean
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun stopListening()
    fun release()
}

/**
 * Speakerphone vs. headphone duplex coordination for TTS and STT.
 */
interface AudioCoordinator {
    val isSpeakerHalfDuplex: Boolean
    fun isHeadsetConnected(): Boolean
    fun speak(text: String, onDone: (() -> Unit)? = null)
    fun stopSpeaking()
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun stopListening()
    fun release()
}

class AndroidSpeechRecognizerEngine(
    private val context: Context,
) : VoiceInputEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeningFlag = AtomicBoolean(false)
    private var recognizer: SpeechRecognizer? = null

    override val isListening: Boolean
        get() = listeningFlag.get()

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        runOnMain {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                listeningFlag.set(false)
                onError("Speech recognition service unavailable on this device")
                return@runOnMain
            }

            val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context.applicationContext).also {
                recognizer = it
            }

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    listeningFlag.set(false)
                }

                override fun onError(error: Int) {
                    listeningFlag.set(false)
                    onError("SpeechRecognizer error ($error)")
                }

                override fun onResults(results: Bundle?) {
                    listeningFlag.set(false)
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) {
                        onFinal(text)
                    } else {
                        onError("No speech recognized")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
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
            }

            listeningFlag.set(true)
            runCatching {
                sr.startListening(intent)
            }.onFailure { err ->
                listeningFlag.set(false)
                onError(err.message ?: "Failed to start listening")
            }
        }
    }

    override fun stopListening() {
        runOnMain {
            listeningFlag.set(false)
            runCatching { recognizer?.stopListening() }
        }
    }

    override fun release() {
        runOnMain {
            listeningFlag.set(false)
            runCatching {
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

class VoiceCoordinator(
    context: Context,
    private val voiceInputEngine: VoiceInputEngine = AndroidSpeechRecognizerEngine(context.applicationContext ?: context),
) : AudioCoordinator {

    private data class PendingListenRequest(
        val onPartial: (String) -> Unit,
        val onFinal: (String) -> Unit,
        val onError: (String) -> Unit,
    )

    private val appContext = context.applicationContext ?: context
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val ttsReady = AtomicBoolean(false)
    private val speaking = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    private var pendingUtterance: Pair<String, (() -> Unit)?>? = null

    @Volatile
    private var activeDoneCallback: (() -> Unit)? = null

    @Volatile
    private var deferredListen: PendingListenRequest? = null

    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (released.get()) return@TextToSpeech
            if (status == TextToSpeech.SUCCESS) {
                runCatching { tts?.language = Locale.getDefault() }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        speaking.set(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        onTtsFinished()
                    }

                    @Deprecated("Deprecated in API 21")
                    override fun onError(utteranceId: String?) {
                        onTtsFinished()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        onTtsFinished()
                    }
                })
                ttsReady.set(true)
                val queued = pendingUtterance
                pendingUtterance = null
                if (queued != null) {
                    speak(queued.first, queued.second)
                }
            }
        }
    }

    override val isSpeakerHalfDuplex: Boolean
        get() = !isHeadsetConnected()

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
            voiceInputEngine.stopListening()
        }

        if (!ttsReady.get()) {
            pendingUtterance = cleaned to onDone
            return
        }

        activeDoneCallback = onDone
        speaking.set(true)
        val utteranceId = "skydive-${UUID.randomUUID()}"
        val result = runCatching {
            tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrNull()

        if (result != TextToSpeech.SUCCESS) {
            onTtsFinished()
        }
    }

    override fun stopSpeaking() {
        pendingUtterance = null
        speaking.set(false)
        activeDoneCallback = null
        runCatching { tts?.stop() }
    }

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (released.get()) return

        // On speakerphone, defer STT until active TTS completes to avoid self-echo.
        if (isSpeakerHalfDuplex && speaking.get()) {
            deferredListen = PendingListenRequest(onPartial, onFinal, onError)
            return
        }

        deferredListen = null
        startEngineWithBargeIn(onPartial, onFinal, onError)
    }

    override fun stopListening() {
        deferredListen = null
        voiceInputEngine.stopListening()
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        deferredListen = null
        pendingUtterance = null
        activeDoneCallback = null
        speaking.set(false)
        voiceInputEngine.release()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    private fun startEngineWithBargeIn(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        voiceInputEngine.startListening(
            onPartial = { partial ->
                // On headphones, full-duplex barge-in stops TTS immediately on user speech.
                if (!isSpeakerHalfDuplex && speaking.get()) {
                    stopSpeaking()
                }
                onPartial(partial)
            },
            onFinal = { finalText ->
                if (!isSpeakerHalfDuplex && speaking.get()) {
                    stopSpeaking()
                }
                onFinal(finalText)
            },
            onError = onError,
        )
    }

    private fun onTtsFinished() {
        speaking.set(false)
        val callback = activeDoneCallback
        activeDoneCallback = null
        val resumeListen = deferredListen
        deferredListen = null

        mainHandler.post {
            callback?.invoke()
            if (!released.get() && resumeListen != null) {
                startEngineWithBargeIn(
                    resumeListen.onPartial,
                    resumeListen.onFinal,
                    resumeListen.onError,
                )
            }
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
