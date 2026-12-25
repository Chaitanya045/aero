package com.skydive.mobile.system

import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class VoiceAndSomTest {

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun wavEncoderProducesValid44ByteRiffWaveHeaderAndExactPayload() {
        val sampleCount = 320 // 20ms at 16kHz
        val pcm = ByteArray(sampleCount * 2) { idx -> (idx * 17 and 0xFF).toByte() }

        val wav = WavEncoder.pcm16ToWav(pcm, sampleRate = 16_000)

        assertEquals(44 + pcm.size, wav.size)
        val header = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, header.getInt(16)) // PCM chunk size
        assertEquals(1.toShort(), header.getShort(20)) // AudioFormat = PCM
        assertEquals(1.toShort(), header.getShort(22)) // Mono
        assertEquals(16_000, header.getInt(24)) // SampleRate
        assertEquals(32_000, header.getInt(28)) // ByteRate = 16000 * 1 * 2
        assertEquals(2.toShort(), header.getShort(32)) // BlockAlign
        assertEquals(16.toShort(), header.getShort(34)) // BitsPerSample
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(pcm.size, header.getInt(40))

        val payload = wav.copyOfRange(44, wav.size)
        assertArrayEquals(pcm, payload)
    }

    @Test
    fun wavEncoderHandlesEmptyPcmCleanly() {
        val wav = WavEncoder.pcm16ToWav(ByteArray(0), sampleRate = 16_000)
        assertEquals(44, wav.size)
        val header = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, header.getInt(4))
        assertEquals(0, header.getInt(40))
    }

    @Test
    fun openCodeGoAudioSttSendsInputAudioPayloadAndHeaders() = runBlocking {
        val responseBody = """
            {
              "id": "chatcmpl_stt_1",
              "model": "${OpenCodeGoModels.AUDIO_STT_MODEL}",
              "choices": [{
                "index": 0,
                "message": {
                  "role": "assistant",
                  "content": "\"Open YouTube and search for ambient focus music\""
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

        val engine = OpenCodeGoAudioSttEngine(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "test-stt-key",
                )
            },
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(64) { 1 })

        val result = engine.transcribeWav(
            wavBytes = wavBytes,
            appVocabulary = listOf("YouTube", "Spotify", "Google Maps"),
        )

        assertTrue(result.isSuccess)
        assertEquals("Open YouTube and search for ambient focus music", result.getOrThrow())

        val recorded = server.takeRequest()
        assertEquals("/zen/go/v1/chat/completions", recorded.path)
        assertEquals("Bearer test-stt-key", recorded.getHeader("Authorization"))
        assertEquals(engine.sessionId, recorded.getHeader("x-opencode-session"))
        assertTrue(recorded.getHeader("x-opencode-request").orEmpty().startsWith("req_"))
        assertEquals("opencode/1.0", recorded.getHeader("User-Agent"))

        val reqJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(OpenCodeGoModels.AUDIO_STT_MODEL, reqJson["model"]!!.jsonPrimitive.content)
        assertEquals(512, reqJson["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(0.0, reqJson["temperature"]!!.jsonPrimitive.double, 0.001)
        assertFalse(reqJson.containsKey("reasoning_effort"))

        val messages = reqJson["messages"]!!.jsonArray
        val sysPrompt = messages[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(sysPrompt.contains("YouTube"))
        assertTrue(sysPrompt.contains("Spotify"))

        val userParts = messages[1].jsonObject["content"]!!.jsonArray
        val audioPart = userParts.first { it.jsonObject["type"]?.jsonPrimitive?.content == "input_audio" }.jsonObject
        val inputAudio = audioPart["input_audio"]!!.jsonObject
        assertEquals("wav", inputAudio["format"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(wavBytes), inputAudio["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun openCodeGoAudioSttFallsBackToGeminiArgonOnPrimary500() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"upstream failed"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "${OpenCodeGoModels.AUDIO_STT_FALLBACK_MODEL}",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": "Open display settings"
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )

        val engine = OpenCodeGoAudioSttEngine(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "test-stt-key",
                )
            },
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(32) { 2 })

        val result = engine.transcribeWav(wavBytes, listOf("Settings"))

        assertTrue(result.isSuccess)
        assertEquals("Open display settings", result.getOrThrow())
        assertEquals(2, server.requestCount)

        val firstReq = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val secondReq = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(OpenCodeGoModels.AUDIO_STT_MODEL, firstReq["model"]!!.jsonPrimitive.content)
        assertFalse(firstReq.containsKey("reasoning_effort"))
        assertEquals(512, firstReq["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(OpenCodeGoModels.AUDIO_STT_FALLBACK_MODEL, secondReq["model"]!!.jsonPrimitive.content)
        assertEquals("low", secondReq["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals(512, secondReq["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun openCodeGoAudioSttStripsQuotesAndTrailingPunctuation() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":"Stop."}}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":"\"Go back.\""}}]}""",
            ),
        )

        val engine = OpenCodeGoAudioSttEngine(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "test-stt-key",
                )
            },
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(32) { 4 })

        val stopResult = engine.transcribeWav(wavBytes)
        val backResult = engine.transcribeWav(wavBytes)

        assertTrue(stopResult.isSuccess)
        assertEquals("Stop", stopResult.getOrThrow())
        assertTrue(backResult.isSuccess)
        assertEquals("Go back", backResult.getOrThrow())
    }

    @Test
    fun openCodeGoAudioSttFailsFastOn401WithoutRetryingFallback() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_api_key"}"""))
        // Guard response: must NOT be consumed because 401 is non-retryable.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":"unexpected"}}]}""",
            ),
        )

        val engine = OpenCodeGoAudioSttEngine(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "bad-key",
                )
            },
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(32) { 5 })

        val result = engine.transcribeWav(wavBytes)

        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue(err is HttpStatusException)
        assertFalse(err is IOException)
        assertEquals(401, (err as HttpStatusException).statusCode)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun openCodeGoAudioSttTreatsNoneAsEmptyWithoutRetryingFallback() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "${OpenCodeGoModels.AUDIO_STT_MODEL}",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": "NONE"
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        // Guard response: should NOT be consumed because NONE is a valid no-speech result.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"unexpected"}}]}"""))

        val engine = OpenCodeGoAudioSttEngine(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "test-stt-key",
                )
            },
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(32) { 0 })

        val result = engine.transcribeWav(wavBytes, emptyList())

        assertTrue(result.isSuccess)
        assertEquals("", result.getOrThrow())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun groqWhisperSttSendsMultipartWavAndParsesText() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": "Scroll down twice"}"""))

        val engine = GroqWhisperSttEngine(
            configProvider = {
                CloudConfig(groqApiKey = "gsk_test_123")
            },
            endpointUrl = server.url("/openai/v1/audio/transcriptions").toString(),
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(48) { 3 })

        val result = engine.transcribeWav(wavBytes, listOf("Chrome", "YouTube"))

        assertTrue(result.isSuccess)
        assertEquals("Scroll down twice", result.getOrThrow())

        val recorded = server.takeRequest()
        assertEquals("Bearer gsk_test_123", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().contains("multipart/form-data"))
        val rawBody = recorded.body.readUtf8()
        assertTrue(rawBody.contains("whisper-large-v3-turbo"))
        assertTrue(rawBody.contains("Chrome, YouTube"))
    }

    @Test
    fun groqWhisperSttStripsTrailingPunctuationAndReturnsHttpStatusExceptionOn401() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": "Stop."}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": "unauthorized"}"""))

        val engine = GroqWhisperSttEngine(
            configProvider = { CloudConfig(groqApiKey = "gsk_test_123") },
            endpointUrl = server.url("/openai/v1/audio/transcriptions").toString(),
        )
        val wavBytes = WavEncoder.pcm16ToWav(ByteArray(48) { 3 })

        val ok = engine.transcribeWav(wavBytes)
        assertTrue(ok.isSuccess)
        assertEquals("Stop", ok.getOrThrow())

        val authFail = engine.transcribeWav(wavBytes)
        assertTrue(authFail.isFailure)
        val err = authFail.exceptionOrNull()
        assertTrue(err is HttpStatusException)
        assertFalse(err is IOException)
        assertEquals(401, (err as HttpStatusException).statusCode)
    }

    @Test
    fun intentShortcutRunnerDeepLinkAllowlistBlocksUnsafeSchemes() {
        assertTrue(IntentShortcutRunner.isSafeDeepLink("https://www.youtube.com/results?search_query=jazz"))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("http://example.com"))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("geo:0,0?q=coffee"))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("android.settings.WIFI_SETTINGS"))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("android.settings.BLUETOOTH_SETTINGS"))

        assertFalse(IntentShortcutRunner.isSafeDeepLink("android.settings.action.MANAGE_OVERLAY_PERMISSION"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("android.settings.WIFI_SETTINGS;reboot"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("tel:911"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("sms:5551234"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("upi://pay?pa=test@upi"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("mailto:user@example.com"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("intent:#Intent;scheme=tel;end"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("android.intent.action.CALL"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink(""))
    }

    @Test
    fun somAnnotatorSelectsInteractiveNodesExcludesOverlayAndCapsAt45() {
        val overlay = listOf(UiRect(0, 2100, 1080, 2350))
        val nodes = buildList {
            // Non-interactive label should be skipped.
            add(UiNode(id = 1, text = "Header", bounds = UiRect(10, 10, 300, 80), clickable = false))
            // Clickable node overlapping overlay dock should be excluded.
            add(UiNode(id = 2, text = "Stop", bounds = UiRect(400, 2150, 600, 2280), clickable = true))
            // 50 valid interactive nodes -> capped at 45.
            for (i in 3..52) {
                add(
                    UiNode(
                        id = i,
                        text = "Item $i",
                        bounds = UiRect(20, i * 25, 400, i * 25 + 20),
                        clickable = true,
                    ),
                )
            }
        }

        val selected = SomAnnotator.selectInteractiveNodes(nodes, overlay)
        assertEquals(45, selected.size)
        assertFalse(selected.any { it.id == 1 })
        assertFalse(selected.any { it.id == 2 })
        assertEquals(3, selected.first().id)
        assertEquals(47, selected.last().id)
    }
}
