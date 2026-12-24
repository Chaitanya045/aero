package com.skydive.mobile.ui

import android.content.Context
import android.content.SharedPreferences
import com.skydive.mobile.BuildConfig
import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.SttBackend

class ConfigStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val hasBundledApiKey: Boolean
        get() = BuildConfig.DEFAULT_OPENCODE_GO_API_KEY.isNotBlank()

    val hasUserApiKeyOverride: Boolean
        get() = !prefs.getString(KEY_API_KEY, null).isNullOrBlank()

    var apiKey: String
        get() {
            val saved = prefs.getString(KEY_API_KEY, null)?.trim()
            return if (!saved.isNullOrEmpty()) saved else BuildConfig.DEFAULT_OPENCODE_GO_API_KEY
        }
        set(value) {
            val cleaned = value.trim()
            if (cleaned.isEmpty()) {
                prefs.edit().remove(KEY_API_KEY).apply()
            } else {
                prefs.edit().putString(KEY_API_KEY, cleaned).apply()
            }
        }

    var groqApiKey: String
        get() = prefs.getString(KEY_GROQ_API_KEY, null)?.trim().orEmpty()
        set(value) {
            val cleaned = value.trim()
            if (cleaned.isEmpty()) {
                prefs.edit().remove(KEY_GROQ_API_KEY).apply()
            } else {
                prefs.edit().putString(KEY_GROQ_API_KEY, cleaned).apply()
            }
        }

    var sttBackend: SttBackend
        get() {
            val raw = prefs.getString(KEY_STT_BACKEND, SttBackend.AUTO_CLOUD_AUDIO.name)
            return runCatching { SttBackend.valueOf(raw ?: SttBackend.AUTO_CLOUD_AUDIO.name) }
                .getOrDefault(SttBackend.AUTO_CLOUD_AUDIO)
        }
        set(value) {
            prefs.edit().putString(KEY_STT_BACKEND, value.name).apply()
        }

    var baseUrl: String
        get() {
            val saved = prefs.getString(KEY_BASE_URL, null)?.trim()
            val fallback = BuildConfig.OPENCODE_GO_BASE_URL.ifBlank { OpenCodeGoModels.DEFAULT_BASE_URL }
            return if (!saved.isNullOrEmpty()) saved else fallback
        }
        set(value) {
            val cleaned = value.trim()
            if (cleaned.isEmpty()) {
                prefs.edit().remove(KEY_BASE_URL).apply()
            } else {
                prefs.edit().putString(KEY_BASE_URL, cleaned).apply()
            }
        }

    var modelId: String
        get() {
            val saved = prefs.getString(KEY_MODEL_ID, null)?.trim()
            return if (!saved.isNullOrEmpty() && OpenCodeGoModels.specFor(saved) != null) {
                saved
            } else {
                OpenCodeGoModels.DEFAULT_VISION_MODEL
            }
        }
        set(value) {
            val cleaned = value.trim().ifEmpty { OpenCodeGoModels.DEFAULT_VISION_MODEL }
            prefs.edit().putString(KEY_MODEL_ID, cleaned).apply()
        }

    var executionMode: ExecutionMode
        get() {
            val raw = prefs.getString(KEY_EXECUTION_MODE, ExecutionMode.ACT.name)
            return runCatching { ExecutionMode.valueOf(raw ?: ExecutionMode.ACT.name) }
                .getOrDefault(ExecutionMode.ACT)
        }
        set(value) {
            prefs.edit().putString(KEY_EXECUTION_MODE, value.name).apply()
        }

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()
        }

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()
        }

    var wakeWordName: String
        get() {
            val saved = prefs.getString(KEY_WAKE_WORD_NAME, null)?.trim()
            return if (!saved.isNullOrEmpty()) saved else DEFAULT_WAKE_WORD
        }
        set(value) {
            val cleaned = value.trim().take(24)
            if (cleaned.isEmpty()) {
                prefs.edit().remove(KEY_WAKE_WORD_NAME).apply()
            } else {
                prefs.edit().putString(KEY_WAKE_WORD_NAME, cleaned).apply()
            }
        }

    fun clearApiKeyOverride() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    fun currentCloudConfig(): CloudConfig = CloudConfig(
        baseUrl = baseUrl,
        apiKey = apiKey,
        modelId = modelId,
        sttBackend = sttBackend,
        groqApiKey = groqApiKey,
    )

    companion object {
        private const val PREFS_NAME = "skydive_config"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_STT_BACKEND = "stt_backend"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_EXECUTION_MODE = "execution_mode"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_WORD_NAME = "wake_word_name"
        const val DEFAULT_WAKE_WORD = "Aero"
    }
}
