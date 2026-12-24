package com.skydive.mobile.core.cloud

import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.CloudPlanResult
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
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
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * OpenCode Go OpenAI-compatible multimodal tool-calling cloud planner (Tier 1).
 * Pure Kotlin + OkHttp + kotlinx.serialization (zero Android framework imports).
 */
class OpenCodeGoClient(
    private val configProvider: () -> CloudConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    val sessionId: String = "ses_${UUID.randomUUID().toString().replace("-", "").take(16)}",
) : CloudPlanner {

    constructor(
        config: CloudConfig,
        httpClient: OkHttpClient = defaultHttpClient(),
    ) : this(configProvider = { config }, httpClient = httpClient)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override suspend fun planNextAction(
        userCommand: String,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        history: List<String>,
        stepIndex: Int,
        maxSteps: Int,
        reflectionHint: String?,
    ): CloudPlanResult = withContext(Dispatchers.IO) {
        val config = configProvider()
        if (!config.isConfigured) {
            return@withContext CloudPlanResult(
                action = UiAction.SpeakOnly("Cloud planner is not configured. Add your OpenCode Go API key in Settings."),
                spokenReply = "Cloud planner is not configured.",
                modelId = config.modelId,
                transportMs = 0L,
                inferenceMs = 0L,
                estimatedCostUsd = 0.0,
                rawError = "Missing OpenCode Go API key",
            )
        }

        val payload = buildPlanPayload(
            modelId = config.modelId,
            userCommand = userCommand,
            snapshot = snapshot,
            mode = mode,
            history = history,
            stepIndex = stepIndex,
            maxSteps = maxSteps,
            reflectionHint = reflectionHint,
        )

        val timing = CallTimingTracker()
        val timedClient = httpClient.newBuilder().eventListener(timing).build()
        val request = buildChatRequest(config, payload.toString())

        val startedNs = System.nanoTime()
        try {
            val response = timedClient.newCall(request).awaitResponseData()
            val bodyText = response.bodyText
            val totalMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            val (transportMs, inferenceMs) = timing.computeSplit(totalMs)

            if (!response.isSuccessful) {
                val err = "HTTP ${response.code}: ${bodyText.take(240)}"
                return@withContext CloudPlanResult(
                    action = UiAction.SpeakOnly("Cloud planner returned an error (${response.code})."),
                    spokenReply = "Cloud planner returned an error.",
                    modelId = config.modelId,
                    transportMs = transportMs,
                    inferenceMs = inferenceMs,
                    estimatedCostUsd = 0.0,
                    rawError = err,
                )
            }

            parseCompletionResponse(
                bodyText = bodyText,
                snapshot = snapshot,
                fallbackModelId = config.modelId,
                transportMs = transportMs,
                inferenceMs = inferenceMs,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            val totalMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            CloudPlanResult(
                action = UiAction.SpeakOnly("Could not reach cloud planner: ${ex.message ?: "network error"}"),
                spokenReply = "Could not reach cloud planner.",
                modelId = config.modelId,
                transportMs = totalMs,
                inferenceMs = 0L,
                estimatedCostUsd = 0.0,
                rawError = ex.message ?: ex::class.java.simpleName,
            )
        }
    }

    /**
     * Lightweight live key verification ping for the Settings screen.
     */
    suspend fun testConnection(): Result<Pair<String, Long>> = withContext(Dispatchers.IO) {
        val config = configProvider()
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("OpenCode Go API key is not configured"))
        }

        val reasoningEffort = resolveReasoningEffort(config.modelId)
        val payload = buildJsonObject {
            put("model", config.modelId)
            put("max_tokens", 128)
            put("temperature", 0.0)
            if (reasoningEffort != null) {
                put("reasoning_effort", reasoningEffort)
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    put("content", "Reply with exactly OK")
                }
            }
        }

        val request = buildChatRequest(config, payload.toString())
        val startedNs = System.nanoTime()
        try {
            val response = httpClient.newCall(request).awaitResponseData()
            val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            val bodyText = response.bodyText
            if (!response.isSuccessful) {
                return@withContext Result.failure(
                    IOException("HTTP ${response.code}: ${bodyText.take(200)}"),
                )
            }
            val root = runCatching { json.parseToJsonElement(bodyText) }.getOrNull().asObjectOrNull()
            val message = root?.get("choices")
                .asArrayOrNull()
                ?.firstOrNull()
                .asObjectOrNull()
                ?.get("message")
                .asObjectOrNull()
            val reply = extractContentText(message?.get("content")).ifBlank { "OK" }
            Result.success(reply to latencyMs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Result.failure(ex)
        }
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

    private fun buildChatRequest(config: CloudConfig, jsonBody: String): Request {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val requestId = "req_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("Content-Type", "application/json")
            .header("x-opencode-session", sessionId)
            .header("x-opencode-request", requestId)
            .header("User-Agent", "opencode/1.0")
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun resolveReasoningEffort(modelId: String): String? {
        val spec = OpenCodeGoModels.specFor(modelId)
        if (spec != null) return spec.reasoningEffort
        return if (modelId in DEFAULT_LOW_REASONING_MODELS) "low" else null
    }

    private fun buildPlanPayload(
        modelId: String,
        userCommand: String,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        history: List<String>,
        stepIndex: Int,
        maxSteps: Int,
        reflectionHint: String?,
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("temperature", 0.1)
        put("max_tokens", 1536)
        put("tool_choice", "auto")
        resolveReasoningEffort(modelId)?.let { effort ->
            put("reasoning_effort", effort)
        }

        putJsonArray("messages") {
            addJsonObject {
                put("role", "system")
                put("content", buildSystemPrompt(mode))
            }
            addJsonObject {
                put("role", "user")
                val textPrompt = buildUserPrompt(
                    userCommand = userCommand,
                    snapshot = snapshot,
                    mode = mode,
                    history = history,
                    stepIndex = stepIndex,
                    maxSteps = maxSteps,
                    reflectionHint = reflectionHint,
                )
                val jpeg = snapshot.jpegBytes
                if (jpeg != null && jpeg.isNotEmpty()) {
                    val encoded = Base64.getEncoder().encodeToString(jpeg)
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", textPrompt)
                        }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:image/jpeg;base64,$encoded")
                            }
                        }
                    }
                } else {
                    put("content", textPrompt)
                }
            }
        }

        put("tools", buildToolDefinitions())
    }

    private fun buildSystemPrompt(mode: ExecutionMode): String = buildString {
        append("You are AERO (Android Edge Real-time Operator), an autonomous multi-step Android voice-and-vision agent. ")
        append("When a screenshot is attached, numbered Set-of-Mark boxes [id] are drawn directly on interactive elements ")
        append("and match the [id] entries in the UI tree. Always prefer tap(node_id=...) or long_press(node_id=...) over raw (x, y) ")
        append("whenever a matching [id] exists; only fall back to normalized 0-999 coordinates (x, y) if no [id] covers the target. ")
        append("Multi-step workflow: execute exactly ONE atomic tool call per turn toward the Original goal, ")
        append("then inspect the updated screen on the next turn. ")
        append("As soon as the entire goal is visibly completed on screen, immediately call finish_task(summary) — ")
        append("NEVER repeat already completed actions! ")
        append("Use open_app (including deep_link_uri shortcuts when faster) to jump directly to apps, searches, or Android settings; ")
        append("use wait(seconds, reason) only if the screen is actively loading; ")
        append("use ask_user(question) if essential user input or disambiguation is missing; ")
        append("use speak_only(message) for direct informational answers that require no screen interaction. ")
        append("CRITICAL: If Current screen Package is com.skydive.mobile and is NOT AERO Test Lab, ")
        append("NEVER call tap() on AERO's own buttons (such as Manage, Settings, or Test Lab unless the user explicitly asked to open Test Lab). ")
        append("ALWAYS call open_app(app_name=...) or go_home() to navigate to the target app! ")
        append("If the user asks to open Test Lab (AERO Test Lab), tap the Test Lab button on screen. ")
        if (mode == ExecutionMode.GUIDE) {
            append("CURRENT MODE IS GUIDE: NEVER call mutating tools; ONLY call guide_highlight, ask_user, finish_task, or speak_only. ")
        }
        append("Keep reasons, questions, and spoken summaries concise and plain-English.")
    }

    private fun buildUserPrompt(
        userCommand: String,
        snapshot: ScreenSnapshot,
        mode: ExecutionMode,
        history: List<String>,
        stepIndex: Int,
        maxSteps: Int,
        reflectionHint: String?,
    ): String = buildString {
        append("Mode: ").append(mode.name).append('\n')
        append("Original goal: ").append(userCommand).append('\n')
        append("Step ").append(stepIndex).append(" of ").append(maxSteps).append('\n')
        if (history.isNotEmpty()) {
            append("Completed steps:\n")
            history.takeLast(8).forEachIndexed { idx, step ->
                append(idx + 1).append(". ").append(step).append('\n')
            }
        }
        if (!reflectionHint.isNullOrBlank()) {
            append("Reflection: ").append(reflectionHint.trim()).append('\n')
        }
        append("Current screen:\n")
        append(snapshot.toCompactTreePrompt())
    }

    private fun buildToolDefinitions() = buildJsonArray {
        addTool(
            name = "tap",
            description = "Tap an element by exact Set-of-Mark [id] node_id (preferred) or normalized 0-999 coordinates.",
            properties = mapOf(
                "node_id" to ("integer" to "Exact [id] from Set-of-Mark boxes / UI tree when available"),
                "x" to ("integer" to "Normalized horizontal coordinate 0-999 (fallback only)"),
                "y" to ("integer" to "Normalized vertical coordinate 0-999 (fallback only)"),
                "label" to ("string" to "Human-readable target label"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
        )
        addTool(
            name = "long_press",
            description = "Long-press an element by exact [id] node_id or normalized 0-999 coordinates.",
            properties = mapOf(
                "node_id" to ("integer" to "Exact [id] from Set-of-Mark boxes / UI tree when available"),
                "x" to ("integer" to "Normalized horizontal coordinate 0-999 (fallback only)"),
                "y" to ("integer" to "Normalized vertical coordinate 0-999 (fallback only)"),
                "duration_ms" to ("integer" to "Hold duration in milliseconds (default 650)"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
        )
        addTool(
            name = "scroll",
            description = "Scroll the screen in a direction.",
            properties = mapOf(
                "direction" to ("string" to "UP, DOWN, LEFT, or RIGHT"),
                "amount_fraction" to ("number" to "Scroll distance fraction from 0.2 to 0.8"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
            required = listOf("direction"),
        )
        addTool(
            name = "type_text",
            description = "Enter text into the focused or targeted input field.",
            properties = mapOf(
                "text" to ("string" to "Exact text to type"),
                "submit" to ("boolean" to "Whether to submit after typing"),
                "target_node_id" to ("integer" to "Optional [id] of input node"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
            required = listOf("text"),
        )
        addTool(
            name = "open_app",
            description = "Launch an Android app or direct deep link / settings intent shortcut. " +
                "Supported deep_link_uri examples: " +
                "https://www.youtube.com/results?search_query=..., " +
                "geo:0,0?q=..., " +
                "android.settings.WIFI_SETTINGS, " +
                "android.settings.DISPLAY_SETTINGS, " +
                "android.settings.BLUETOOTH_SETTINGS, " +
                "android.settings.SETTINGS.",
            properties = mapOf(
                "app_name" to ("string" to "App display name"),
                "deep_link_uri" to ("string" to "Optional Android intent action or URI (e.g. https://www.youtube.com/results?search_query=lo-fi+beats, geo:0,0?q=coffee, android.settings.WIFI_SETTINGS)"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
            required = listOf("app_name"),
        )
        addTool(
            name = "go_back",
            description = "Navigate back to the previous screen.",
            properties = mapOf("reason" to ("string" to "Brief plain-English reason")),
        )
        addTool(
            name = "go_home",
            description = "Return to the Android Home screen.",
            properties = mapOf("reason" to ("string" to "Brief plain-English reason")),
        )
        addTool(
            name = "wait",
            description = "Pause briefly while the screen or app finishes loading.",
            properties = mapOf(
                "seconds" to ("number" to "Seconds to wait (clamped to 0.3-4.0)"),
                "reason" to ("string" to "Brief plain-English reason"),
            ),
        )
        addTool(
            name = "ask_user",
            description = "Ask the user a brief clarifying question and pause until they answer.",
            properties = mapOf(
                "question" to ("string" to "Concise plain-English question for the user"),
            ),
            required = listOf("question"),
        )
        addTool(
            name = "finish_task",
            description = "Declare the Original goal complete once the result is visibly achieved on screen.",
            properties = mapOf(
                "summary" to ("string" to "Concise plain-English summary of what was completed"),
            ),
            required = listOf("summary"),
        )
        addTool(
            name = "guide_highlight",
            description = "Highlight a UI target for the user without clicking it.",
            properties = mapOf(
                "node_id" to ("integer" to "Exact [id] from UI tree when available"),
                "left" to ("integer" to "Normalized left edge 0-999"),
                "top" to ("integer" to "Normalized top edge 0-999"),
                "right" to ("integer" to "Normalized right edge 0-999"),
                "bottom" to ("integer" to "Normalized bottom edge 0-999"),
                "label" to ("string" to "Short callout label"),
                "spoken_hint" to ("string" to "Spoken guidance hint"),
            ),
            required = listOf("label", "spoken_hint"),
        )
        addTool(
            name = "speak_only",
            description = "Reply verbally to the user without touching the screen.",
            properties = mapOf(
                "message" to ("string" to "Plain-English spoken response"),
            ),
            required = listOf("message"),
        )
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addTool(
        name: String,
        description: String,
        properties: Map<String, Pair<String, String>>,
        required: List<String> = emptyList(),
    ) {
        addJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        properties.forEach { (propName, spec) ->
                            putJsonObject(propName) {
                                put("type", spec.first)
                                put("description", spec.second)
                            }
                        }
                    }
                    if (required.isNotEmpty()) {
                        putJsonArray("required") {
                            required.forEach { add(it) }
                        }
                    }
                }
            }
        }
    }

    private fun parseCompletionResponse(
        bodyText: String,
        snapshot: ScreenSnapshot,
        fallbackModelId: String,
        transportMs: Long,
        inferenceMs: Long,
    ): CloudPlanResult {
        val root = runCatching { json.parseToJsonElement(bodyText) }.getOrNull().asObjectOrNull()
            ?: return CloudPlanResult(
                action = UiAction.SpeakOnly("No response received from cloud planner."),
                spokenReply = "No response received from cloud planner.",
                modelId = fallbackModelId,
                transportMs = transportMs,
                inferenceMs = inferenceMs,
                estimatedCostUsd = DEFAULT_ESTIMATED_CALL_COST_USD,
                rawError = "Malformed JSON root",
            )
        val modelId = root["model"].asStringOrNull()?.ifBlank { fallbackModelId } ?: fallbackModelId
        val estimatedCostUsd = estimateCostUsd(root["usage"].asObjectOrNull())

        val message = root["choices"]
            .asArrayOrNull()
            ?.firstOrNull()
            .asObjectOrNull()
            ?.get("message")
            .asObjectOrNull()
            ?: return CloudPlanResult(
                action = UiAction.SpeakOnly("No response received from cloud planner."),
                spokenReply = "No response received from cloud planner.",
                modelId = modelId,
                transportMs = transportMs,
                inferenceMs = inferenceMs,
                estimatedCostUsd = estimatedCostUsd,
                rawError = "Empty choices array",
            )

        val contentText = extractContentText(message["content"])

        // 1. Primary path: OpenAI tool_calls[0].
        val toolCall = message["tool_calls"].asArrayOrNull()?.firstOrNull().asObjectOrNull()
        if (toolCall != null) {
            val fn = toolCall["function"].asObjectOrNull()
            val fnName = fn?.get("name").asStringOrNull().orEmpty()
            val argsObj = parseArgumentsObject(fn?.get("arguments"))
            if (fnName.isNotBlank()) {
                val action = buildActionFromTool(fnName, argsObj, snapshot)
                val reply = resolveSpokenReply(action, contentText)
                return CloudPlanResult(
                    action = action,
                    spokenReply = reply,
                    modelId = modelId,
                    transportMs = transportMs,
                    inferenceMs = inferenceMs,
                    estimatedCostUsd = estimatedCostUsd,
                )
            }
        }

        // 2. Fallback path: JSON payload embedded inside message.content.
        val fallbackObj = extractEmbeddedJsonObject(contentText)
        if (fallbackObj != null) {
            val toolName = fallbackObj["tool"].asStringOrNull()
                ?: fallbackObj["action"].asStringOrNull()
                ?: fallbackObj["name"].asStringOrNull()
            if (!toolName.isNullOrBlank()) {
                val argsObj = fallbackObj["arguments"]?.let { parseArgumentsObject(it) } ?: fallbackObj
                val action = buildActionFromTool(toolName, argsObj, snapshot)
                val fallbackReply = fallbackObj["spoken_reply"].asStringOrNull()?.trim().orEmpty()
                val reply = resolveSpokenReply(action, fallbackReply)
                return CloudPlanResult(
                    action = action,
                    spokenReply = reply,
                    modelId = modelId,
                    transportMs = transportMs,
                    inferenceMs = inferenceMs,
                    estimatedCostUsd = estimatedCostUsd,
                )
            }
        }

        // 3. Plain text reply fallback.
        val spoken = contentText.ifBlank { "I couldn't determine an action for that screen." }
        return CloudPlanResult(
            action = UiAction.SpeakOnly(spoken),
            spokenReply = spoken,
            modelId = modelId,
            transportMs = transportMs,
            inferenceMs = inferenceMs,
            estimatedCostUsd = estimatedCostUsd,
        )
    }

    private fun extractContentText(element: JsonElement?): String = when (element) {
        is JsonPrimitive -> element.contentOrNull?.trim().orEmpty()
        is JsonArray -> element.mapNotNull { part ->
            when (part) {
                is JsonPrimitive -> part.contentOrNull
                is JsonObject -> part["text"].asStringOrNull() ?: part["content"].asStringOrNull()
                else -> null
            }
        }.joinToString("\n").trim()
        else -> ""
    }

    private fun resolveSpokenReply(action: UiAction, fallbackText: String): String = when (action) {
        is UiAction.FinishTask -> action.summary
        is UiAction.AskUser -> action.question
        is UiAction.SpeakOnly -> action.message
        else -> fallbackText.ifBlank { action.intentReason }
    }

    private fun parseArgumentsObject(element: JsonElement?): JsonObject {
        if (element == null) return JsonObject(emptyMap())
        if (element is JsonObject) return element
        val raw = element.asStringOrNull()?.trim().orEmpty()
        if (raw.isEmpty()) return JsonObject(emptyMap())
        return runCatching { json.parseToJsonElement(raw).asObjectOrNull() }.getOrNull() ?: JsonObject(emptyMap())
    }

    private fun extractEmbeddedJsonObject(content: String): JsonObject? {
        if (content.isBlank()) return null
        val trimmed = content.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start !in 0 until end) return null
        val candidate = trimmed.substring(start, end + 1)
        runCatching { json.parseToJsonElement(candidate).asObjectOrNull() }.getOrNull()?.let { return it }

        // Fallback scan for a balanced JSON object surrounded by prose braces.
        var openIdx = start
        while (openIdx in 0 until end) {
            var depth = 0
            var inString = false
            var escaped = false
            for (i in openIdx..end) {
                val ch = trimmed[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                val sub = trimmed.substring(openIdx, i + 1)
                                runCatching { json.parseToJsonElement(sub).asObjectOrNull() }
                                    .getOrNull()
                                    ?.let { return it }
                                break
                            }
                        }
                    }
                }
            }
            openIdx = trimmed.indexOf('{', openIdx + 1)
        }
        return null
    }

    private fun buildActionFromTool(
        rawName: String,
        args: JsonObject,
        snapshot: ScreenSnapshot,
    ): UiAction {
        val name = rawName.trim().lowercase(Locale.ROOT)
        val reason = args["reason"].asStringOrNull()?.trim().orEmpty()

        return when (name) {
            "tap" -> {
                val nodeId = args["node_id"].asIntOrNull()
                val matchedNode = nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
                val argLabel = args["label"].asStringOrNull()?.trim().orEmpty()
                if (matchedNode != null) {
                    val resolvedLabel = argLabel.ifBlank { matchedNode.displayLabel }
                    UiAction.Tap(
                        x = matchedNode.bounds.centerX,
                        y = matchedNode.bounds.centerY,
                        nodeId = matchedNode.id,
                        label = resolvedLabel,
                        intentReason = reason.ifBlank { "Tap $resolvedLabel" },
                    )
                } else {
                    val normX = args["x"].asIntOrNull()
                    val normY = args["y"].asIntOrNull()
                    if (normX == null || normY == null) {
                        UiAction.SpeakOnly("Could not pinpoint target coordinates.")
                    } else {
                        val px = denormalizeCoord(normX, snapshot.screenWidth)
                        val py = denormalizeCoord(normY, snapshot.screenHeight)
                        UiAction.Tap(
                            x = px,
                            y = py,
                            nodeId = nodeId,
                            label = argLabel,
                            intentReason = reason.ifBlank { if (argLabel.isNotBlank()) "Tap $argLabel" else "Tap target" },
                        )
                    }
                }
            }

            "long_press" -> {
                val nodeId = args["node_id"].asIntOrNull()
                val matchedNode = nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
                val durationMs = (args["duration_ms"].asDoubleOrNull()?.roundToLong() ?: 650L)
                    .coerceIn(350L, 2000L)
                if (matchedNode != null) {
                    val resolvedLabel = matchedNode.displayLabel
                    UiAction.LongPress(
                        x = matchedNode.bounds.centerX,
                        y = matchedNode.bounds.centerY,
                        durationMs = durationMs,
                        intentReason = reason.ifBlank { "Long press $resolvedLabel" },
                    )
                } else {
                    val normX = args["x"].asIntOrNull()
                    val normY = args["y"].asIntOrNull()
                    if (normX == null || normY == null) {
                        UiAction.SpeakOnly("Could not pinpoint target coordinates.")
                    } else {
                        val px = denormalizeCoord(normX, snapshot.screenWidth)
                        val py = denormalizeCoord(normY, snapshot.screenHeight)
                        UiAction.LongPress(
                            x = px,
                            y = py,
                            durationMs = durationMs,
                            intentReason = reason.ifBlank { "Long press target" },
                        )
                    }
                }
            }

            "scroll" -> {
                val dirStr = args["direction"].asStringOrNull()?.trim()?.uppercase(Locale.ROOT)
                val direction = runCatching { ScrollDirection.valueOf(dirStr ?: "DOWN") }
                    .getOrDefault(ScrollDirection.DOWN)
                val fraction = (args["amount_fraction"].asFloatOrNull() ?: 0.55f)
                    .coerceIn(0.15f, 0.90f)
                UiAction.Scroll(
                    direction = direction,
                    amountFraction = fraction,
                    intentReason = reason.ifBlank { "Scroll ${direction.name.lowercase(Locale.ROOT)}" },
                )
            }

            "type_text" -> {
                val text = args["text"].asStringOrNull().orEmpty()
                val submit = args["submit"].asBooleanOrNull() ?: false
                val targetNodeId = args["target_node_id"].asIntOrNull()
                UiAction.TypeText(
                    text = text,
                    submit = submit,
                    targetNodeId = targetNodeId,
                    intentReason = reason.ifBlank { "Enter text" },
                )
            }

            "open_app" -> {
                val appName = args["app_name"].asStringOrNull()?.trim().orEmpty().ifBlank { "App" }
                val deepLink = args["deep_link_uri"].asStringOrNull()?.trim()?.ifBlank { null }
                UiAction.OpenApp(
                    appName = appName,
                    deepLinkUri = deepLink,
                    intentReason = reason.ifBlank { "Open $appName" },
                )
            }

            "go_back" -> UiAction.GoBack(intentReason = reason.ifBlank { "Navigate back" })

            "go_home" -> UiAction.GoHome(intentReason = reason.ifBlank { "Go to Home screen" })

            "wait" -> {
                val seconds = args["seconds"].asDoubleOrNull()
                val explicitMs = args["duration_ms"].asDoubleOrNull()?.roundToLong()
                val rawMs = when {
                    seconds != null -> (seconds * 1000.0).roundToLong()
                    explicitMs != null -> explicitMs
                    else -> 1000L
                }
                val clampedMs = rawMs.coerceIn(300L, 4000L)
                UiAction.Wait(
                    durationMs = clampedMs,
                    intentReason = reason.ifBlank { "Wait for screen to settle" },
                )
            }

            "ask_user" -> {
                val question = args["question"].asStringOrNull()?.trim()
                    ?.ifBlank { reason.ifBlank { "Could you clarify what you would like me to do?" } }
                    ?: reason.ifBlank { "Could you clarify what you would like me to do?" }
                UiAction.AskUser(
                    question = question,
                    intentReason = question,
                )
            }

            "finish_task" -> {
                val summary = args["summary"].asStringOrNull()?.trim()
                    ?.ifBlank { reason.ifBlank { "Task completed." } }
                    ?: reason.ifBlank { "Task completed." }
                UiAction.FinishTask(
                    summary = summary,
                    intentReason = summary,
                )
            }

            "guide_highlight" -> {
                val nodeId = args["node_id"].asIntOrNull()
                val matchedNode = nodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
                val bounds = matchedNode?.bounds ?: UiRect(
                    left = denormalizeCoord(args["left"].asIntOrNull() ?: 250, snapshot.screenWidth),
                    top = denormalizeCoord(args["top"].asIntOrNull() ?: 350, snapshot.screenHeight),
                    right = denormalizeCoord(args["right"].asIntOrNull() ?: 750, snapshot.screenWidth),
                    bottom = denormalizeCoord(args["bottom"].asIntOrNull() ?: 500, snapshot.screenHeight),
                )
                val label = args["label"].asStringOrNull()?.trim()
                    ?.ifBlank { matchedNode?.displayLabel?.let { "Tap $it" } ?: "Tap here" }
                    ?: "Tap here"
                val spokenHint = args["spoken_hint"].asStringOrNull()?.trim()
                    ?.ifBlank { label }
                    ?: label
                UiAction.GuideHighlight(
                    bounds = bounds,
                    label = label,
                    spokenHint = spokenHint,
                    intentReason = reason.ifBlank { "Highlight target for user" },
                )
            }

            "speak_only" -> {
                val msg = args["message"].asStringOrNull()?.trim()
                    ?.ifBlank { "Done." }
                    ?: "Done."
                UiAction.SpeakOnly(message = msg)
            }

            else -> UiAction.SpeakOnly(
                message = reason.ifBlank { "Unsupported action requested: $name" },
            )
        }
    }

    private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

    private fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.asIntOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull

    private fun JsonElement?.asDoubleOrNull(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    private fun JsonElement?.asFloatOrNull(): Float? = (this as? JsonPrimitive)?.floatOrNull

    private fun JsonElement?.asBooleanOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

    private fun denormalizeCoord(normalized: Int, dimension: Int): Int {
        if (dimension <= 0) return 0
        val clamped = normalized.coerceIn(0, 999)
        return ((clamped / 1000.0) * dimension).roundToInt().coerceIn(0, dimension - 1)
    }

    private fun estimateCostUsd(usage: JsonObject?): Double {
        if (usage == null) return DEFAULT_ESTIMATED_CALL_COST_USD
        val promptTokens = usage["prompt_tokens"].asDoubleOrNull() ?: 0.0
        val completionTokens = usage["completion_tokens"].asDoubleOrNull() ?: 0.0
        if (promptTokens <= 0.0 && completionTokens <= 0.0) return DEFAULT_ESTIMATED_CALL_COST_USD
        return (promptTokens / 1_000_000.0) * INPUT_USD_PER_MILLION +
            (completionTokens / 1_000_000.0) * OUTPUT_USD_PER_MILLION
    }

    private class CallTimingTracker : EventListener() {
        @Volatile private var requestSentNs: Long = 0L
        @Volatile private var responseHeadersStartNs: Long = 0L

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            requestSentNs = System.nanoTime()
        }

        override fun responseHeadersStart(call: Call) {
            responseHeadersStartNs = System.nanoTime()
        }

        fun computeSplit(totalMs: Long): Pair<Long, Long> {
            if (requestSentNs > 0L && responseHeadersStartNs >= requestSentNs) {
                val inferenceMs = ((responseHeadersStartNs - requestSentNs) / 1_000_000L)
                    .coerceIn(0L, totalMs)
                val transportMs = (totalMs - inferenceMs).coerceAtLeast(0L)
                return transportMs to inferenceMs
            }
            return totalMs to 0L
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val INPUT_USD_PER_MILLION = 0.50
        private const val OUTPUT_USD_PER_MILLION = 1.50
        private const val DEFAULT_ESTIMATED_CALL_COST_USD = 0.0008

        private val DEFAULT_LOW_REASONING_MODELS = setOf(
            OpenCodeGoModels.DEFAULT_VISION_MODEL,
            OpenCodeGoModels.GPT_VISION_MODEL,
            OpenCodeGoModels.QWEN_VISION_MODEL,
            OpenCodeGoModels.AUDIO_STT_FALLBACK_MODEL,
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
