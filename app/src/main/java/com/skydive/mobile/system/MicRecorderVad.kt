package com.skydive.mobile.system

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin PCM-16 to RIFF/WAVE encoder (zero Android framework imports).
 */
object WavEncoder {
    private const val HEADER_SIZE = 44
    private const val BITS_PER_SAMPLE = 16
    private const val NUM_CHANNELS = 1

    fun pcm16ToWav(pcmBytes: ByteArray, sampleRate: Int = 16_000): ByteArray {
        val dataSize = pcmBytes.size
        val chunkSize = 36 + dataSize
        val byteRate = sampleRate * NUM_CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = NUM_CHANNELS * (BITS_PER_SAMPLE / 8)

        val out = ByteArray(HEADER_SIZE + dataSize)
        // "RIFF"
        out[0] = 'R'.code.toByte()
        out[1] = 'I'.code.toByte()
        out[2] = 'F'.code.toByte()
        out[3] = 'F'.code.toByte()
        writeIntLE(out, 4, chunkSize)
        // "WAVE"
        out[8] = 'W'.code.toByte()
        out[9] = 'A'.code.toByte()
        out[10] = 'V'.code.toByte()
        out[11] = 'E'.code.toByte()
        // "fmt "
        out[12] = 'f'.code.toByte()
        out[13] = 'm'.code.toByte()
        out[14] = 't'.code.toByte()
        out[15] = ' '.code.toByte()
        writeIntLE(out, 16, 16) // PCM subchunk1 size
        writeShortLE(out, 20, 1) // AudioFormat = 1 (PCM)
        writeShortLE(out, 22, NUM_CHANNELS)
        writeIntLE(out, 24, sampleRate)
        writeIntLE(out, 28, byteRate)
        writeShortLE(out, 32, blockAlign)
        writeShortLE(out, 34, BITS_PER_SAMPLE)
        // "data"
        out[36] = 'd'.code.toByte()
        out[37] = 'a'.code.toByte()
        out[38] = 't'.code.toByte()
        out[39] = 'a'.code.toByte()
        writeIntLE(out, 40, dataSize)

        if (dataSize > 0) {
            System.arraycopy(pcmBytes, 0, out, HEADER_SIZE, dataSize)
        }
        return out
    }

    private fun writeIntLE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}

/**
 * 16kHz mono PCM-16 microphone recorder with adaptive noise-floor VAD, 350ms pre-roll buffer,
 * optional hardware AEC/NS, and live ~30fps normalized RMS amplitude stream.
 */
class MicRecorderVad {

    private val _micRmsFlow = MutableStateFlow(0f)
    val micRmsFlow: StateFlow<Float> = _micRmsFlow.asStateFlow()

    private val recording = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val finishRequested = AtomicBoolean(false)
    private val recordLock = Any()
    private val recordMutex = Mutex()

    @Volatile
    private var activeRecorder: AudioRecord? = null

    val isRecording: Boolean
        get() = recording.get()

    /**
     * Immediately ends recording and returns captured speech WAV bytes for transcription.
     */
    fun finishNow() {
        finishRequested.set(true)
        synchronized(recordLock) {
            runCatching { activeRecorder?.stop() }
        }
    }

    /**
     * Immediately aborts recording and discards all buffered audio.
     */
    fun cancel() {
        cancelled.set(true)
        finishRequested.set(false)
        synchronized(recordLock) {
            runCatching { activeRecorder?.stop() }
        }
        _micRmsFlow.value = 0f
    }

    /**
     * Records 16kHz mono PCM until speech ends (post-speech silence), [maxDurationMs] elapses,
     * [noSpeechTimeoutMs] elapses with no speech, [finishNow] is called, or [cancel] is called.
     *
     * Returns WAV bytes (44-byte RIFF/WAVE header + PCM payload), or an empty [ByteArray] if
     * cancelled or no speech was detected.
     */
    suspend fun recordUntilEndpoint(
        maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
        noSpeechTimeoutMs: Long = DEFAULT_NO_SPEECH_TIMEOUT_MS,
        silenceEndpointMs: Long = DEFAULT_SILENCE_ENDPOINT_MS,
        onSpeechStarted: (() -> Unit)? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        recordMutex.withLock {
            if (!currentCoroutineContext().isActive) {
                return@withLock ByteArray(0)
            }

            recording.set(true)
            cancelled.set(false)
            finishRequested.set(false)
            _micRmsFlow.value = 0f

            var audioRecord: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null

            try {
                audioRecord = createAudioRecord()
                    ?: throw IllegalStateException("Unable to initialize microphone AudioRecord")

                synchronized(recordLock) {
                    activeRecorder = audioRecord
                }

                val sessionId = audioRecord.audioSessionId
                if (runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)) {
                    aec = runCatching {
                        AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
                    ns = runCatching {
                        NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }

                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord failed to enter recording state")
                }

                val frameBuffer = ByteArray(FRAME_BYTES)
                val preRollFrames = ArrayDeque<ByteArray>(PRE_ROLL_FRAME_COUNT + 1)
                val capturedPcm = ByteArrayOutputStream(SAMPLE_RATE * 2 * 4)

                val startedAtMs = SystemClock.elapsedRealtime()
                var noiseSum = 0.0
                var noiseFrames = 0
                var noiseFloor = INITIAL_NOISE_FLOOR
                var speechFramesConsecutive = 0
                var speechStarted = false
                var lastSpeechAtMs = startedAtMs
                var anyPreRollEnergy = false
                var consecutiveZeroReads = 0

                while (currentCoroutineContext().isActive && !cancelled.get()) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsedMs = nowMs - startedAtMs
                    if (elapsedMs >= maxDurationMs) {
                        break
                    }
                    if (finishRequested.get()) {
                        break
                    }
                    if (!speechStarted && elapsedMs >= noSpeechTimeoutMs) {
                        break
                    }

                    val bytesRead = runCatching {
                        audioRecord.read(frameBuffer, 0, frameBuffer.size)
                    }.getOrDefault(AudioRecord.ERROR_INVALID_OPERATION)

                    if (bytesRead < 0) {
                        break
                    }
                    if (bytesRead == 0) {
                        if (cancelled.get() || finishRequested.get()) break
                        consecutiveZeroReads++
                        if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                            break
                        }
                        delay(ZERO_READ_BACKOFF_MS)
                        continue
                    }
                    consecutiveZeroReads = 0

                    // Ensure even byte count for 16-bit PCM samples.
                    val validBytes = bytesRead and 1.inv()
                    if (validBytes <= 0) continue

                    val rawRms = computeNormalizedRms(frameBuffer, validBytes)
                    // Visual RMS for smooth 30fps orb reactivity (clamped 0..1).
                    _micRmsFlow.value = (rawRms * VISUAL_RMS_GAIN).coerceIn(0f, 1f)

                    val frameCopy = frameBuffer.copyOf(validBytes)
                    val frameNowMs = SystemClock.elapsedRealtime()
                    val frameElapsedMs = frameNowMs - startedAtMs

                    if (!speechStarted) {
                        preRollFrames.addLast(frameCopy)
                        while (preRollFrames.size > PRE_ROLL_FRAME_COUNT) {
                            preRollFrames.removeFirst()
                        }
                        if (rawRms >= MIN_PRE_ROLL_ENERGY) {
                            anyPreRollEnergy = true
                        }

                        if (frameElapsedMs < CALIBRATION_WINDOW_MS) {
                            if (rawRms >= FAST_SPEECH_RMS_THRESHOLD) {
                                speechFramesConsecutive++
                                if (speechFramesConsecutive >= SPEECH_START_FRAMES) {
                                    speechStarted = true
                                    lastSpeechAtMs = frameNowMs
                                    for (pre in preRollFrames) {
                                        capturedPcm.write(pre)
                                    }
                                    preRollFrames.clear()
                                    runCatching { onSpeechStarted?.invoke() }
                                }
                                continue
                            }
                            speechFramesConsecutive = 0
                            noiseSum += rawRms.toDouble()
                            noiseFrames++
                            if (noiseFrames > 0) {
                                noiseFloor = (noiseSum / noiseFrames).toFloat()
                                    .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
                            }
                            continue
                        }

                        val startThreshold = max(noiseFloor * SPEECH_START_MULTIPLIER, MIN_SPEECH_THRESHOLD)
                        if (rawRms > startThreshold) {
                            speechFramesConsecutive++
                            if (speechFramesConsecutive >= SPEECH_START_FRAMES) {
                                speechStarted = true
                                lastSpeechAtMs = frameNowMs
                                for (pre in preRollFrames) {
                                    capturedPcm.write(pre)
                                }
                                preRollFrames.clear()
                                runCatching { onSpeechStarted?.invoke() }
                            }
                        } else {
                            speechFramesConsecutive = 0
                            // Gently track slow ambient floor drift while silent.
                            noiseFloor = (noiseFloor * 0.92f + rawRms * 0.08f)
                                .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
                        }
                    } else {
                        capturedPcm.write(frameCopy)
                        // Slight hysteresis keeps natural word pauses from cutting speech early.
                        val continueThreshold = max(noiseFloor * SPEECH_CONTINUE_MULTIPLIER, MIN_CONTINUE_THRESHOLD)
                        if (rawRms > continueThreshold) {
                            lastSpeechAtMs = frameNowMs
                        } else if ((frameNowMs - lastSpeechAtMs) >= silenceEndpointMs) {
                            break
                        }
                    }
                }

                if (cancelled.get() || !currentCoroutineContext().isActive) {
                    return@withLock ByteArray(0)
                }

                // If user tapped "send now" just as they finished a short phrase before 3 frames triggered,
                // flush pre-roll if there was meaningful energy.
                if (!speechStarted && finishRequested.get() && anyPreRollEnergy && preRollFrames.isNotEmpty()) {
                    for (pre in preRollFrames) {
                        capturedPcm.write(pre)
                    }
                    speechStarted = true
                }

                if (!speechStarted || capturedPcm.size() < MIN_VALID_PCM_BYTES) {
                    return@withLock ByteArray(0)
                }

                WavEncoder.pcm16ToWav(capturedPcm.toByteArray(), SAMPLE_RATE)
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _micRmsFlow.value = 0f
                synchronized(recordLock) {
                    if (activeRecorder === audioRecord) {
                        activeRecorder = null
                    }
                    runCatching {
                        if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            audioRecord.stop()
                        }
                    }
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { audioRecord?.release() }
                }
                recording.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = max(if (minBuf > 0) minBuf * 2 else FRAME_BYTES * 4, FRAME_BYTES * 6)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            }.getOrNull()

            if (candidate != null) {
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate
                }
                runCatching { candidate.release() }
            }
        }
        return null
    }

    private fun computeNormalizedRms(pcmBytes: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        return sqrt(sumSq / sampleCount.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FRAME_MS = 33
        private const val FRAME_SAMPLES = (SAMPLE_RATE * FRAME_MS) / 1_000 // 528 samples (~33ms)
        private const val FRAME_BYTES = FRAME_SAMPLES * 2 // 1056 bytes
        private const val PRE_ROLL_MS = 350
        private const val PRE_ROLL_FRAME_COUNT = (PRE_ROLL_MS + FRAME_MS - 1) / FRAME_MS // ~11 frames
        private const val CALIBRATION_WINDOW_MS = 200L

        private const val SPEECH_START_MULTIPLIER = 2.4f
        private const val MIN_SPEECH_THRESHOLD = 0.025f
        private const val SPEECH_CONTINUE_MULTIPLIER = 1.85f
        private const val MIN_CONTINUE_THRESHOLD = 0.018f
        private const val SPEECH_START_FRAMES = 3

        private const val INITIAL_NOISE_FLOOR = 0.008f
        private const val MIN_NOISE_FLOOR = 0.002f
        private const val MAX_NOISE_FLOOR = 0.025f
        private const val FAST_SPEECH_RMS_THRESHOLD = 0.055f
        private const val MIN_PRE_ROLL_ENERGY = 0.018f
        private const val VISUAL_RMS_GAIN = 4.0f
        private const val MIN_VALID_PCM_BYTES = SAMPLE_RATE * 2 / 5 // >= 200ms audio
        private const val MAX_CONSECUTIVE_ZERO_READS = 50
        private const val ZERO_READ_BACKOFF_MS = 10L

        const val DEFAULT_MAX_DURATION_MS = 15_000L
        const val DEFAULT_NO_SPEECH_TIMEOUT_MS = 6_000L
        const val DEFAULT_SILENCE_ENDPOINT_MS = 1_100L
    }
}
