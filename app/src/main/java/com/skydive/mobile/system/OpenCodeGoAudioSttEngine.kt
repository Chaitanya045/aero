package com.skydive.mobile.system

import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.OpenCodeGoModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Non-IO HTTP status error so callers can distinguish auth/server errors (401/403/5xx)
 * from genuine offline network IOException failures.
 */
class HttpStatusException(
    val statusCode: Int,
    message: String,
) : Exception(message)

/**
 * Cloud audio-to-text transcription boundary for WAV voice commands.
 */
interface AudioTranscriber {
    suspend fun transcribeWav(
        wavBytes: ByteArray,
        appVocabulary: List<String> = emptyList(),
    ): Result<String>
}

/**
 * OpenCode Go multimodal audio transcription engine using OpenAI-compatible `input_audio` WAV payloads.
 * Pure Kotlin + OkHttp + kotlinx.serialization (zero Android framework imports).
 */
class OpenCodeGoAudioSttEngine(
    private val configProvider: () -> CloudConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    val sessionId: String = "ses_${UUID.randomUUID().toString().replace("-", "").take(16)}",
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

        val config = configProvider()
        if (!config.isConfigured) {
            return@withContext Result.failure(
                IllegalStateException("OpenCode Go API key is not configured"),
            )
        }

        val audioBase64 = Base64.getEncoder().encodeToString(wavBytes)
        val systemPrompt = buildSystemPrompt(appVocabulary)

        val primaryAttempt = executeTranscriptionAttempt(
            config = config,
            modelId = OpenCodeGoModels.AUDIO_STT_MODEL,
            systemPrompt = systemPrompt,
            audioBase64 = audioBase64,
        )

        when (primaryAttempt) {
            is AttemptOutcome.Transcribed -> Result.success(primaryAttempt.text)
            is AttemptOutcome.NoSpeech -> Result.success("")
            is AttemptOutcome.NonRetryableError -> Result.failure(primaryAttempt.error)
            is AttemptOutcome.RetryableError -> {
                val fallbackAttempt = executeTranscriptionAttempt(
                    config = config,
                    modelId = OpenCodeGoModels.AUDIO_STT_FALLBACK_MODEL,
                    systemPrompt = systemPrompt,
                    audioBase64 = audioBase64,
                )
                when (fallbackAttempt) {
                    is AttemptOutcome.Transcribed -> Result.success(fallbackAttempt.text)
                    is AttemptOutcome.NoSpeech -> Result.success("")
                    is AttemptOutcome.NonRetryableError -> Result.failure(fallbackAttempt.error)
                    is AttemptOutcome.RetryableError -> Result.failure(fallbackAttempt.error)
                }
            }
        }
    }

    private suspend fun executeTranscriptionAttempt(
        config: CloudConfig,
        modelId: String,
        systemPrompt: String,
        audioBase64: String,
    ): AttemptOutcome {
        val payload = buildJsonObject {
            put("model", modelId)
            put("temperature", 0.0)
            put("max_tokens", MAX_TOKENS)
            if (supportsReasoningEffort(modelId)) {
                put("reasoning_effort", "low")
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", "Transcribe this Android voice command.")
                        }
                        addJsonObject {
                            put("type", "input_audio")
                            putJsonObject("input_audio") {
                                put("data", audioBase64)
                                put("format", "wav")
                            }
                        }
                    }
                }
            }
        }

        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val requestId = "req_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .header("x-opencode-session", sessionId)
            .header("x-opencode-request", requestId)
            .header("User-Agent", "opencode/1.0")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            val response = httpClient.newCall(request).awaitResponseData()
            if (!response.isSuccessful) {
                val httpErr = HttpStatusException(
                    statusCode = response.code,
                    message = "STT HTTP ${response.code}: ${response.bodyText.take(200)}",
                )
                return if (response.code == 401 || response.code == 403) {
                    AttemptOutcome.NonRetryableError(httpErr)
                } else {
                    AttemptOutcome.RetryableError(httpErr)
                }
            }
            parseTranscriptResponse(response.bodyText)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            AttemptOutcome.RetryableError(ex)
        }
    }

    private fun parseTranscriptResponse(bodyText: String): AttemptOutcome {
        val root = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
            ?: return AttemptOutcome.RetryableError(IOException("Invalid STT JSON response"))

        val message = (root["choices"] as? JsonArray)
            ?.firstOrNull()
            ?.let { it as? JsonObject }
            ?.get("message")
            ?.let { it as? JsonObject }
            ?: return AttemptOutcome.RetryableError(IOException("Empty STT choices"))

        val contentEl = message["content"]
        val rawText = when (contentEl) {
            is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
            is JsonArray -> contentEl.mapNotNull { part ->
                ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
            }.joinToString(" ")
            else -> ""
        }

        val cleaned = normalizeTranscript(rawText)
        if (cleaned.isEmpty()) {
            return AttemptOutcome.RetryableError(IOException("Blank STT response content"))
        }
        val strippedUpper = cleaned.trimEnd('.', '!', '?').uppercase(Locale.US)
        if (strippedUpper == "NONE") {
            return AttemptOutcome.NoSpeech
        }
        return AttemptOutcome.Transcribed(cleaned)
    }

    private fun supportsReasoningEffort(modelId: String): Boolean {
        val spec = OpenCodeGoModels.specFor(modelId)
        if (spec != null) {
            return !spec.reasoningEffort.isNullOrBlank()
        }
        return modelId == OpenCodeGoModels.AUDIO_STT_FALLBACK_MODEL
    }

    private fun buildSystemPrompt(appVocabulary: List<String>): String {
        val vocab = appVocabulary
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_VOCAB_APPS)
            .joinToString(", ")
            .ifEmpty { "Settings, YouTube, Maps, Chrome, Messages, Phone" }

        return "Transcribe the user's Android voice command verbatim in English. " +
            "Preserve multi-step instructions ('and', 'then'). " +
            "Use these installed app names to fix spelling if heard: $vocab. " +
            "Output ONLY the spoken command text with no quotes or explanation. " +
            "If there is only silence or noise, output NONE."
    }

    private fun normalizeTranscript(raw: String): String {
        var text = raw.trim()
        // Strip matching wrapping quotes/backticks and trailing sentence punctuation.
        while (text.isNotEmpty()) {
            val before = text
            if (text.length >= 2 &&
                ((text.startsWith('"') && text.endsWith('"')) ||
                    (text.startsWith('\'') && text.endsWith('\'')) ||
                    (text.startsWith('`') && text.endsWith('`')))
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

    private sealed interface AttemptOutcome {
        data class Transcribed(val text: String) : AttemptOutcome
        data object NoSpeech : AttemptOutcome
        data class RetryableError(val error: Exception) : AttemptOutcome
        data class NonRetryableError(val error: Exception) : AttemptOutcome
    }

    private data class HttpResponseData(
        val code: Int,
        val isSuccessful: Boolean,
        val bodyText: String,
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val TRAILING_SENTENCE_PUNCTUATION = Regex("[.!?]+$")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val MAX_TOKENS = 512
        private const val MAX_VOCAB_APPS = 25

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
