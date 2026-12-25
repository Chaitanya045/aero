package com.skydive.mobile.ui

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import com.skydive.mobile.BuildConfig
import com.skydive.mobile.core.model.CloudConfig
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.SttBackend
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pluggable symmetric key provider for [SecretBox], enabling hardware-backed AndroidKeyStore
 * on devices and deterministic real AES-256-GCM testing on pure JVM without Android framework.
 */
interface SecretKeyProvider {
    fun getOrCreateKey(): SecretKey
    fun resetKey(): SecretKey = getOrCreateKey()
}

/**
 * Android Keystore backed 256-bit AES/GCM key provider (API 28+, zero external Gradle deps).
 */
class AndroidKeyStoreSecretKeyProvider(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SecretKeyProvider {
    private val keyLock = Any()

    override fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return@synchronized existing
        generateNewKey()
    }

    override fun resetKey(): SecretKey = synchronized(keyLock) {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        }
        generateNewKey()
    }

    private fun generateNewKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "aero_config_secret_v1"
    }
}

/**
 * In-memory JCE AES-256 key provider used automatically on JVM unit tests when AndroidKeyStore
 * is absent.
 */
class EphemeralAesKeyProvider(
    private val presetKey: SecretKey? = null,
) : SecretKeyProvider {
    @Volatile
    private var cachedKey: SecretKey? = presetKey

    override fun getOrCreateKey(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also {
                cachedKey = it
            }
        }
    }

    override fun resetKey(): SecretKey = synchronized(this) {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also {
            cachedKey = it
        }
    }
}

/**
 * Structured outcome of [SecretBox.decryptDetailed] allowing callers to purge stale ciphertext
 * when the backing key was permanently invalidated or the GCM authentication tag fails.
 */
sealed interface SecretDecryptResult {
    data class Success(val plaintext: String) : SecretDecryptResult
    data class PermanentlyInvalid(val cause: Throwable?) : SecretDecryptResult
    data class Failed(val cause: Throwable?) : SecretDecryptResult
}

/**
 * Lightweight AES-256-GCM authenticated encryption box (~90 LOC, zero extra Gradle deps).
 * Uses Keystore/JCE-generated fresh 12-byte IVs per write and 128-bit authentication tags.
 * Payload format: `v1:gcm:<base64_iv>:<base64_ciphertext_and_tag>`.
 */
class SecretBox(
    private val keyProvider: SecretKeyProvider = defaultKeyProvider(),
) {
    fun isEncrypted(raw: String?): Boolean = raw != null && raw.startsWith(PREFIX_V1_GCM)

    fun encrypt(plaintext: String): String {
        return try {
            encryptWithKey(plaintext, keyProvider.getOrCreateKey())
        } catch (err: Throwable) {
            if (!isRecoverableKeyCorruption(err)) throw err
            val freshKey = keyProvider.resetKey()
            encryptWithKey(plaintext, freshKey)
        }
    }

    fun decrypt(payload: String): String? =
        (decryptDetailed(payload) as? SecretDecryptResult.Success)?.plaintext

    fun decryptDetailed(payload: String): SecretDecryptResult {
        if (!isEncrypted(payload)) return SecretDecryptResult.Failed(null)
        return try {
            val body = payload.removePrefix(PREFIX_V1_GCM)
            val sep = body.indexOf(':')
            if (sep <= 0 || sep >= body.lastIndex) return SecretDecryptResult.PermanentlyInvalid(null)
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(body.substring(0, sep))
            val ciphertext = decoder.decode(body.substring(sep + 1))
            if (iv.size != GCM_IV_BYTES || ciphertext.size < GCM_TAG_BYTES) {
                return SecretDecryptResult.PermanentlyInvalid(null)
            }
            val key = keyProvider.getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            SecretDecryptResult.Success(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
        } catch (err: Throwable) {
            if (isPermanentInvalidation(err) || err is IllegalArgumentException) {
                SecretDecryptResult.PermanentlyInvalid(err)
            } else {
                SecretDecryptResult.Failed(err)
            }
        }
    }

    private fun encryptWithKey(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return "$PREFIX_V1_GCM${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
    }

    private fun isRecoverableKeyCorruption(err: Throwable): Boolean =
        err is KeyPermanentlyInvalidatedException ||
            err is InvalidKeyException ||
            err is UnrecoverableKeyException ||
            err is KeyStoreException ||
            err is ProviderException ||
            err is GeneralSecurityException

    private fun isPermanentInvalidation(err: Throwable): Boolean =
        err is AEADBadTagException ||
            err is KeyPermanentlyInvalidatedException ||
            err is InvalidKeyException ||
            err is UnrecoverableKeyException

    companion object {
        const val PREFIX_V1_GCM = "v1:gcm:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16

        fun defaultKeyProvider(): SecretKeyProvider {
            val hasAndroidKeyStore = runCatching {
                KeyStore.getInstance(AndroidKeyStoreSecretKeyProvider.ANDROID_KEYSTORE).load(null)
                true
            }.getOrDefault(false)
            return if (hasAndroidKeyStore) {
                AndroidKeyStoreSecretKeyProvider()
            } else {
                EphemeralAesKeyProvider()
            }
        }
    }
}

class ConfigStore(
    private val prefs: SharedPreferences,
    private val secretBox: SecretBox = SecretBox(),
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        secretBox = SecretBox(),
    )

    val hasBundledApiKey: Boolean
        get() = BuildConfig.DEFAULT_OPENCODE_GO_API_KEY.isNotBlank()

    val hasUserApiKeyOverride: Boolean
        get() = readSecret(KEY_API_KEY).isNotBlank()

    var apiKey: String
        get() {
            val saved = readSecret(KEY_API_KEY)
            return if (saved.isNotEmpty()) saved else BuildConfig.DEFAULT_OPENCODE_GO_API_KEY
        }
        set(value) {
            writeSecret(KEY_API_KEY, value)
        }

    var groqApiKey: String
        get() = readSecret(KEY_GROQ_API_KEY)
        set(value) {
            writeSecret(KEY_GROQ_API_KEY, value)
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

    private fun readSecret(key: String): String {
        val raw = prefs.getString(key, null)?.trim()
        if (raw.isNullOrEmpty()) return ""
        if (secretBox.isEncrypted(raw)) {
            return when (val outcome = secretBox.decryptDetailed(raw)) {
                is SecretDecryptResult.Success -> outcome.plaintext.trim()
                is SecretDecryptResult.PermanentlyInvalid -> {
                    prefs.edit().remove(key).apply()
                    runCatching {
                        Log.w(TAG, "Cleared undecryptable stale ciphertext for $key", outcome.cause)
                    }
                    ""
                }
                is SecretDecryptResult.Failed -> {
                    runCatching {
                        Log.w(TAG, "Failed to decrypt secret for $key", outcome.cause)
                    }
                    ""
                }
            }
        }
        // Transparent one-time migration of legacy plaintext secret in SharedPreferences.
        runCatching { secretBox.encrypt(raw) }
            .onSuccess { encrypted -> prefs.edit().putString(key, encrypted).apply() }
            .onFailure { err ->
                runCatching {
                    Log.w(TAG, "Deferred legacy secret migration for $key due to encryption error", err)
                }
            }
        return raw
    }

    private fun writeSecret(key: String, value: String) {
        val cleaned = value.trim()
        if (cleaned.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val encrypted = runCatching { secretBox.encrypt(cleaned) }.getOrElse { err ->
            // Fail closed: NEVER persist plaintext API keys when encryption fails.
            runCatching {
                Log.w(TAG, "Refusing to persist plaintext secret for $key after encryption failure", err)
            }
            return
        }
        prefs.edit().putString(key, encrypted).apply()
    }

    companion object {
        private const val TAG = "ConfigStore"
        private const val PREFS_NAME = "skydive_config"
        const val KEY_API_KEY = "api_key"
        const val KEY_GROQ_API_KEY = "groq_api_key"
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
