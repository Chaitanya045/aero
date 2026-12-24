package com.skydive.mobile.system

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal headless IME used for atomic Unicode / emoji text injection without
 * popping up an on-screen software keyboard over the target application.
 */
class SkydiveImeService : InputMethodService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onEvaluateInputViewShown(): Boolean = false

    override fun onEvaluateFullscreenMode(): Boolean = false

    companion object {
        private const val MAIN_THREAD_TIMEOUT_MS = 500L

        @Volatile
        var instance: SkydiveImeService? = null

        fun isActive(): Boolean = instance != null

        fun hasInputConnection(): Boolean = instance?.currentInputConnection != null

        fun commitAtomicText(text: String, submit: Boolean): Boolean {
            val mainLooper = Looper.getMainLooper()
            if (mainLooper == null || Looper.myLooper() == mainLooper) {
                return commitAtomicTextOnMain(text, submit)
            }

            val result = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val posted = Handler(mainLooper).post {
                try {
                    result.set(commitAtomicTextOnMain(text, submit))
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) return false
            return runCatching {
                latch.await(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS) && result.get()
            }.getOrDefault(false)
        }

        private fun commitAtomicTextOnMain(text: String, submit: Boolean): Boolean {
            val service = instance ?: return false
            val inputConnection = service.currentInputConnection ?: return false

            val committed = runCatching {
                inputConnection.beginBatchEdit()
                try {
                    inputConnection.commitText(text, 1)
                } finally {
                    inputConnection.endBatchEdit()
                }
            }.getOrDefault(false)

            if (!committed) return false

            if (submit) {
                runCatching {
                    val editorAction = service.currentInputEditorInfo
                        ?.imeOptions
                        ?.and(EditorInfo.IME_MASK_ACTION)
                        ?: EditorInfo.IME_ACTION_NONE

                    val submittedViaAction = when (editorAction) {
                        EditorInfo.IME_ACTION_SEND,
                        EditorInfo.IME_ACTION_SEARCH,
                        EditorInfo.IME_ACTION_GO,
                        EditorInfo.IME_ACTION_DONE,
                        EditorInfo.IME_ACTION_NEXT,
                        -> inputConnection.performEditorAction(editorAction)
                        else -> false
                    }

                    if (!submittedViaAction) {
                        val sentFallback = inputConnection.performEditorAction(EditorInfo.IME_ACTION_SEND) ||
                            inputConnection.performEditorAction(EditorInfo.IME_ACTION_SEARCH)
                        if (!sentFallback) {
                            inputConnection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                            inputConnection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                        }
                    }
                }
            }
            return true
        }
    }
}
