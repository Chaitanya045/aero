package com.skydive.mobile.ui

import android.content.Context
import android.content.Intent
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.SessionSnapshot
import kotlinx.coroutines.flow.StateFlow

interface MainAppHost {
    val sessionFlow: StateFlow<SessionSnapshot>
    val configStore: ConfigStore
    fun submitCommand(command: String, allowOwnPackage: Boolean = false)
    fun runDryRunDemo()
    fun setMode(mode: ExecutionMode)
    fun setModel(modelId: String)
    fun hardStop(reason: String)
    fun startScreenCapture(resultCode: Int, data: Intent)
    fun stopScreenCapture()
    fun startVoiceListen()
    suspend fun testOpenCodeGoConnection(): Result<Pair<String, Long>>
    fun refreshSystemStatus()

    /** Optional hooks for biometric / in-app confirmation approval. */
    fun approvePendingConfirm() {}
    fun cancelPendingConfirm() {}
}

fun Context.skydiveHost(): MainAppHost? = applicationContext as? MainAppHost
