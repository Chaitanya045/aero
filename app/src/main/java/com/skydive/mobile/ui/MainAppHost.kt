package com.skydive.mobile.ui

import android.content.Context
import android.content.Intent
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.core.model.SttBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

interface MainAppHost {
    val sessionFlow: StateFlow<SessionSnapshot>
    val micRmsFlow: StateFlow<Float>
        get() = MutableStateFlow(0f)
    val configStore: ConfigStore
    fun submitCommand(command: String, allowOwnPackage: Boolean = false)
    fun steer(instruction: String, allowOwnPackage: Boolean = false) {
        submitCommand(instruction, allowOwnPackage)
    }
    fun runDryRunDemo()
    fun setMode(mode: ExecutionMode)
    fun setModel(modelId: String)
    fun setSttBackend(backend: SttBackend) {}
    fun setWakeWordConfig(enabled: Boolean, name: String) {}
    fun hardStop(reason: String)
    fun startScreenCapture(resultCode: Int, data: Intent)
    fun stopScreenCapture()
    fun startVoiceListen()
    fun stopVoiceListen() {}
    suspend fun testOpenCodeGoConnection(): Result<Pair<String, Long>>
    fun refreshSystemStatus()
    fun onMainActivityForegroundChanged() {}

    /** Optional hooks for biometric / in-app confirmation approval. */
    fun approvePendingConfirm() {}
    fun cancelPendingConfirm() {}
}

fun Context.skydiveHost(): MainAppHost? = applicationContext as? MainAppHost
