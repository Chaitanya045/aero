package com.skydive.mobile.core.model

enum class SttBackend(val displayName: String, val shortLabel: String) {
    AUTO_CLOUD_AUDIO("Cloud Voice AI (OpenCode Go)", "Cloud Voice AI"),
    GROQ_WHISPER("Groq Whisper Large v3 Turbo", "Groq Whisper"),
    DEVICE_OFFLINE("On-Device Android Speech", "Device Speech"),
}

data class OpenCodeGoModelSpec(
    val id: String,
    val displayName: String,
    val shortName: String,
    val supportsVision: Boolean,
    val supportsTools: Boolean,
    val supportsAudio: Boolean = false,
    val reasoningEffort: String? = null,
    val roleHint: String,
)

object OpenCodeGoModels {
    const val DEFAULT_BASE_URL = "https://opencode.ai/zen/go/v1"
    const val DEFAULT_VISION_MODEL = "deepseek-v4.1-flash-fast"
    const val GPT_VISION_MODEL = "gpt-6-luna"
    const val QWEN_VISION_MODEL = "qwen3.8-flash"
    const val MULTIMODAL_MODEL = "mimo-v2.6-flash"
    const val AUDIO_STT_MODEL = "mimo-v2.6-pro"
    const val AUDIO_STT_FALLBACK_MODEL = "gemini-4-argon"

    val catalog: List<OpenCodeGoModelSpec> = listOf(
        OpenCodeGoModelSpec(
            id = DEFAULT_VISION_MODEL,
            displayName = "DeepSeek V4.1 Flash Fast",
            shortName = "DeepSeek Flash",
            supportsVision = true,
            supportsTools = true,
            reasoningEffort = "low",
            roleHint = "Fastest agent brain (~2.1s full vision step)",
        ),
        OpenCodeGoModelSpec(
            id = GPT_VISION_MODEL,
            displayName = "GPT-6 Luna",
            shortName = "GPT-6 Luna",
            supportsVision = true,
            supportsTools = true,
            reasoningEffort = "low",
            roleHint = "Reliable OpenAI multi-step vision (~2.4s)",
        ),
        OpenCodeGoModelSpec(
            id = QWEN_VISION_MODEL,
            displayName = "Qwen 3.8 Flash",
            shortName = "Qwen 3.8",
            supportsVision = true,
            supportsTools = true,
            reasoningEffort = "low",
            roleHint = "High-precision mobile GUI grounding",
        ),
        OpenCodeGoModelSpec(
            id = MULTIMODAL_MODEL,
            displayName = "MiMo V2.6 Flash",
            shortName = "MiMo Flash",
            supportsVision = true,
            supportsTools = true,
            supportsAudio = true,
            reasoningEffort = null,
            roleHint = "Native audio + vision multimodal agent",
        ),
    )

    fun specFor(modelId: String): OpenCodeGoModelSpec? = catalog.firstOrNull { it.id == modelId }
}

data class CloudConfig(
    val baseUrl: String = OpenCodeGoModels.DEFAULT_BASE_URL,
    val apiKey: String = "",
    val modelId: String = OpenCodeGoModels.DEFAULT_VISION_MODEL,
    val sttBackend: SttBackend = SttBackend.AUTO_CLOUD_AUDIO,
    val groqApiKey: String = "",
) {
    val isConfigured: Boolean get() = apiKey.isNotBlank()

    override fun toString(): String =
        "CloudConfig(baseUrl='$baseUrl', apiKey='${if (apiKey.isBlank()) "" else "***"}', modelId='$modelId', sttBackend=$sttBackend, groqApiKey='${if (groqApiKey.isBlank()) "" else "***"}')"
}
