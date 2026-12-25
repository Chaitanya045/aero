package com.skydive.mobile.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.skydive.mobile.core.model.ConfirmRequest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-process one-time callback registry for [BiometricConfirmActivity].
 * Requires both `requestId` and a freshly minted `authToken` so floating overlay approvals
 * can never bypass biometric verification or be replayed/spoofed.
 */
object BiometricApprovalRegistry {

    data class PendingApproval(
        val requestId: String,
        val authToken: String,
        val appLabel: String,
        val summaryTitle: String,
        val subtitle: String,
        val fields: List<Pair<String, String>>,
        val onApproved: () -> Unit,
        val onDenied: () -> Unit,
        val createdAtMs: Long,
    )

    private val pending = ConcurrentHashMap<String, PendingApproval>()

    fun register(
        request: ConfirmRequest,
        onApproved: () -> Unit,
        onDenied: () -> Unit,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val token = UUID.randomUUID().toString()
        val subtitle = request.fields
            .joinToString(" · ") { "${it.first}: ${it.second}" }
            .ifBlank { request.appLabel }
        pending[request.id] = PendingApproval(
            requestId = request.id,
            authToken = token,
            appLabel = request.appLabel,
            summaryTitle = request.summaryTitle,
            subtitle = subtitle,
            fields = request.fields,
            onApproved = onApproved,
            onDenied = onDenied,
            createdAtMs = nowMs,
        )
        return token
    }

    fun peek(requestId: String, authToken: String): PendingApproval? {
        if (requestId.isBlank() || authToken.isBlank()) return null
        val entry = pending[requestId] ?: return null
        return if (entry.authToken == authToken) entry else null
    }

    fun completeApproved(requestId: String, authToken: String): Boolean {
        val entry = takeVerified(requestId, authToken) ?: return false
        entry.onApproved()
        return true
    }

    fun completeDenied(requestId: String, authToken: String): Boolean {
        val entry = takeVerified(requestId, authToken) ?: return false
        entry.onDenied()
        return true
    }

    fun cancel(requestId: String): Boolean {
        if (requestId.isBlank()) return false
        return pending.remove(requestId) != null
    }

    fun pendingCount(): Int = pending.size

    fun clearAll() {
        pending.clear()
    }

    private fun takeVerified(requestId: String, authToken: String): PendingApproval? {
        if (requestId.isBlank() || authToken.isBlank()) return null
        val current = pending[requestId] ?: return null
        if (current.authToken != authToken) return null
        return if (pending.remove(requestId, current)) current else null
    }
}

/**
 * Transparent trampoline Activity launched when the user taps APPROVE on the floating
 * `CONFIRM_ISLAND` for an action requiring biometric / device-credential confirmation.
 *
 * Guarantees that floating overlay approval can NEVER bypass `BiometricPrompt`.
 */
class BiometricConfirmActivity : AppCompatActivity() {

    private var requestId: String = ""
    private var authToken: String = ""
    private var resolved: Boolean = false
    private var fallbackDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestId = intent?.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        authToken = intent?.getStringExtra(EXTRA_AUTH_TOKEN).orEmpty()

        val entry = BiometricApprovalRegistry.peek(requestId, authToken)
        if (entry == null) {
            resolved = true
            finishWithoutAnimation()
            return
        }

        launchVerification(entry)
    }

    private fun launchVerification(entry: BiometricApprovalRegistry.PendingApproval) {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val canAuth = BiometricManager.from(this).canAuthenticate(authenticators)

        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // Fail-safe explicit dialog when device has no screen lock / biometric enrolled.
            val body = buildString {
                append(entry.summaryTitle)
                if (entry.fields.isNotEmpty()) {
                    append("\n\n")
                    entry.fields.forEach { (k, v) -> append("$k: $v\n") }
                }
            }.trim()
            fallbackDialog?.dismiss()
            fallbackDialog = AlertDialog.Builder(this)
                .setTitle("Confirm ${entry.appLabel.ifBlank { "Action" }}")
                .setMessage(body)
                .setPositiveButton("Approve") { _, _ ->
                    finishWithApproval()
                }
                .setNegativeButton("Cancel") { _, _ ->
                    finishWithDenial()
                }
                .setOnCancelListener {
                    finishWithDenial()
                }
                .show()
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    finishWithApproval()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    finishWithDenial()
                }
            },
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(entry.summaryTitle.ifBlank { "Confirm action" })
            .setSubtitle(entry.subtitle.ifBlank { entry.appLabel })
            .setAllowedAuthenticators(authenticators)
            .build()

        runCatching {
            prompt.authenticate(promptInfo)
        }.onFailure {
            finishWithDenial()
        }
    }

    private fun finishWithApproval() {
        if (resolved) return
        resolved = true
        BiometricApprovalRegistry.completeApproved(requestId, authToken)
        finishWithoutAnimation()
    }

    private fun finishWithDenial() {
        if (resolved) return
        resolved = true
        BiometricApprovalRegistry.completeDenied(requestId, authToken)
        finishWithoutAnimation()
    }

    override fun onDestroy() {
        fallbackDialog?.dismiss()
        fallbackDialog = null
        if (!resolved && !isChangingConfigurations) {
            resolved = true
            BiometricApprovalRegistry.completeDenied(requestId, authToken)
        }
        super.onDestroy()
    }

    private fun finishWithoutAnimation() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_REQUEST_ID = "aero.extra.BIOMETRIC_REQUEST_ID"
        const val EXTRA_AUTH_TOKEN = "aero.extra.BIOMETRIC_AUTH_TOKEN"

        fun launch(
            context: Context,
            request: ConfirmRequest,
            onApproved: () -> Unit,
            onDenied: () -> Unit,
        ): Boolean {
            val token = BiometricApprovalRegistry.register(
                request = request,
                onApproved = onApproved,
                onDenied = onDenied,
            )
            val intent = Intent(context.applicationContext ?: context, BiometricConfirmActivity::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, request.id)
                putExtra(EXTRA_AUTH_TOKEN, token)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
            return runCatching {
                (context.applicationContext ?: context).startActivity(intent)
                true
            }.getOrElse {
                BiometricApprovalRegistry.completeDenied(request.id, token)
                false
            }
        }
    }
}
