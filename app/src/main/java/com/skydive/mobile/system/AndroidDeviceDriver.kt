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
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.safety.PiiRedactor
import com.skydive.mobile.core.safety.RedactedSnapshot
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong

/**
 * Concrete Android implementation of [DeviceDriver] bridging Accessibility eyes/hands,
 * API 30+ `takeScreenshot()` + MediaProjection fallback, single-pass PII-masked SoM vision,
 * atomic overlay suspension, ToolCUA Intent shortcuts, VoiceCoordinator, and overlays.
 */
class AndroidDeviceDriver(
    private val context: Context,
    private val intentShortcutRunner: IntentShortcutRunner = IntentShortcutRunner(context.applicationContext ?: context),
    private val voiceCoordinator: AudioCoordinator = VoiceCoordinator(context.applicationContext ?: context),
    private val overlayRenderer: OverlayRenderer? = null,
    private val piiRedactor: PiiRedactor = PiiRedactor(),
) : DeviceDriver {

    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var packageBeforeLastAction: String? = null

    @Volatile
    private var lastCapturedNodes: List<UiNode> = emptyList()

    override suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
        val generation = generationCounter.incrementAndGet()
        val (screenWidth, screenHeight) = readDisplayDimensions()
        val service = SkydiveAccessibilityService.instance

        val hierarchy = service?.captureUiHierarchy(screenWidth, screenHeight)
            ?: CapturedHierarchy(packageName = "", nodes = emptyList(), hasSensitiveNode = false)
        lastCapturedNodes = hierarchy.nodes

        val overlayBounds = activeOverlayRenderer()?.currentInteractiveBounds().orEmpty()
        val baseSnapshot = ScreenSnapshot(
            generation = generation,
            timestampMs = System.currentTimeMillis(),
            packageName = hierarchy.packageName,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            nodes = hierarchy.nodes,
            isSecureScreen = hierarchy.hasSensitiveNode,
            overlayExclusionBounds = overlayBounds,
            degraded = hierarchy.degraded,
        )

        val redacted = piiRedactor.redact(baseSnapshot)
        val latestProjectionFrame = ScreenCaptureService.latestFrame()
        var meanLuma: Double? = latestProjectionFrame?.meanLuma
        var frameHash: Long? = latestProjectionFrame?.frameHash
        var isSecureScreen = hierarchy.hasSensitiveNode ||
            (meanLuma != null && meanLuma < SECURE_LUMA_THRESHOLD)

        val jpegBytes = if (includeScreenshot && !isSecureScreen) {
            val visual = captureSinglePassVisualInternal(
                service = service,
                nodes = redacted.snapshot.nodes,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                overlayBounds = overlayBounds,
                piiRedactionRects = redacted.redactionRects,
            )
            if (visual.secureBlocked) {
                isSecureScreen = true
                null
            } else {
                visual.meanLuma?.let { meanLuma = it }
                visual.frameHash?.let { frameHash = it }
                visual.jpegBytes
            }
        } else {
            null
        }

        return redacted.snapshot.copy(
            jpegBytes = jpegBytes,
            meanLuma = meanLuma,
            frameHash = frameHash,
            isSecureScreen = isSecureScreen,
            piiRedactionRects = redacted.redactionRects,
        )
    }

    override suspend fun captureOnDemandVisual(snapshot: ScreenSnapshot?): ByteArray? =
        captureOnDemandVisual(snapshot, emptyList())

    override suspend fun captureOnDemandVisual(
        snapshot: ScreenSnapshot?,
        redactionRects: List<UiRect>,
    ): ByteArray? {
        val service = SkydiveAccessibilityService.instance
        if (snapshot?.isSecureScreen == true) return null

        val (redacted, combinedRects) = resolveOnDemandRedactionRects(
            snapshot = snapshot,
            callerRedactionRects = redactionRects,
        )
        val screenWidth = redacted.snapshot.screenWidth.coerceAtLeast(1)
        val screenHeight = redacted.snapshot.screenHeight.coerceAtLeast(1)
        val overlayBounds = activeOverlayRenderer()?.currentInteractiveBounds().orEmpty()
        val outcome = captureSinglePassVisualInternal(
            service = service,
            nodes = redacted.snapshot.nodes,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            overlayBounds = overlayBounds,
            piiRedactionRects = combinedRects,
        )
        return if (outcome.secureBlocked) null else outcome.jpegBytes
    }

    internal fun resolveOnDemandRedactionRects(
        snapshot: ScreenSnapshot?,
        callerRedactionRects: List<UiRect> = emptyList(),
    ): Pair<RedactedSnapshot, List<UiRect>> {
        val service = SkydiveAccessibilityService.instance
        val (screenWidth, screenHeight) = if (snapshot != null && snapshot.screenWidth > 0 && snapshot.screenHeight > 0) {
            snapshot.screenWidth to snapshot.screenHeight
        } else {
            readDisplayDimensions()
        }
        val nodes = snapshot?.nodes ?: lastCapturedNodes
        val tempSnapshot = snapshot ?: ScreenSnapshot(
            generation = generationCounter.get(),
            timestampMs = System.currentTimeMillis(),
            packageName = service?.currentForegroundPackage().orEmpty(),
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            nodes = nodes,
        )
        val redacted = piiRedactor.redact(tempSnapshot)
        val combinedRects = (
            redacted.redactionRects +
                snapshot?.piiRedactionRects.orEmpty() +
                callerRedactionRects
            ).distinct()
        return redacted to combinedRects
    }

    override suspend fun hideKeyboard(): Boolean =
        SkydiveAccessibilityService.instance?.hideKeyboard() ?: false

    override suspend fun refreshWebView(): Boolean =
        SkydiveAccessibilityService.instance?.refreshWebView() ?: false

    override suspend fun clickNode(nodeId: Int): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val service = SkydiveAccessibilityService.instance ?: return accessibilityUnavailableResult(startedAt)
        return withOverlaySuspendedIfAttached {
            service.clickNode(nodeId)
        }
    }

    override suspend fun scrollNode(nodeId: Int, direction: ScrollDirection): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val service = SkydiveAccessibilityService.instance ?: return accessibilityUnavailableResult(startedAt)
        return withOverlaySuspendedIfAttached {
            service.scrollNode(nodeId = nodeId, direction = direction, allowGestureFallback = true)
        }
    }

    override fun listTopAppNames(limit: Int): List<String> =
        intentShortcutRunner.listTopAppNames(limit)

    override suspend fun waitForUiSettle(action: UiAction) {
        val service = SkydiveAccessibilityService.instance
        when (action) {
            is UiAction.OpenApp,
            is UiAction.GoHome,
            -> {
                val prevPkg = packageBeforeLastAction?.takeIf { it.isNotBlank() }
                if (service != null) {
                    service.waitForUiSettle(
                        minWaitMs = 450L,
                        quietWindowMs = 400L,
                        maxWaitMs = 2_600L,
                        expectPackageChangeFrom = prevPkg,
                    )
                } else {
                    delay(600L)
                }
            }

            is UiAction.Tap,
            is UiAction.ClickNode,
            is UiAction.LongPress,
            is UiAction.GoBack,
            -> {
                if (service != null) {
                    service.waitForUiSettle(
                        minWaitMs = 220L,
                        quietWindowMs = 320L,
                        maxWaitMs = 1_600L,
                    )
                } else {
                    delay(300L)
                }
            }

            is UiAction.Scroll,
            is UiAction.ScrollNode,
            is UiAction.Swipe,
            -> {
                if (service != null) {
                    service.waitForUiSettle(
                        minWaitMs = 260L,
                        quietWindowMs = 300L,
                        maxWaitMs = 1_300L,
                    )
                } else {
                    delay(320L)
                }
            }

            is UiAction.TypeText -> {
                if (service != null) {
                    service.waitForUiSettle(
                        minWaitMs = 180L,
                        quietWindowMs = 280L,
                        maxWaitMs = 1_100L,
                    )
                } else {
                    delay(240L)
                }
            }

            is UiAction.HideKeyboard,
            is UiAction.RefreshWebView,
            -> {
                if (service != null) {
                    service.waitForUiSettle(
                        minWaitMs = 150L,
                        quietWindowMs = 220L,
                        maxWaitMs = 800L,
                    )
                } else {
                    delay(180L)
                }
            }

            is UiAction.Wait,
            is UiAction.Remember,
            is UiAction.FinishTask,
            is UiAction.AskUser,
            is UiAction.SpeakOnly,
            is UiAction.GuideHighlight,
            is UiAction.Stop,
            -> Unit
        }
    }

    override suspend fun executeAction(
        action: UiAction,
        userConfirmed: Boolean,
        biometricVerified: Boolean,
    ): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val service = SkydiveAccessibilityService.instance

        packageBeforeLastAction = if (action is UiAction.OpenApp || action is UiAction.GoHome) {
            service?.currentForegroundPackage()?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        return when (action) {
            is UiAction.Tap -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    withOverlaySuspendedIfAttached {
                        service.performTap(action.x, action.y, nodeId = action.nodeId)
                    }
                }
            }

            is UiAction.ClickNode -> {
                clickNode(action.nodeId)
            }

            is UiAction.LongPress -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    withOverlaySuspendedIfAttached {
                        service.performTap(action.x, action.y, action.durationMs)
                    }
                }
            }

            is UiAction.Swipe -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    withOverlaySuspendedIfAttached {
                        service.performSwipe(
                            startX = action.startX,
                            startY = action.startY,
                            endX = action.endX,
                            endY = action.endY,
                            durationMs = action.durationMs,
                        )
                    }
                }
            }

            is UiAction.Scroll -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    withOverlaySuspendedIfAttached {
                        service.swipeSmart(
                            direction = action.direction,
                            amountFraction = action.amountFraction,
                            nodes = lastCapturedNodes,
                            durationMs = DEFAULT_SCROLL_DURATION_MS,
                        )
                    }
                }
            }

            is UiAction.ScrollNode -> {
                scrollNode(action.nodeId, action.direction)
            }

            is UiAction.TypeText -> {
                if (service == null) {
                    if (SkydiveImeService.isActive() && SkydiveImeService.commitAtomicText(action.text, action.submit)) {
                        ActionResult(true, "Committed text via headless IME", elapsedSince(startedAt))
                    } else {
                        accessibilityUnavailableResult(startedAt)
                    }
                } else {
                    service.typeInto(action.text, action.submit, action.targetNodeId)
                }
            }

            is UiAction.HideKeyboard -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    val ok = hideKeyboard()
                    ActionResult(
                        succeeded = ok,
                        message = if (ok) "Hid on-screen keyboard" else "Could not hide keyboard",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }

            is UiAction.RefreshWebView -> {
                if (service == null) {
                    accessibilityUnavailableResult(startedAt)
                } else {
                    val ok = refreshWebView()
                    ActionResult(
                        succeeded = ok,
                        message = if (ok) "Refreshed web content" else "Could not refresh web content",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }
            }

            is UiAction.Remember -> {
                ActionResult(
                    succeeded = true,
                    message = "Saved working note: ${action.note.take(80)}",
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            is UiAction.OpenApp -> {
                intentShortcutRunner.openApp(
                    appName = action.appName,
                    deepLinkUri = action.deepLinkUri,
                    userConfirmed = userConfirmed,
                    biometricVerified = biometricVerified,
                )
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

            is UiAction.Wait -> {
                val safeWait = action.durationMs.coerceIn(250L, 4_000L)
                delay(safeWait)
                ActionResult(
                    succeeded = true,
                    message = action.intentReason.ifBlank { "Waited ${safeWait}ms for screen to settle" },
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            is UiAction.AskUser -> {
                if (action.question.isNotBlank()) {
                    speakFeedback(action.question)
                }
                ActionResult(
                    succeeded = true,
                    message = action.question.ifBlank { "Waiting for user reply" },
                    dispatchMs = elapsedSince(startedAt),
                )
            }

            is UiAction.FinishTask -> {
                if (action.summary.isNotBlank()) {
                    speakFeedback(action.summary)
                }
                ActionResult(
                    succeeded = true,
                    message = action.summary.ifBlank { "Task completed" },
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

    private data class VisualCaptureOutcome(
        val jpegBytes: ByteArray?,
        val meanLuma: Double? = null,
        val frameHash: Long? = null,
        val secureBlocked: Boolean = false,
    )

    private suspend fun captureSinglePassVisualInternal(
        service: SkydiveAccessibilityService?,
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        overlayBounds: List<UiRect>,
        piiRedactionRects: List<UiRect>,
    ): VisualCaptureOutcome {
        // Primary on API 30+: AccessibilityService.takeScreenshot() inside atomic overlay suspension.
        if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val screenshotOutcome = withOverlaySuspendedIfAttached {
                service.takeScreenshotBitmap(waitForThrottle = true)
            }
            when (screenshotOutcome) {
                is ScreenshotOutcome.SecureBlocked -> {
                    return VisualCaptureOutcome(jpegBytes = null, secureBlocked = true)
                }
                is ScreenshotOutcome.Success -> {
                    val encoded = try {
                        SomAnnotator.processBitmapSinglePass(
                            source = screenshotOutcome.bitmap,
                            nodes = nodes,
                            screenWidth = screenWidth,
                            screenHeight = screenHeight,
                            overlayBounds = emptyList(), // Overlay was atomically suspended during capture.
                            piiRedactionRects = piiRedactionRects,
                        )
                    } finally {
                        if (!screenshotOutcome.bitmap.isRecycled) {
                            screenshotOutcome.bitmap.recycle()
                        }
                    }
                    if (encoded.isNotEmpty()) {
                        return VisualCaptureOutcome(
                            jpegBytes = encoded,
                            meanLuma = screenshotOutcome.meanLuma,
                            frameHash = screenshotOutcome.frameHash,
                        )
                    }
                }
                is ScreenshotOutcome.Throttled,
                is ScreenshotOutcome.Unavailable,
                -> Unit // Fall through cleanly to MediaProjection fallback.
            }
        }

        // Fallback (API 28-29 or when takeScreenshot() is unavailable): MediaProjection raw bitmap single-pass.
        val rawFallbackBitmap = ScreenCaptureService.latestRawBitmapCopy()
        if (rawFallbackBitmap != null) {
            val encoded = try {
                SomAnnotator.processBitmapSinglePass(
                    source = rawFallbackBitmap,
                    nodes = nodes,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    overlayBounds = overlayBounds,
                    piiRedactionRects = piiRedactionRects,
                )
            } finally {
                if (!rawFallbackBitmap.isRecycled) {
                    rawFallbackBitmap.recycle()
                }
            }
            val frame = ScreenCaptureService.latestFrame()
            return VisualCaptureOutcome(
                jpegBytes = encoded.takeIf { it.isNotEmpty() },
                meanLuma = frame?.meanLuma,
                frameHash = frame?.frameHash,
            )
        }

        // Final fallback: pre-encoded MediaProjection JPEG passed through PII-safe annotator.
        val latestFrame = ScreenCaptureService.latestFrame()
        val rawJpeg = latestFrame?.jpegBytes?.takeIf { it.isNotEmpty() } ?: return VisualCaptureOutcome(null)
        val processed = SomAnnotator.annotateJpeg(
            rawJpeg = rawJpeg,
            nodes = nodes,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            overlayBounds = overlayBounds,
            piiRedactionRects = piiRedactionRects,
        )
        return VisualCaptureOutcome(
            jpegBytes = processed.takeIf { it.isNotEmpty() },
            meanLuma = latestFrame.meanLuma,
            frameHash = latestFrame.frameHash,
        )
    }

    private suspend fun <T> withOverlaySuspendedIfAttached(
        settleMs: Long = OVERLAY_SUSPEND_SETTLE_MS,
        block: suspend () -> T,
    ): T {
        val renderer = activeOverlayRenderer()
        return if (renderer != null) {
            renderer.withOverlaySuspended(settleMs = settleMs, block = block)
        } else {
            block()
        }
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
        message = "AERO Accessibility Service is not connected",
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
        private const val OVERLAY_SUSPEND_SETTLE_MS = 35L
    }
}
