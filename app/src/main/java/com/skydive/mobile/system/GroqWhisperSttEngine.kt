package com.skydive.mobile.system

import com.skydive.mobile.core.model.CloudConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Optional ultra-fast (~300ms) Groq Whisper Large v3 Turbo transcription engine.
 * Pure Kotlin + OkHttp + kotlinx.serialization (zero Android framework imports).
 */
class GroqWhisperSttEngine(
    private val configProvider: () -> CloudConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val endpointUrl: String = DEFAULT_ENDPOINT_URL,
) : AudioTranscriber {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override suspend fun transcribeWav(
        wavBytes: ByteArray,
        appVocabulary: List<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        if (wavBytes.isEmpty()) {
            return@withContext Result.success("")
        }

        val apiKey = configProvider().groqApiKey.trim()
        if (apiKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Groq API key is not configured"),
            )
        }

        val vocabPrompt = appVocabulary
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_VOCAB_APPS)
            .joinToString(", ")

        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "command.wav",
                wavBytes.toRequestBody(WAV_MEDIA_TYPE),
            )
            .addFormDataPart("model", MODEL_ID)
            .addFormDataPart("language", "en")
            .addFormDataPart("response_format", "json")
            .addFormDataPart("temperature", "0")

        if (vocabPrompt.isNotEmpty()) {
            bodyBuilder.addFormDataPart("prompt", "Android voice command. Installed apps: $vocabPrompt")
        }

        val request = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer $apiKey")
            .post(bodyBuilder.build())
            .build()

        try {
            val response = httpClient.newCall(request).awaitResponseData()
            if (!response.isSuccessful) {
                throw HttpStatusException(
                    statusCode = response.code,
                    message = "Groq Whisper HTTP ${response.code}: ${response.bodyText.take(200)}",
                )
            }
            val root = json.parseToJsonElement(response.bodyText) as? JsonObject
                ?: throw IOException("Invalid Groq Whisper JSON response")
            val raw = (root["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val cleaned = cleanTranscript(raw)
            Result.success(cleaned)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }

    private fun cleanTranscript(raw: String): String {
        var text = raw.trim()
        while (text.isNotEmpty()) {
            val before = text
            if (text.length >= 2 &&
                ((text.startsWith('"') && text.endsWith('"')) ||
                    (text.startsWith('\'') && text.endsWith('\'')))
            ) {
                text = text.substring(1, text.length - 1).trim()
            }
            text = text.replace(TRAILING_SENTENCE_PUNCTUATION, "").trim()
            if (text == before) break
        }
        return text.replace(WHITESPACE_REGEX, " ").trim()
    }

    private suspend fun Call.awaitResponseData(): HttpResponseData = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { cancel() }
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    try {
                        val bodyText = res.body?.string().orEmpty()
                        if (cont.isActive) {
                            cont.resume(
                                HttpResponseData(
                                    code = res.code,
                                    isSuccessful = res.isSuccessful,
                                    bodyText = bodyText,
                                ),
                            )
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWithException(t)
                        }
                    }
                }
            }
        })
    }

    private data class HttpResponseData(
        val code: Int,
        val isSuccessful: Boolean,
        val bodyText: String,
    )

    companion object {
        const val DEFAULT_ENDPOINT_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val MODEL_ID = "whisper-large-v3-turbo"
        private const val MAX_VOCAB_APPS = 25
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private val TRAILING_SENTENCE_PUNCTUATION = Regex("[.!?]+$")
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
