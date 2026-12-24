package com.skydive.mobile.system

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiRect
import java.util.concurrent.atomic.AtomicLong

/**
 * Concrete Android implementation of [DeviceDriver] bridging Accessibility eyes/hands,
 * MediaProjection screenshots, ToolCUA Intent shortcuts, VoiceCoordinator, and overlays.
 */
class AndroidDeviceDriver(
    private val context: Context,
    private val intentShortcutRunner: IntentShortcutRunner = IntentShortcutRunner(context.applicationContext ?: context),
    private val voiceCoordinator: AudioCoordinator = VoiceCoordinator(context.applicationContext ?: context),
    private val overlayRenderer: OverlayRenderer? = null,
) : DeviceDriver {

    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generationCounter = AtomicLong(0L)

    override suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
        val generation = generationCounter.incrementAndGet()
        val (screenWidth, screenHeight) = readDisplayDimensions()

        val (packageName, nodes, hasSensitiveNode) =
            SkydiveAccessibilityService.instance?.captureUiNodes()
                ?: Triple("", emptyList(), false)

        val latestFrame = ScreenCaptureService.latestFrame()
        val meanLuma = latestFrame?.meanLuma
        val isSecureFrame = meanLuma != null && meanLuma < SECURE_LUMA_THRESHOLD
        val isSecureScreen = hasSensitiveNode || isSecureFrame

        val jpegBytes = if (includeScreenshot && !isSecureScreen) {
            latestFrame?.jpegBytes?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val overlayBounds = activeOverlayRenderer()?.currentInteractiveBounds().orEmpty()

        return ScreenSnapshot(
            generation = generation,
            timestampMs = System.currentTimeMillis(),
            packageName = packageName,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            nodes = nodes,
            jpegBytes = jpegBytes,
            meanLuma = meanLuma,
            isSecureScreen = isSecureScreen,
            overlayExclusionBounds = overlayBounds,
        )
    }

    override suspend fun executeAction(action: UiAction): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val service = SkydiveAccessibilityService.instance

        return when (action) {
            is UiAction.Tap -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    service.performTap(action.x, action.y)
                }
            }

            is UiAction.LongPress -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    service.performTap(action.x, action.y, action.durationMs)
                }
            }

            is UiAction.Swipe -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    service.performSwipe(
                        startX = action.startX,
                        startY = action.startY,
                        endX = action.endX,
                        endY = action.endY,
                        durationMs = action.durationMs,
                    )
                }
            }

            is UiAction.Scroll -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    val (w, h) = readDisplayDimensions()
                    val fraction = action.amountFraction.coerceIn(0.15f, 0.85f)
                    val cx = w / 2
                    val cy = h / 2
                    val dy = ((h * fraction) / 2f).toInt().coerceAtLeast(40)
                    val dx = ((w * fraction) / 2f).toInt().coerceAtLeast(40)

                    val (sx, sy, ex, ey) = when (action.direction) {
                        ScrollDirection.DOWN -> listOf(cx, (cy + dy).coerceAtMost(h - 20), cx, (cy - dy).coerceAtLeast(20))
                        ScrollDirection.UP -> listOf(cx, (cy - dy).coerceAtLeast(20), cx, (cy + dy).coerceAtMost(h - 20))
                        ScrollDirection.RIGHT -> listOf((cx + dx).coerceAtMost(w - 20), cy, (cx - dx).coerceAtLeast(20), cy)
                        ScrollDirection.LEFT -> listOf((cx - dx).coerceAtLeast(20), cy, (cx + dx).coerceAtMost(w - 20), cy)
                    }
                    service.performSwipe(sx, sy, ex, ey, DEFAULT_SCROLL_DURATION_MS)
                }
            }

            is UiAction.TypeText -> {
                if (service == null) {
                    // Still allow headless IME commit if active even if accessibility service isn't bound.
                    if (SkydiveImeService.isActive() && SkydiveImeService.commitAtomicText(action.text, action.submit)) {
                        ActionResult(true, "Committed text via headless IME", elapsedSince(startedAt))
                    } else {
                        accessibilityUnavailableResult(startedAt)
                    }
                } else {
                    service.performTypeText(action.text, action.submit, action.targetNodeId)
                }
            }

            is UiAction.OpenApp -> {
                intentShortcutRunner.openApp(action.appName, action.deepLinkUri)
            }

            is UiAction.GoBack -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    val ok = service.performBack()
                    ActionResult(
                        succeeded = ok,
                        message = if (ok) "Navigated back" else "Back action failed",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }

            is UiAction.GoHome -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    val ok = service.performHome()
                    ActionResult(
                        succeeded = ok,
                        message = if (ok) "Navigated to Home screen" else "Home action failed",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }

            is UiAction.GuideHighlight -> {
                showGuideHighlight(action.bounds, action.label, action.spokenHint)
                if (action.spokenHint.isNotBlank()) {
                    speakFeedback(action.spokenHint)
                }
                ActionResult(
                    succeeded = true,
                    message = "Highlighted ${action.label}",
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            is UiAction.SpeakOnly -> {
                speakFeedback(action.message)
                ActionResult(
                    succeeded = true,
                    message = action.message,
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            is UiAction.Stop -> {
                abortAllGestures()
                clearOverlays()
                ActionResult(
                    succeeded = true,
                    message = action.reason,
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }
    }

    override fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String) {
        runOnMain {
            activeOverlayRenderer()?.showGuideHighlight(bounds, label, spokenHint)
        }
    }

    override fun showDryRunPreview(bounds: UiRect, label: String) {
        runOnMain {
            activeOverlayRenderer()?.showDryRunPreview(bounds, label)
        }
    }

    override fun clearOverlays() {
        runOnMain {
            activeOverlayRenderer()?.clearHighlights()
        }
    }

    override fun speakFeedback(text: String) {
        voiceCoordinator.speak(text)
    }

    override fun abortAllGestures() {
        SkydiveAccessibilityService.instance?.abortAllGestures()
        voiceCoordinator.stopSpeaking()
    }

    private fun activeOverlayRenderer(): OverlayRenderer? =
        overlayRenderer ?: SkydiveAccessibilityService.overlayRenderer

    private fun readDisplayDimensions(): Pair<Int, Int> {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        if (wm != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
        val dm = appContext.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun accessibilityUnavailableResult(startedAtMs: Long): ActionResult = ActionResult(
        succeeded = false,
        message = "Skydive Accessibility Service is not connected",
        dispatchMs = elapsedSince(startedAtMs),
    )

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun elapsedSince(startedAtMs: Long): Long =
        (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)

    companion object {
        private const val SECURE_LUMA_THRESHOLD = 2.0
        private const val DEFAULT_SCROLL_DURATION_MS = 320L
    }
}
