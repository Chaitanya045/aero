package com.skydive.mobile.ui.components

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Dual-edge tactile haptic engine across Android API 28–36.
 * Respects system silent mode and per-view haptic opt-out, never uses deprecated
 * FLAG_IGNORE_GLOBAL_SETTING on API 33+, and falls back safely to performHapticFeedback.
 */
object AeroHaptics {

    private fun canVibrate(view: View): Boolean {
        if (!view.isHapticFeedbackEnabled) return false
        val audio = view.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return audio == null || audio.ringerMode != AudioManager.RINGER_MODE_SILENT
    }

    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    fun buttonDown(view: View) {
        if (!canVibrate(view)) return
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_PRESS)
    }

    fun buttonUp(view: View) {
        if (!canVibrate(view)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_RELEASE)
        } else {
            val ok = runCatching {
                vibrator(view.context)?.vibrate(VibrationEffect.createOneShot(8L, 60))
                true
            }.getOrDefault(false)
            if (!ok) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    fun toggle(view: View, checked: Boolean) {
        if (!canVibrate(view)) return
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                view.performHapticFeedback(
                    if (checked) HapticFeedbackConstants.TOGGLE_ON
                    else HapticFeedbackConstants.TOGGLE_OFF,
                )
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val vib = vibrator(view.context)
                val prim = if (checked) {
                    VibrationEffect.Composition.PRIMITIVE_CLICK
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                } else {
                    VibrationEffect.Composition.PRIMITIVE_TICK
                }
                val vibrated = if (vib != null && vib.areAllPrimitivesSupported(prim)) {
                    runCatching {
                        vib.vibrate(
                            VibrationEffect.startComposition()
                                .addPrimitive(prim, if (checked) 0.75f else 0.45f)
                                .compose(),
                        )
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!vibrated) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }

            else -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    fun tick(view: View) {
        if (!canVibrate(view)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    fun confirmSuccess(view: View) {
        if (!canVibrate(view)) return
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val vib = vibrator(view.context)
                val rise = VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
                val click = VibrationEffect.Composition.PRIMITIVE_CLICK
                val vibrated = if (vib != null && vib.areAllPrimitivesSupported(rise, click)) {
                    runCatching {
                        vib.vibrate(
                            VibrationEffect.startComposition()
                                .addPrimitive(rise, 0.55f)
                                .addPrimitive(click, 0.90f, 45)
                                .compose(),
                        )
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!vibrated) {
                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            }

            else -> {
                val vibrated = runCatching {
                    vibrator(view.context)?.vibrate(
                        VibrationEffect.createWaveform(longArrayOf(0L, 14L, 50L, 20L), -1),
                    )
                    true
                }.getOrDefault(false)
                if (!vibrated) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
        }
    }

    fun rejectError(view: View) {
        if (!canVibrate(view)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
        } else {
            val vibrated = runCatching {
                vibrator(view.context)?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0L, 18L, 35L, 18L, 35L, 24L), -1),
                )
                true
            }.getOrDefault(false)
            if (!vibrated) {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    fun islandMorph(view: View, expanding: Boolean) {
        if (!canVibrate(view)) return
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val vib = vibrator(view.context)
                val prim = if (expanding) {
                    VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
                } else {
                    VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
                }
                val vibrated = if (vib != null && vib.areAllPrimitivesSupported(prim)) {
                    runCatching {
                        vib.vibrate(
                            VibrationEffect.startComposition()
                                .addPrimitive(prim, if (expanding) 0.58f else 0.42f)
                                .compose(),
                        )
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!vibrated) {
                    view.performHapticFeedback(
                        if (expanding) HapticFeedbackConstants.GESTURE_START
                        else HapticFeedbackConstants.GESTURE_END,
                    )
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                view.performHapticFeedback(
                    if (expanding) HapticFeedbackConstants.GESTURE_START
                    else HapticFeedbackConstants.GESTURE_END,
                )
            }

            else -> {
                val vibrated = runCatching {
                    vibrator(view.context)?.vibrate(
                        VibrationEffect.createOneShot(if (expanding) 12L else 8L, if (expanding) 95 else 70),
                    )
                    true
                }.getOrDefault(false)
                if (!vibrated) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
        }
    }
}
