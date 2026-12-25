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
        // AccessibilityTraversalGuard.fromNormalizedPoint(500, 250, 1080, 2000) maps 0..999 -> (541, 501).
        assertEquals(541, tap.x)
        assertEquals(501, tap.y)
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

    @Test
    fun sendsReasoningEffortMultiStepContextAndReflectionHintInPayload() = runBlocking {
        val responseBody = """
            {
              "model": "deepseek-v4.1-flash-fast",
              "choices": [{
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_finish",
                    "type": "function",
                    "function": {
                      "name": "finish_task",
                      "arguments": "{\"summary\": \"Turned off Dark Theme and opened Maps.\"}"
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
                modelId = "deepseek-v4.1-flash-fast",
            ),
        )
        val snapshot = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.google.android.apps.maps",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = emptyList(),
        )

        val result = client.planNextAction(
            userCommand = "Turn off Dark Theme and tap Open Maps",
            snapshot = snapshot,
            mode = ExecutionMode.ACT,
            history = listOf("Step 1: Toggle Dark Theme (ok)", "Step 2: Open Maps (ok)"),
            stepIndex = 3,
            maxSteps = 10,
            reflectionHint = "Step 2 produced no visible UI change. Try another element.",
        )

        val recorded = server.takeRequest()
        val requestJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("low", requestJson["reasoning_effort"]?.jsonPrimitive?.content)

        val userPrompt = requestJson["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(userPrompt.contains("Original goal: Turn off Dark Theme and tap Open Maps"))
        assertTrue(userPrompt.contains("Step 3 of 10"))
        assertTrue(userPrompt.contains("Completed steps:"))
        assertTrue(userPrompt.contains("Reflection: Step 2 produced no visible UI change."))

        val finish = result.action as UiAction.FinishTask
        assertEquals("Turned off Dark Theme and opened Maps.", finish.summary)
        assertEquals("Turned off Dark Theme and opened Maps.", result.spokenReply)
    }

    @Test
    fun parsesWaitAskUserAndLongPressToolsFromToolCallsAndEmbeddedJson() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2000,
            nodes = listOf(
                UiNode(
                    id = 4,
                    text = "Message Draft",
                    bounds = UiRect(100, 400, 900, 600),
                    clickable = true,
                ),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "gpt-6-luna",
            ),
        )

        // 1. wait tool (seconds -> clamped ms)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_wait",
                        "type": "function",
                        "function": {
                          "name": "wait",
                          "arguments": "{\"seconds\": 1.5, \"reason\": \"Waiting for video results\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        val waitResult = client.planNextAction("open youtube and play lo-fi", snapshot, ExecutionMode.ACT)
        val waitAction = waitResult.action as UiAction.Wait
        assertEquals(1500L, waitAction.durationMs)
        assertEquals("Waiting for video results", waitAction.intentReason)

        // 2. ask_user tool
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_ask",
                        "type": "function",
                        "function": {
                          "name": "ask_user",
                          "arguments": "{\"question\": \"Which Alex would you like to message?\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        val askResult = client.planNextAction("message alex", snapshot, ExecutionMode.ACT)
        val askAction = askResult.action as UiAction.AskUser
        assertEquals("Which Alex would you like to message?", askAction.question)
        assertEquals("Which Alex would you like to message?", askResult.spokenReply)

        // 3. long_press tool via embedded JSON fallback snapping to node_id = 4
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": "```json\n{\"tool\": \"long_press\", \"arguments\": {\"node_id\": 4, \"duration_ms\": 800, \"reason\": \"Open context menu\"}}\n```"
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        val lpResult = client.planNextAction("long press draft", snapshot, ExecutionMode.ACT)
        val lpAction = lpResult.action as UiAction.LongPress
        assertEquals(500, lpAction.x)
        assertEquals(500, lpAction.y)
        assertEquals(800L, lpAction.durationMs)
        assertEquals("Open context menu", lpAction.intentReason)
    }

    @Test
    fun testConnectionUsesLowReasoningEffortAnd128TokensForReasoningModels() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{ "message": { "role": "assistant", "content": "OK" } }]
                }
                """.trimIndent(),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "deepseek-v4.1-flash-fast",
            ),
        )

        val result = client.testConnection()
        assertTrue(result.isSuccess)
        val recorded = server.takeRequest()
        val requestJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("low", requestJson["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("128", requestJson["max_tokens"]?.jsonPrimitive?.content)
    }

    @Test
    fun handlesNullToolCallsNullUsageArrayContentAndProseEmbeddedJsonSafely() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 3, text = "Search", bounds = UiRect(100, 200, 500, 320), clickable = true),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "gpt-6-luna",
            ),
        )

        // 1. tool_calls: null, usage: null, array-shaped content with prose-preceded JSON without backticks.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "usage": null,
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": null,
                      "content": [
                        { "type": "text", "text": "Sure, tapping Search now: {\"tool\": \"tap\", \"arguments\": {\"node_id\": 3, \"reason\": \"Tap Search\"}}" }
                      ]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )

        val result = client.planNextAction("tap search", snapshot, ExecutionMode.ACT)
        val tap = result.action as UiAction.Tap
        assertEquals(3, tap.nodeId)
        assertEquals(300, tap.x)
        assertEquals(260, tap.y)
        assertTrue(result.rawError == null)

        // Verify plan payload uses max_tokens=1536 and includes com.skydive.mobile self-click rule.
        val recorded = server.takeRequest()
        val requestJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("1536", requestJson["max_tokens"]?.jsonPrimitive?.content)
        val systemPrompt = requestJson["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(systemPrompt.contains("com.skydive.mobile"))
        assertTrue(systemPrompt.contains("open_app(app_name=...)"))
        assertTrue(systemPrompt.contains("AERO Test Lab"))
    }

    @Test
    fun rejectsTapAndLongPressWhenNeitherValidNodeIdNorCoordinatesProvided() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Only Node", bounds = UiRect(100, 100, 200, 200), clickable = true),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "gpt-6-luna",
            ),
        )

        // Missing both valid node_id and coordinates on tap -> must NOT tap (500, 500)!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_bad_tap",
                        "type": "function",
                        "function": {
                          "name": "tap",
                          "arguments": "{\"node_id\": 99, \"label\": \"Ghost Button\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        val tapResult = client.planNextAction("tap ghost", snapshot, ExecutionMode.ACT)
        val tapSpeak = tapResult.action as UiAction.SpeakOnly
        assertEquals("Could not pinpoint target coordinates.", tapSpeak.message)

        // Missing y coordinate on long_press -> must NOT long-press (500, 500)!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "gpt-6-luna",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_bad_lp",
                        "type": "function",
                        "function": {
                          "name": "long_press",
                          "arguments": "{\"x\": 300}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        val lpResult = client.planNextAction("long press ghost", snapshot, ExecutionMode.ACT)
        val lpSpeak = lpResult.action as UiAction.SpeakOnly
        assertEquals("Could not pinpoint target coordinates.", lpSpeak.message)
    }

    @Test
    fun retriesHttp429WithBackoffAndFallsBackAcrossModelsAutomatically() = runBlocking {
        // Primary model deepseek-v4.1-flash-fast gets 3 consecutive 429s (initial + 2 retries),
        // then automatic fallback to qwen3.8-flash succeeds!
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"rate_limited"}"""))
        }
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "qwen3.8-flash",
                  "usage": { "prompt_tokens": 220, "completion_tokens": 30 },
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_fb",
                        "type": "function",
                        "function": {
                          "name": "finish_task",
                          "arguments": "{\"summary\": \"Recovered via fallback model.\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )

        val observedDelays = mutableListOf<Long>()
        val client = OpenCodeGoClient(
            configProvider = {
                CloudConfig(
                    baseUrl = server.url("/zen/go/v1").toString(),
                    apiKey = "test-key",
                    modelId = "deepseek-v4.1-flash-fast",
                )
            },
            maxRetriesPerModel = 2,
            baseBackoffMs = 50L,
            delayFn = { ms -> observedDelays += ms },
            jitterProvider = { 1.0 },
        )
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = emptyList(),
        )

        val batch = client.planNextActions("complete task", snapshot, ExecutionMode.ACT)
        assertEquals("qwen3.8-flash", batch.modelId)
        assertEquals("deepseek-v4.1-flash-fast", batch.fellBackFromModel)
        assertEquals(2, batch.retriedCount)
        assertEquals(listOf(50L, 100L), observedDelays)
        assertTrue(batch.primaryAction is UiAction.FinishTask)

        // Verify first 3 requests targeted deepseek-v4.1-flash-fast and 4th targeted qwen3.8-flash.
        val reqModels = (1..4).map {
            val req = server.takeRequest()
            json.parseToJsonElement(req.body.readUtf8()).jsonObject["model"]!!.jsonPrimitive.content
        }
        assertEquals(
            listOf("deepseek-v4.1-flash-fast", "deepseek-v4.1-flash-fast", "deepseek-v4.1-flash-fast", "qwen3.8-flash"),
            reqModels,
        )
    }

    @Test
    fun exposesAllNewToolsParsesTypedActionsAndRedactsUntrustedScreenData() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 2, text = "OTP is 839201", bounds = UiRect(40, 200, 1000, 300), clickable = false),
                UiNode(id = 5, text = "Checkout", bounds = UiRect(100, 1800, 980, 1940), clickable = true),
                UiNode(id = 8, text = "Feed", bounds = UiRect(0, 300, 1080, 1750), scrollable = true),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "deepseek-v4.1-flash-fast",
            ),
        )

        fun enqueueTool(name: String, argsJson: String) {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "model": "deepseek-v4.1-flash-fast",
                      "choices": [{
                        "message": {
                          "role": "assistant",
                          "tool_calls": [{
                            "id": "call_$name",
                            "type": "function",
                            "function": { "name": "$name", "arguments": $argsJson }
                          }]
                        }
                      }]
                    }
                    """.trimIndent(),
                ),
            )
        }

        enqueueTool("swipe", """"{\"start_x\": 500, \"start_y\": 800, \"end_x\": 500, \"end_y\": 200, \"duration_ms\": 300}"""")
        enqueueTool("click_node", """"{\"node_id\": 5, \"label\": \"Checkout\"}"""")
        enqueueTool("scroll_node", """"{\"node_id\": 8, \"direction\": \"DOWN\"}"""")
        enqueueTool("hide_keyboard", """"{\"reason\": \"Dismiss IME\"}"""")
        enqueueTool("refresh_webview", """"{\"reason\": \"Hydrate page\"}"""")
        enqueueTool("remember", """"{\"note\": \"Order #4421\"}"""")
        enqueueTool("launch_deep_link", """"{\"uri\": \"android.settings.WIFI_SETTINGS\", \"app_name\": \"Wi-Fi\"}"""")

        val swipe = client.planNextAction("swipe up", snapshot, ExecutionMode.ACT).action as UiAction.Swipe
        assertEquals(541, swipe.startX)
        assertEquals(1922, swipe.startY)
        assertEquals(541, swipe.endX)
        assertEquals(480, swipe.endY)

        // Inspect first request payload: tool schemas + PII-redacted <untrusted_screen_data> priority tree.
        val firstReq = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val toolNames = firstReq["tools"]!!.jsonArray.map {
            it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
        }.toSet()
        assertTrue(
            toolNames.containsAll(
                listOf("swipe", "click_node", "scroll_node", "hide_keyboard", "refresh_webview", "remember", "launch_deep_link"),
            ),
        )
        val userPrompt = firstReq["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(userPrompt.contains("<untrusted_screen_data>"))
        assertTrue(userPrompt.contains("[Coords: 0..999]"))
        assertTrue(userPrompt.contains("[REDACTED_OTP]"))
        assertTrue(!userPrompt.contains("839201"))

        val clickNode = client.planNextAction("click checkout", snapshot, ExecutionMode.ACT).action as UiAction.ClickNode
        assertEquals(5, clickNode.nodeId)
        assertEquals("Checkout", clickNode.label)

        val scrollNode = client.planNextAction("scroll feed", snapshot, ExecutionMode.ACT).action as UiAction.ScrollNode
        assertEquals(8, scrollNode.nodeId)
        assertEquals(com.skydive.mobile.core.model.ScrollDirection.DOWN, scrollNode.direction)

        assertTrue(client.planNextAction("hide kb", snapshot, ExecutionMode.ACT).action is UiAction.HideKeyboard)
        assertTrue(client.planNextAction("refresh", snapshot, ExecutionMode.ACT).action is UiAction.RefreshWebView)

        val remember = client.planNextAction("remember order", snapshot, ExecutionMode.ACT).action as UiAction.Remember
        assertEquals("Order #4421", remember.note)

        val deepLink = client.planNextAction("open wifi", snapshot, ExecutionMode.ACT).action as UiAction.OpenApp
        assertEquals("Wi-Fi", deepLink.appName)
        assertEquals("android.settings.WIFI_SETTINGS", deepLink.deepLinkUri)
    }

    @Test
    fun parsesGuardedTwoActionMicroBatchesAndKeepsStaticSystemPrefixAcrossModes() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.mail",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 3, text = "Search mail", bounds = UiRect(100, 200, 980, 320), clickable = true, editable = true),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "deepseek-v4.1-flash-fast",
            ),
        )

        // Safe 2-action batch: tap + type_text
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [
                        { "id": "c1", "type": "function", "function": { "name": "tap", "arguments": "{\"node_id\": 3}" } },
                        { "id": "c2", "type": "function", "function": { "name": "type_text", "arguments": "{\"text\": \"invoice\", \"target_node_id\": 3}" } }
                      ]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        // Unsafe 2-action batch (open_app + tap) must be trimmed to 1 action.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [
                        { "id": "c3", "type": "function", "function": { "name": "open_app", "arguments": "{\"app_name\": \"Maps\"}" } },
                        { "id": "c4", "type": "function", "function": { "name": "tap", "arguments": "{\"node_id\": 3}" } }
                      ]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )

        val actBatch = client.planNextActions(
            userCommand = "search invoice",
            snapshot = snapshot,
            mode = ExecutionMode.ACT,
            context = com.skydive.mobile.core.model.CloudPlanContext(
                infoPoolBlock = "Goal: search invoice\nNotes:\n  - Q4 report",
                installedApps = listOf("Gmail", "Maps"),
                failureStreakDirective = "STRATEGY SWITCH REQUIRED: test directive",
            ),
        )
        assertEquals(2, actBatch.actions.size)
        assertTrue(actBatch.actions[0] is UiAction.Tap)
        assertTrue(actBatch.actions[1] is UiAction.TypeText)

        val guideBatch = client.planNextActions("open maps", snapshot, ExecutionMode.GUIDE)
        assertEquals(1, guideBatch.actions.size)
        assertTrue(guideBatch.actions[0] is UiAction.OpenApp)

        // Verify messages[0] system prompt is byte-for-byte identical across ACT and GUIDE modes!
        val req1 = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val req2 = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val sys1 = req1["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        val sys2 = req2["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertEquals(sys1, sys2)

        val user1 = req1["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(user1.contains("Working memory (InfoPool):"))
        assertTrue(user1.contains("Installed Apps: Gmail, Maps"))
        assertTrue(user1.contains("Directive: STRATEGY SWITCH REQUIRED: test directive"))
    }

    @Test
    fun roundsFiniteFloatCoordinatesAndNodeIdsInToolArguments() = runBlocking {
        val snapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2000,
            nodes = listOf(
                UiNode(id = 5, text = "Continue", bounds = UiRect(100, 1200, 900, 1360), clickable = true),
            ),
        )
        val client = OpenCodeGoClient(
            config = CloudConfig(
                baseUrl = server.url("/zen/go/v1").toString(),
                apiKey = "test-key",
                modelId = "deepseek-v4.1-flash-fast",
            ),
        )

        // 1. Tap with float coordinates 500.0 and 249.6 -> rounds to (500, 250) -> denormalizes to (541, 501).
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_float_tap",
                        "type": "function",
                        "function": {
                          "name": "tap",
                          "arguments": "{\"x\": 500.0, \"y\": 249.6, \"label\": \"Float Target\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        // 2. click_node with float node_id 5.0 -> rounds to 5.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_float_click",
                        "type": "function",
                        "function": {
                          "name": "click_node",
                          "arguments": "{\"node_id\": 5.0, \"label\": \"Continue\"}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )
        // 3. Swipe with float coordinates.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "model": "deepseek-v4.1-flash-fast",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_float_swipe",
                        "type": "function",
                        "function": {
                          "name": "swipe",
                          "arguments": "{\"start_x\": 499.7, \"start_y\": 800.2, \"end_x\": 500.4, \"end_y\": 199.8}"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent(),
            ),
        )

        val tap = client.planNextAction("tap float", snapshot, ExecutionMode.ACT).action as UiAction.Tap
        assertEquals(541, tap.x)
        assertEquals(501, tap.y)
        assertEquals("Float Target", tap.label)

        val click = client.planNextAction("click continue", snapshot, ExecutionMode.ACT).action as UiAction.ClickNode
        assertEquals(5, click.nodeId)

        val swipe = client.planNextAction("swipe float", snapshot, ExecutionMode.ACT).action as UiAction.Swipe
        assertEquals(541, swipe.startX)
        assertEquals(1602, swipe.startY)
        assertEquals(541, swipe.endX)
        assertEquals(400, swipe.endY)
    }
}
