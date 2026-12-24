package com.skydive.mobile.core.cloud

import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

class OpenCodeGoClientTest {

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
    fun sendsOpenCodeHeadersImageAttachmentAndSnapsToNodeId() = runBlocking {
        val responseBody = """
            {
              "id": "chatcmpl_1",
              "model": "gpt-6-luna",
              "usage": { "prompt_tokens": 300, "completion_tokens": 40 },
              "choices": [{
                "index": 0,
                "message": {
                  "role": "assistant",
                  "content": "Tapping Pay button.",
                  "tool_calls": [{
                    "id": "call_1",
                    "type": "function",
                    "function": {
                      "name": "tap",
                      "arguments": "{\"node_id\": 7, \"label\": \"Pay $25\", \"reason\": \"Tap Pay button\"}"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

        val config = CloudConfig(
            baseUrl = server.url("/zen/go/v1").toString(),
            apiKey = "test-opencode-key",
            modelId = "gpt-6-luna",
        )
        val client = OpenCodeGoClient(configProvider = { config })
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.pay",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(
                    id = 7,
                    text = "Pay $25",
                    bounds = UiRect(100, 1200, 500, 1400),
                    clickable = true,
                ),
            ),
            jpegBytes = fakeJpeg,
        )

        val result = client.planNextAction("send $25 to alex", snapshot, ExecutionMode.ACT)

        // Verify HTTP headers & path.
        val recorded = server.takeRequest()
        assertEquals("/zen/go/v1/chat/completions", recorded.path)
        assertEquals("Bearer test-opencode-key", recorded.getHeader("Authorization"))
        assertEquals(client.sessionId, recorded.getHeader("x-opencode-session"))
        assertTrue(recorded.getHeader("x-opencode-request").orEmpty().startsWith("req_"))
        assertEquals("opencode/1.0", recorded.getHeader("User-Agent"))

        // Verify multimodal base64 image attachment in user message.
        val requestJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val userContent = requestJson["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        val imageUrl = userContent[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        val expectedB64 = Base64.getEncoder().encodeToString(fakeJpeg)
        assertEquals("data:image/jpeg;base64,$expectedB64", imageUrl)

        // Verify node snapping to bounds center (300, 1300).
        val tap = result.action as UiAction.Tap
        assertEquals(7, tap.nodeId)
        assertEquals(300, tap.x)
        assertEquals(1300, tap.y)
        assertEquals("Pay $25", tap.label)
        assertEquals("gpt-6-luna", result.modelId)
        assertTrue(result.estimatedCostUsd > 0.0)
    }

    @Test
    fun denormalizesZeroTo999CoordinatesWhenNoNodeIdProvided() = runBlocking {
        val responseBody = """
            {
              "model": "glm-5.3-flash",
              "choices": [{
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_2",
                    "type": "function",
                    "function": {
                      "name": "tap",
                      "arguments": "{\"x\": 500, \"y\": 250, \"label\": \"Search\"}"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "glm-5.3-flash",
            ),
        )
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2000,
            nodes = emptyList(),
        )

        val result = client.planNextAction("tap search", snapshot, ExecutionMode.ACT)
        val tap = result.action as UiAction.Tap
        assertEquals(540, tap.x)
        assertEquals(500, tap.y)
        assertEquals("Search", tap.label)
    }

    @Test
    fun testConnectionVerifiesKeyAndReturnsReplyWithLatency() = runBlocking {
        val responseBody = """
            {
              "model": "gpt-6-luna",
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "OK"
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

        var currentConfig = CloudConfig(
            baseUrl = server.url("/zen/go/v1").toString(),
            apiKey = "live-test-key",
            modelId = "gpt-6-luna",
        )
        val client = OpenCodeGoClient(configProvider = { currentConfig })

        val pingResult = client.testConnection()
        assertTrue(pingResult.isSuccess)
        val (reply, latencyMs) = pingResult.getOrThrow()
        assertEquals("OK", reply)
        assertTrue(latencyMs >= 0L)

        val recorded = server.takeRequest()
        assertEquals("Bearer live-test-key", recorded.getHeader("Authorization"))
        assertNotNull(recorded.getHeader("x-opencode-session"))

        // Verify dynamic configProvider reflects updated key immediately.
        currentConfig = currentConfig.copy(apiKey = "")
        val unconfigured = client.testConnection()
        assertTrue(unconfigured.isFailure)
    }

    @Test
    fun cancellingSlowPlanNextActionAbortsInFlightCallPromptly() = runBlocking {
        val responseBody = """
            {
              "model": "gpt-6-luna",
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "Delayed reply"
                }
              }]
            }
        """.trimIndent()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(5, TimeUnit.SECONDS)
                .setBody(responseBody),
        )

        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "gpt-6-luna",
            ),
        )
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2000,
            nodes = emptyList(),
        )

        val startedNs = System.nanoTime()
        val job = launch(Dispatchers.Default) {
            client.planNextAction("slow request", snapshot, ExecutionMode.ACT)
        }
        val recorded = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(recorded)

        job.cancelAndJoin()
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

        assertTrue(job.isCancelled)
        assertTrue("Expected cancellation well under 5s header delay, took ${elapsedMs}ms", elapsedMs < 2_000L)
    }
}
