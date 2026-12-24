package com.skydive.mobile.core.model

data class OpenCodeGoModelSpec(
    val id: String,
    val displayName: String,
    val supportsVision: Boolean,
    val supportsTools: Boolean,
    val roleHint: String,
)

object OpenCodeGoModels {
    const val DEFAULT_BASE_URL = "https://opencode.ai/zen/go/v1"
    const val DEFAULT_VISION_MODEL = "gpt-6-luna"
    const val FAST_VISION_MODEL = "glm-5.3-flash"
    const val BUDGET_VISION_MODEL = "deepseek-v4.1-flash"
    const val MULTIMODAL_MODEL = "gemini-4-argon"

    val catalog: List<OpenCodeGoModelSpec> = listOf(
        OpenCodeGoModelSpec(
            id = DEFAULT_VISION_MODEL,
            displayName = "GPT-6 Luna (Fastest Vision + Tools)",
            supportsVision = true,
            supportsTools = true,
            roleHint = "Balanced default (~1.15s measured ping)",
        ),
        OpenCodeGoModelSpec(
            id = FAST_VISION_MODEL,
            displayName = "GLM-5.3 Flash (Vision + Video)",
            supportsVision = true,
            supportsTools = true,
            roleHint = "Fast vision & video (~1.38s measured ping)",
        ),
        OpenCodeGoModelSpec(
            id = BUDGET_VISION_MODEL,
            displayName = "DeepSeek V4.1 Flash (Low-Cost Vision)",
            supportsVision = true,
            supportsTools = true,
            roleHint = "Ultra-low cost vision (~1.72s measured ping)",
        ),
        OpenCodeGoModelSpec(
            id = MULTIMODAL_MODEL,
            displayName = "Gemini 4 Argon (Audio + Vision + Video)",
            supportsVision = true,
            supportsTools = true,
            roleHint = "Full multimodal understanding",
        ),
    )
}

data class CloudConfig(
    val baseUrl: String = OpenCodeGoModels.DEFAULT_BASE_URL,
    val apiKey: String = "",
    val modelId: String = OpenCodeGoModels.DEFAULT_VISION_MODEL,
) {
    val isConfigured: Boolean get() = apiKey.isNotBlank()

    override fun toString(): String =
        "CloudConfig(baseUrl='$baseUrl', apiKey='${if (apiKey.isBlank()) "" else "***"}', modelId='$modelId')"
}
