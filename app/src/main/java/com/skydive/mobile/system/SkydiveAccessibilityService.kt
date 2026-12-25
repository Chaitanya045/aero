package com.skydive.mobile.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.perception.AccessibilityRootResolver
import com.skydive.mobile.core.perception.AccessibilityTraversalGuard
import com.skydive.mobile.core.perception.RawUiNode
import com.skydive.mobile.core.perception.RawWindowSnapshot
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Snapshot of the live accessibility hierarchy returned through [A11yReadGate].
 */
data class CapturedHierarchy(
    val packageName: String,
    val nodes: List<UiNode>,
    val hasSensitiveNode: Boolean,
    val degraded: Boolean = false,
    val imeVisible: Boolean = false,
    val imeBounds: UiRect? = null,
)

/**
 * Outcome of an API 30+ `AccessibilityService.takeScreenshot()` on-demand visual capture.
 */
sealed interface ScreenshotOutcome {
    data class Success(
        val bitmap: Bitmap,
        val timestampMs: Long,
        val frameHash: Long,
        val meanLuma: Double,
        val nonBlackRatio: Double,
    ) : ScreenshotOutcome

    data class SecureBlocked(
        val reason: String,
        val errorCode: Int? = null,
    ) : ScreenshotOutcome

    data class Throttled(
        val retryAfterMs: Long,
    ) : ScreenshotOutcome

    data class Unavailable(
        val reason: String,
    ) : ScreenshotOutcome
}

data class BlackoutStats(
    val nonBlackRatio: Double,
    val meanLuma: Double,
    val frameHash: Long,
    val isBlackout: Boolean,
)

/**
 * Pure-Kotlin blackout / `FLAG_SECURE` pixel detector checking whether fewer than 3% of center
 * sampled pixels are non-black.
 */
object ScreenBlackoutDetector {
    const val MIN_NON_BLACK_RATIO = 0.03
    const val NON_BLACK_LUMA_THRESHOLD = 12
    private const val FNV_OFFSET_BASIS = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    fun analyzeCenterLumas(lumaSamples: IntArray): BlackoutStats {
        if (lumaSamples.isEmpty()) {
            return BlackoutStats(
                nonBlackRatio = 0.0,
                meanLuma = 0.0,
                frameHash = FNV_OFFSET_BASIS,
                isBlackout = true,
            )
        }
        var nonBlackCount = 0
        var lumaSum = 0L
        var hash = FNV_OFFSET_BASIS
        for (luma in lumaSamples) {
            val clamped = luma.coerceIn(0, 255)
            lumaSum += clamped
            if (clamped > NON_BLACK_LUMA_THRESHOLD) {
                nonBlackCount++
            }
            hash = (hash xor (clamped ushr 3).toLong()) * FNV_PRIME
        }
        val ratio = nonBlackCount.toDouble() / lumaSamples.size.toDouble()
        val mean = lumaSum.toDouble() / lumaSamples.size.toDouble()
        return BlackoutStats(
            nonBlackRatio = ratio,
            meanLuma = mean,
            frameHash = hash,
            isBlackout = ratio < MIN_NON_BLACK_RATIO,
        )
    }

    fun analyzeBitmapCenter(bitmap: Bitmap, gridSize: Int = 32): BlackoutStats {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
            return analyzeCenterLumas(IntArray(0))
        }
        val safeGrid = gridSize.coerceIn(4, 64)
        val minX = (w * 0.15).toInt().coerceIn(0, w - 1)
        val maxX = (w * 0.85).toInt().coerceIn(minX, w - 1)
        val minY = (h * 0.15).toInt().coerceIn(0, h - 1)
        val maxY = (h * 0.85).toInt().coerceIn(minY, h - 1)
        val denom = (safeGrid - 1).coerceAtLeast(1)

        val lumas = IntArray(safeGrid * safeGrid)
        var idx = 0
        for (gy in 0 until safeGrid) {
            val y = (minY + (gy * (maxY - minY)) / denom).coerceIn(minY, maxY)
            for (gx in 0 until safeGrid) {
                val x = (minX + (gx * (maxX - minX)) / denom).coerceIn(minX, maxX)
                val px = bitmap.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                lumas[idx++] = (77 * r + 150 * g + 29 * b) ushr 8
            }
        }
        return analyzeCenterLumas(lumas)
    }
}

/**
 * Pure-Kotlin monotonic throttle enforcing >=410ms between API 30+ `takeScreenshot()` invocations
 * to stay under Android's `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` window.
 */
class MonotonicScreenshotThrottle(
    val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val lastCaptureAtMs = AtomicLong(Long.MIN_VALUE)

    fun remainingWaitMs(): Long {
        val last = lastCaptureAtMs.get()
        if (last == Long.MIN_VALUE) return 0L
        val elapsed = (monotonicClockMs() - last).coerceAtLeast(0L)
        return (minIntervalMs - elapsed).coerceAtLeast(0L)
    }

    fun tryAcquireNow(): Long {
        val now = monotonicClockMs()
        while (true) {
            val last = lastCaptureAtMs.get()
            if (last != Long.MIN_VALUE) {
                val elapsed = (now - last).coerceAtLeast(0L)
                if (elapsed < minIntervalMs) {
                    return minIntervalMs - elapsed
                }
            }
            if (lastCaptureAtMs.compareAndSet(last, now)) {
                return 0L
            }
        }
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 410L
    }
}

/**
 * Planned swipe gesture bounded strictly within `22%..78%` safe insets of the axis-matched
 * largest scrollable container (or display fallback).
 */
data class PlannedSmartSwipe(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val containerNodeId: Int?,
    val containerBounds: UiRect,
)

/**
 * Pure-Kotlin container-aware scroll planner that selects the largest axis-matched scrollable
 * container and constrains gesture endpoints inside `22%..78%` safe insets to avoid edge-back
 * gestures and status/nav bar interference.
 */
object SmartScrollPlanner {
    const val SAFE_INSET_START = 0.22f
    const val SAFE_INSET_END = 0.78f

    fun planSwipe(
        nodes: List<UiNode>,
        direction: ScrollDirection,
        screenWidth: Int,
        screenHeight: Int,
        amountFraction: Float = 0.55f,
    ): PlannedSmartSwipe {
        val safeW = screenWidth.coerceAtLeast(100)
        val safeH = screenHeight.coerceAtLeast(100)
        val horizontal = direction == ScrollDirection.LEFT || direction == ScrollDirection.RIGHT
        val container = selectBestScrollableContainer(nodes, horizontal)
        val bounds = container?.bounds ?: UiRect(0, 0, safeW, safeH)

        // Clamp bounds to viewport so offscreen coordinates never leak into gesture dispatch.
        val left = bounds.left.coerceIn(0, safeW)
        val top = bounds.top.coerceIn(0, safeH)
        val right = bounds.right.coerceIn(left + 1, safeW)
        val bottom = bounds.bottom.coerceIn(top + 1, safeH)
        val clamped = UiRect(left, top, right, bottom)

        val safeLeft = (clamped.left + clamped.width * SAFE_INSET_START).roundToInt()
        val safeRight = (clamped.left + clamped.width * SAFE_INSET_END).roundToInt().coerceAtLeast(safeLeft + 1)
        val safeTop = (clamped.top + clamped.height * SAFE_INSET_START).roundToInt()
        val safeBottom = (clamped.top + clamped.height * SAFE_INSET_END).roundToInt().coerceAtLeast(safeTop + 1)

        val fraction = amountFraction.coerceIn(0.25f, 1.0f)
        val cx = ((safeLeft + safeRight) / 2).coerceIn(safeLeft, safeRight)
        val cy = ((safeTop + safeBottom) / 2).coerceIn(safeTop, safeBottom)

        val halfSpanY = (((safeBottom - safeTop) * fraction) / 2f).roundToInt().coerceAtLeast(1)
        val halfSpanX = (((safeRight - safeLeft) * fraction) / 2f).roundToInt().coerceAtLeast(1)

        val lowY = (cy - halfSpanY).coerceIn(safeTop, safeBottom)
        val highY = (cy + halfSpanY).coerceIn(safeTop, safeBottom)
        val lowX = (cx - halfSpanX).coerceIn(safeLeft, safeRight)
        val highX = (cx + halfSpanX).coerceIn(safeLeft, safeRight)

        return when (direction) {
            ScrollDirection.DOWN -> PlannedSmartSwipe(
                startX = cx,
                startY = highY,
                endX = cx,
                endY = lowY,
                containerNodeId = container?.id,
                containerBounds = clamped,
            )
            ScrollDirection.UP -> PlannedSmartSwipe(
                startX = cx,
                startY = lowY,
                endX = cx,
                endY = highY,
                containerNodeId = container?.id,
                containerBounds = clamped,
            )
            ScrollDirection.RIGHT -> PlannedSmartSwipe(
                startX = highX,
                startY = cy,
                endX = lowX,
                endY = cy,
                containerNodeId = container?.id,
                containerBounds = clamped,
            )
            ScrollDirection.LEFT -> PlannedSmartSwipe(
                startX = lowX,
                startY = cy,
                endX = highX,
                endY = cy,
                containerNodeId = container?.id,
                containerBounds = clamped,
            )
        }
    }

    private fun selectBestScrollableContainer(
        nodes: List<UiNode>,
        horizontal: Boolean,
    ): UiNode? {
        val scrollables = nodes.filter { it.scrollable && it.bounds.width >= 40 && it.bounds.height >= 40 }
        if (scrollables.isEmpty()) return null

        val axisMatched = scrollables.filter { node ->
            val cls = node.className.lowercase(Locale.ROOT)
            val isExplicitHorizontal = cls.contains("horizontalscrollview") ||
                cls.contains("viewpager") ||
                cls.contains("tablayout") ||
                cls.contains("carousel")
            val isExplicitVertical = cls.contains("nestedscrollview") ||
                (cls.contains("scrollview") && !cls.contains("horizontal")) ||
                cls.contains("listview") ||
                cls.contains("webview")
            val wideAspect = node.bounds.width > (node.bounds.height * 1.25f)
            if (horizontal) {
                isExplicitHorizontal || (!isExplicitVertical && wideAspect)
            } else {
                isExplicitVertical || (!isExplicitHorizontal && !wideAspect)
            }
        }

        val pool = if (axisMatched.isNotEmpty()) axisMatched else scrollables
        return pool.maxByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
    }
}

/**
 * Accessibility bridge providing bounded multi-window UI hierarchy capture (`A11yReadGate` +
 * `AccessibilityRootResolver` + `AccessibilityTraversalGuard`), API 30+ `takeScreenshot()`,
 * 1px micro-vector tap <-> `ACTION_CLICK` fallback, container-aware `swipeSmart` <-> `ACTION_SCROLL_*`,
 * 3-tier verified typing, keyboard control, Two-Tier RASP shield, hard-stop hardware key interception,
 * and TYPE_ACCESSIBILITY_OVERLAY hosting.
 */
class SkydiveAccessibilityService : AccessibilityService() {

    private data class NodeLocator(
        val id: Int,
        val uid: String,
        val bounds: UiRect,
        val viewId: String,
        val className: String,
        val text: String,
        val editable: Boolean,
        val scrollable: Boolean,
        val clickable: Boolean,
        val editableOrdinal: Int,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connected = AtomicBoolean(false)
    private val activeGestures = Collections.newSetFromMap(
        ConcurrentHashMap<CancellableContinuation<ActionResult>, Boolean>(),
    )
    private val lastNodeLocators = AtomicReference<Map<Int, NodeLocator>>(emptyMap())

    private val clipboardLock = Any()
    private var pendingClipboardRestoreRunnable: Runnable? = null
    private var savedUserClipboard: ClipData? = null
    private var hasSavedUserClipboard: Boolean = false
    private var activeClipboardToken: String? = null

    private val rootResolver = AccessibilityRootResolver()
    private val traversalGuard = AccessibilityTraversalGuard()
    private val a11yReadGate = A11yReadGate<CapturedHierarchy>(
        maxWorkers = A11yReadGate.DEFAULT_MAX_WORKERS,
        timeoutMs = A11yReadGate.DEFAULT_TIMEOUT_MS,
    )
    private val screenshotThrottle = MonotonicScreenshotThrottle(MonotonicScreenshotThrottle.DEFAULT_MIN_INTERVAL_MS)
    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aero-screenshot-cb").apply { isDaemon = true }
    }

    @Volatile
    private var raspShieldController: RaspShieldController? = null

    val lastUiChangeEpochMs = AtomicLong(0L)
    val uiChangeVersion = AtomicLong(0L)
    val lastWindowPackage = AtomicReference("")

    @Volatile
    private var consumedVolumeDown: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected.set(true)
        raspShieldController = RaspShieldController.forAndroidService(
            service = this,
            overlayBridge = object : RaspShieldController.OverlayShieldBridge {
                override fun detachOverlay() {
                    runOnMain { overlayRenderer?.detach() }
                }

                override fun attachOverlay() {
                    runOnMain {
                        if (connected.get()) {
                            overlayRenderer?.attach(this@SkydiveAccessibilityService)
                        }
                    }
                }
            },
            tierBOptIn = false,
        ).also { controller ->
            controller.onForegroundPackageChanged(
                packageName = currentForegroundPackage(),
                isActiveSession = isActivelyRunning(),
            )
        }
        runOnMain {
            if (raspShieldController?.state()?.bankingDetected != true) {
                overlayRenderer?.attach(this)
            }
        }
        onServiceConnectionChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (event.isPassword && isActivelyRunning()) {
            onSecureScreenDetected?.invoke(pkg, "Password input detected")
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastUiChangeEpochMs.set(System.currentTimeMillis())
                uiChangeVersion.incrementAndGet()
                if (pkg.isNotBlank()) {
                    if (pkg != packageName) {
                        lastWindowPackage.set(pkg)
                    }
                    val shieldState = raspShieldController?.onForegroundPackageChanged(
                        packageName = pkg,
                        isActiveSession = isActivelyRunning(),
                    )
                    if (shieldState?.bankingDetected == true && isActivelyRunning()) {
                        onSecureScreenDetected?.invoke(pkg, "Banking or sensitive app detected")
                    }
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            -> {
                lastUiChangeEpochMs.set(System.currentTimeMillis())
                uiChangeVersion.incrementAndGet()
            }
        }
    }

    fun onSessionActiveChanged(isActive: Boolean) {
        raspShieldController?.onSessionActiveChanged(isActive)
    }

    fun raspShieldState(): RaspShieldState? = raspShieldController?.state()

    /**
     * Event-driven UI settle waiter that returns as soon as the UI stops mutating for
     * [quietWindowMs] (and captured video frames stabilize when screen capture is active),
     * bounded between [minWaitMs] and [maxWaitMs].
     */
    suspend fun waitForUiSettle(
        minWaitMs: Long,
        quietWindowMs: Long,
        maxWaitMs: Long,
        expectPackageChangeFrom: String? = null,
    ) {
        val safeMin = minWaitMs.coerceAtLeast(0L)
        val safeQuiet = quietWindowMs.coerceAtLeast(80L)
        val safeMax = maxWaitMs.coerceAtLeast(safeMin)
        val startMs = System.currentTimeMillis()

        if (safeMin > 0L) {
            delay(safeMin)
        }

        var lastFrameHash = ScreenCaptureService.latestFrame()?.frameHash
        var stableFramePolls = 0

        while (true) {
            val nowMs = System.currentTimeMillis()
            if ((nowMs - startMs) >= safeMax) {
                break
            }

            val quietElapsed = nowMs - lastUiChangeEpochMs.get()
            val packageSatisfied = if (expectPackageChangeFrom.isNullOrBlank()) {
                true
            } else {
                val activePkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
                activePkg.isNotBlank() && activePkg != expectPackageChangeFrom
            }

            val frameStable = if (ScreenCaptureService.isRunning) {
                val currentHash = ScreenCaptureService.latestFrame()?.frameHash
                if (currentHash != null && currentHash == lastFrameHash) {
                    stableFramePolls++
                } else {
                    lastFrameHash = currentHash
                    stableFramePolls = 0
                }
                stableFramePolls >= 2
            } else {
                true
            }

            if (packageSatisfied && quietElapsed >= safeQuiet && frameStable) {
                break
            }

            val remainingMs = safeMax - (System.currentTimeMillis() - startMs)
            if (remainingMs <= 0L) break
            delay(SETTLE_POLL_INTERVAL_MS.coerceAtMost(remainingMs))
        }
    }

    override fun onInterrupt() {
        abortAllGestures()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownConnection()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownConnection()
        a11yReadGate.shutdown()
        runCatching { screenshotExecutor.shutdownNow() }
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && isActivelyRunning()) {
                consumedVolumeDown = true
                abortAllGestures()
                onHardStopRequested?.invoke("Volume Down pressed")
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && consumedVolumeDown) {
                consumedVolumeDown = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    fun currentForegroundPackage(): String = runCatching {
        val root = rootInActiveWindow ?: return@runCatching ""
        try {
            root.packageName?.toString().orEmpty()
        } finally {
            recycleLegacy(root)
        }
    }.getOrDefault("")

    /**
     * Captures the multi-window accessibility hierarchy via [A11yReadGate] (1500ms anti-wedge
     * timeout + bounded 8-worker daemon pool), [AccessibilityRootResolver], and
     * [AccessibilityTraversalGuard]. Returns a cached snapshot with `degraded = true` if the
     * target app binder wedges.
     */
    suspend fun captureUiHierarchy(
        screenWidth: Int = readServiceDisplayDimensions().first,
        screenHeight: Int = readServiceDisplayDimensions().second,
    ): CapturedHierarchy {
        // Re-verify live foreground package so RASP shield recovers cleanly even if a
        // window-state event was missed (e.g., returning from a banking app into AERO).
        val shield = raspShieldController
        if (shield != null) {
            val livePkg = currentForegroundPackage().ifBlank { lastWindowPackage.get().orEmpty() }
            if (livePkg.isNotBlank()) {
                shield.onForegroundPackageChanged(packageName = livePkg, isActiveSession = true)
            } else if (shield.state().profile == RaspShieldProfile.IDLE_MINIMAL && !shield.state().bankingDetected) {
                shield.onSessionActiveChanged(true)
            }
        }
        val gateResult = a11yReadGate.read {
            captureHierarchyInternal(screenWidth, screenHeight)
        }
        val hierarchy = gateResult.value?.let { captured ->
            if (gateResult.degraded) captured.copy(degraded = true) else captured
        } ?: CapturedHierarchy(
            packageName = lastWindowPackage.get().orEmpty(),
            nodes = emptyList(),
            hasSensitiveNode = false,
            degraded = true,
        )

        if (hierarchy.hasSensitiveNode) {
            onSecureScreenDetected?.invoke(hierarchy.packageName, "Sensitive or password field detected")
        }
        return hierarchy
    }

    /**
     * Backward-compatible synchronous capture wrapper backed by [A11yReadGate].
     */
    fun captureUiNodes(maxNodes: Int = 48): Triple<String, List<UiNode>, Boolean> {
        val (w, h) = readServiceDisplayDimensions()
        val gateResult = a11yReadGate.readBlocking {
            captureHierarchyInternal(w, h)
        }
        val hierarchy = gateResult.value ?: return Triple("", emptyList(), false)
        if (hierarchy.hasSensitiveNode) {
            onSecureScreenDetected?.invoke(hierarchy.packageName, "Sensitive or password field detected")
        }
        return Triple(hierarchy.packageName, hierarchy.nodes.take(maxNodes.coerceAtLeast(0)), hierarchy.hasSensitiveNode)
    }

    /**
     * API 30+ primary on-demand screenshot capture with `>=410ms` monotonic throttle and dual
     * `FLAG_SECURE` detection (framework error code + `<3%` center non-black pixel ratio).
     */
    suspend fun takeScreenshotBitmap(waitForThrottle: Boolean = true): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Unavailable("AccessibilityService.takeScreenshot requires API 30+")
        }

        val initialWait = screenshotThrottle.tryAcquireNow()
        if (initialWait > 0L) {
            if (!waitForThrottle) {
                return ScreenshotOutcome.Throttled(initialWait)
            }
            delay(initialWait)
            val retryWait = screenshotThrottle.tryAcquireNow()
            if (retryWait > 0L) {
                return ScreenshotOutcome.Throttled(retryWait)
            }
        }

        val outcome = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine<ScreenshotOutcome> { cont ->
                val callback = object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val result = convertHardwareScreenshot(screenshot)
                        if (cont.isActive) {
                            cont.resume(result) { _, outcome, _ ->
                                if (outcome is ScreenshotOutcome.Success && !outcome.bitmap.isRecycled) {
                                    outcome.bitmap.recycle()
                                }
                            }
                        } else if (result is ScreenshotOutcome.Success && !result.bitmap.isRecycled) {
                            result.bitmap.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val result = when (errorCode) {
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> {
                                val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
                                onSecureScreenDetected?.invoke(pkg, "FLAG_SECURE window blocked screenshot")
                                ScreenshotOutcome.SecureBlocked(
                                    reason = "FLAG_SECURE window blocked screenshot",
                                    errorCode = errorCode,
                                )
                            }
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> {
                                ScreenshotOutcome.Throttled(MonotonicScreenshotThrottle.DEFAULT_MIN_INTERVAL_MS)
                            }
                            else -> {
                                ScreenshotOutcome.Unavailable("takeScreenshot failed with code $errorCode")
                            }
                        }
                        if (cont.isActive) cont.resume(result)
                    }
                }

                runCatching {
                    takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, callback)
                }.onFailure { err ->
                    if (cont.isActive) {
                        cont.resume(ScreenshotOutcome.Unavailable(err.message ?: "takeScreenshot threw"))
                    }
                }
            }
        }

        return outcome ?: ScreenshotOutcome.Unavailable("takeScreenshot timed out after ${SCREENSHOT_TIMEOUT_MS}ms")
    }

    /**
     * Hides the soft keyboard via `SoftKeyboardController.setShowMode(SHOW_MODE_HIDDEN)` and
     * restores `SHOW_MODE_AUTO` cleanly so subsequent user typing is unaffected.
     */
    suspend fun hideKeyboard(restoreDelayMs: Long = 120L): Boolean {
        val hidden = runCatching {
            softKeyboardController.setShowMode(SHOW_MODE_HIDDEN)
        }.getOrDefault(false)
        if (!hidden) return false
        try {
            delay(restoreDelayMs.coerceIn(40L, 400L))
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    softKeyboardController.setShowMode(SHOW_MODE_AUTO)
                }
            }
        }
        return true
    }

    /**
     * Hydrates empty/lazy WebView accessibility trees by pausing `180ms` and refreshing WebView
     * nodes in the active window.
     */
    suspend fun refreshWebView(delayMs: Long = WEBVIEW_HYDRATE_DELAY_MS): Boolean {
        delay(delayMs.coerceIn(50L, 600L))
        val root = findActiveRootNode() ?: return false
        return try {
            var refreshedAny = false
            var visited = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return
                visited++
                val cls = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
                if (cls.contains("WebView", ignoreCase = true)) {
                    if (runCatching { node.refresh() }.getOrDefault(false)) {
                        refreshedAny = true
                    }
                }
                val count = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until count) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    try {
                        walk(child, depth + 1)
                    } finally {
                        recycleLegacy(child)
                    }
                }
            }
            walk(root, 0)
            refreshedAny || runCatching { root.refresh() }.getOrDefault(false)
        } finally {
            recycleLegacy(root)
        }
    }

    /**
     * Performs a 1px micro-vector gesture tap `(x, y) -> (x, y + 1)` with bidirectional fallback
     * to `ACTION_CLICK` if gesture dispatch is rejected.
     */
    suspend fun performTap(
        x: Int,
        y: Int,
        durationMs: Long = 60L,
        nodeId: Int? = null,
    ): ActionResult {
        val safeX = x.coerceAtLeast(0).toFloat()
        val safeY = y.coerceAtLeast(0).toFloat()
        val safeDuration = durationMs.coerceIn(10L, 5_000L)
        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(safeX, safeY + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gestureResult = dispatchGestureSuspending(gesture, "Tap ($x, $y)")
        if (gestureResult.succeeded || gestureResult.interruptedByUser) {
            return gestureResult
        }

        // Bidirectional fallback: try semantic ACTION_CLICK (or ACTION_LONG_CLICK for long press).
        val startedAt = SystemClock.elapsedRealtime()
        val isLongPress = safeDuration >= 350L
        val clicked = tryPerformAccessibilityClick(
            nodeId = nodeId,
            fallbackX = x,
            fallbackY = y,
            longClick = isLongPress,
        )
        return if (clicked) {
            ActionResult(
                succeeded = true,
                message = if (isLongPress) "Long-clicked target via ACTION_LONG_CLICK fallback" else "Clicked target via ACTION_CLICK fallback",
                dispatchMs = gestureResult.dispatchMs + elapsedSince(startedAt),
            )
        } else {
            gestureResult
        }
    }

    /**
     * Clicks a captured node by [nodeId] using `ACTION_CLICK` first, with bidirectional fallback
     * to a 1px micro-vector gesture tap at the node's center bounds.
     */
    suspend fun clickNode(nodeId: Int): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val locator = lastNodeLocators.get()[nodeId]
            ?: return ActionResult(
                succeeded = false,
                message = "Node [$nodeId] not found in latest hierarchy",
                dispatchMs = elapsedSince(startedAt),
            )

        if (tryPerformAccessibilityClick(nodeId = nodeId, fallbackX = locator.bounds.centerX, fallbackY = locator.bounds.centerY)) {
            return ActionResult(
                succeeded = true,
                message = "Clicked node [$nodeId] via ACTION_CLICK",
                dispatchMs = elapsedSince(startedAt),
            )
        }

        // Bidirectional fallback to 1px micro-vector tap at node center.
        return performTap(
            x = locator.bounds.centerX,
            y = locator.bounds.centerY,
            nodeId = null,
        )
    }

    suspend fun performSwipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long = 280L,
    ): ActionResult {
        val sx = startX.coerceAtLeast(0).toFloat()
        val sy = startY.coerceAtLeast(0).toFloat()
        val ex = endX.coerceAtLeast(0).toFloat()
        val ey = endY.coerceAtLeast(0).toFloat()
        val safeDuration = durationMs.coerceIn(40L, 5_000L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspending(gesture, "Swipe ($startX,$startY)->($endX,$endY)")
    }

    /**
     * Container-aware scroll targeting the largest axis-matched scrollable container inside
     * `22%..78%` safe insets, with bidirectional fallback to `ACTION_SCROLL_*`.
     */
    suspend fun swipeSmart(
        direction: ScrollDirection,
        amountFraction: Float = 0.55f,
        nodes: List<UiNode> = emptyList(),
        durationMs: Long = 320L,
    ): ActionResult {
        val (w, h) = readServiceDisplayDimensions()
        val effectiveNodes = if (nodes.isNotEmpty()) {
            nodes
        } else {
            a11yReadGate.cachedValue()?.nodes.orEmpty()
        }
        val planned = SmartScrollPlanner.planSwipe(
            nodes = effectiveNodes,
            direction = direction,
            screenWidth = w,
            screenHeight = h,
            amountFraction = amountFraction,
        )
        val swipeResult = performSwipe(
            startX = planned.startX,
            startY = planned.startY,
            endX = planned.endX,
            endY = planned.endY,
            durationMs = durationMs,
        )
        if (swipeResult.succeeded || swipeResult.interruptedByUser) {
            return swipeResult
        }

        // Bidirectional fallback to semantic ACTION_SCROLL_*.
        val fallback = scrollNode(planned.containerNodeId, direction, allowGestureFallback = false)
        return if (fallback.succeeded) fallback else swipeResult
    }

    /**
     * Performs semantic `ACTION_SCROLL_*` on [nodeId] (or largest scrollable node), falling back
     * to a safe-inset gesture swipe if semantic scrolling is rejected.
     */
    suspend fun scrollNode(
        nodeId: Int?,
        direction: ScrollDirection,
        allowGestureFallback: Boolean = true,
    ): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val locator = nodeId?.let { lastNodeLocators.get()[it] }
        val root = findActiveRootNode()
        if (root != null) {
            val scrolled = try {
                val target = (locator?.let { findNodeMatchingLocator(root, it) }
                    ?: findFirstScrollableNode(root))
                if (target != null) {
                    try {
                        performDirectionalScrollAction(target, direction)
                    } finally {
                        if (target !== root) recycleLegacy(target)
                    }
                } else {
                    false
                }
            } finally {
                recycleLegacy(root)
            }
            if (scrolled) {
                return ActionResult(
                    succeeded = true,
                    message = "Scrolled ${direction.name.lowercase(Locale.US)} via ACTION_SCROLL",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }

        if (allowGestureFallback && locator != null) {
            val (w, h) = readServiceDisplayDimensions()
            val syntheticNode = UiNode(
                id = locator.id,
                bounds = locator.bounds,
                className = locator.className,
                scrollable = true,
            )
            val planned = SmartScrollPlanner.planSwipe(
                nodes = listOf(syntheticNode),
                direction = direction,
                screenWidth = w,
                screenHeight = h,
            )
            return performSwipe(planned.startX, planned.startY, planned.endX, planned.endY)
        }

        return ActionResult(
            succeeded = false,
            message = "Unable to scroll ${direction.name.lowercase(Locale.US)}",
            dispatchMs = elapsedSince(startedAt),
        )
    }

    /**
     * 3-tier verified text input:
     * 1. `SkydiveImeService` atomic commit + post-commit verification.
     * 2. Hint-aware `ACTION_SET_TEXT` + post-set verification (ignoring placeholder `hintText`).
     * 3. `ClipDescription.EXTRA_IS_SENSITIVE` Clipboard + `ACTION_PASTE` + 450ms clipboard restore.
     */
    suspend fun typeInto(
        text: String,
        submit: Boolean,
        targetNodeId: Int? = null,
    ): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()

        if (isTargetOrFocusedNodeSensitive(targetNodeId)) {
            val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
            onSecureScreenDetected?.invoke(pkg, "Password or sensitive input detected")
            return ActionResult(
                succeeded = false,
                message = "Blocked typing into password or sensitive field",
                dispatchMs = elapsedSince(startedAt),
            )
        }

        if (targetNodeId != null) {
            focusTargetNode(targetNodeId)
            delay(40L)
        }

        // Tier 1: SkydiveImeService verified commit.
        if (SkydiveImeService.isActive() && SkydiveImeService.commitAtomicText(text, submit)) {
            delay(50L)
            if (submit || verifyTextLanded(text, targetNodeId)) {
                return ActionResult(
                    succeeded = true,
                    message = "Committed and verified text via headless IME",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }

        // Tier 2 & Tier 3 operate on the resolved editable node.
        return performAccessibilityAndClipboardTyping(text, submit, targetNodeId, startedAt)
    }

    /**
     * Backward-compatible synchronous typing entry point delegating through the 3-tier pipeline.
     */
    fun performTypeText(text: String, submit: Boolean, targetNodeId: Int? = null): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()

        if (isTargetOrFocusedNodeSensitive(targetNodeId)) {
            val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
            onSecureScreenDetected?.invoke(pkg, "Password or sensitive input detected")
            return ActionResult(
                succeeded = false,
                message = "Blocked typing into password or sensitive field",
                dispatchMs = elapsedSince(startedAt),
            )
        }

        if (targetNodeId != null) {
            focusTargetNode(targetNodeId)
        }

        if (SkydiveImeService.isActive() && SkydiveImeService.commitAtomicText(text, submit)) {
            if (submit || verifyTextLanded(text, targetNodeId)) {
                return ActionResult(
                    succeeded = true,
                    message = "Committed text via headless IME",
                    dispatchMs = elapsedSince(startedAt),
                )
            }
        }

        return performAccessibilityAndClipboardTyping(text, submit, targetNodeId, startedAt)
    }

    private fun performAccessibilityAndClipboardTyping(
        text: String,
        submit: Boolean,
        targetNodeId: Int?,
        startedAt: Long,
    ): ActionResult {
        val root = findActiveRootNode()
            ?: return ActionResult(
                succeeded = false,
                message = "No active window available for text input",
                dispatchMs = elapsedSince(startedAt),
            )

        return try {
            val targetNode = resolveTargetEditableNode(root, targetNodeId)
                ?: return ActionResult(
                    succeeded = false,
                    message = "No editable field found on screen",
                    dispatchMs = elapsedSince(startedAt),
                )

            try {
                // Live TOCTOU guard: never type or paste into a password or sensitive field.
                runCatching { targetNode.refresh() }
                if (isLiveSensitiveOrPasswordNode(targetNode)) {
                    val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
                    onSecureScreenDetected?.invoke(pkg, "Password or sensitive input detected")
                    return ActionResult(
                        succeeded = false,
                        message = "Blocked typing into password or sensitive field",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }

                if (!runCatching { targetNode.isFocused }.getOrDefault(false)) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }

                // Tier 2: Hint-aware ACTION_SET_TEXT + verification.
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val setOk = runCatching {
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }.getOrDefault(false)

                if (setOk && isNodeTextVerified(targetNode, text)) {
                    if (submit) {
                        trySubmitNode(targetNode)
                    }
                    return ActionResult(
                        succeeded = true,
                        message = "Set and verified text via ACTION_SET_TEXT",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }

                // Tier 3: EXTRA_IS_SENSITIVE Clipboard + ACTION_PASTE + 450ms restore.
                val pastedOk = pasteWithSensitiveClipboardAndRestore(targetNode, text, submit)
                if (pastedOk) {
                    return ActionResult(
                        succeeded = true,
                        message = "Pasted text via sensitive clipboard with restore",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }

                // If ACTION_SET_TEXT returned true even when verification couldn't read back (e.g. custom WebView), honor it.
                if (setOk) {
                    if (submit) trySubmitNode(targetNode)
                    return ActionResult(
                        succeeded = true,
                        message = "Set text via accessibility node",
                        dispatchMs = elapsedSince(startedAt),
                    )
                }

                ActionResult(
                    succeeded = false,
                    message = "All 3 typing tiers (IME, SET_TEXT, PASTE) rejected",
                    dispatchMs = elapsedSince(startedAt),
                )
            } finally {
                if (targetNode !== root) {
                    recycleLegacy(targetNode)
                }
            }
        } finally {
            recycleLegacy(root)
        }
    }

    private fun pasteWithSensitiveClipboardAndRestore(
        targetNode: AccessibilityNodeInfo,
        text: String,
        submit: Boolean,
    ): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val token = "aero_clip_${UUID.randomUUID().toString().replace("-", "").take(12)}"

        synchronized(clipboardLock) {
            // Cancel any pending restore from rapid back-to-back calls and preserve the original user clip.
            pendingClipboardRestoreRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingClipboardRestoreRunnable = null
            if (!hasSavedUserClipboard) {
                val current = runCatching {
                    if (clipboard.hasPrimaryClip()) clipboard.primaryClip else null
                }.getOrNull()
                val currentLabel = current?.description?.label?.toString().orEmpty()
                if (!currentLabel.startsWith(AERO_CLIP_LABEL_PREFIX)) {
                    savedUserClipboard = current
                    hasSavedUserClipboard = true
                }
            }
            activeClipboardToken = token
        }

        val sensitiveClip = ClipData.newPlainText("$AERO_CLIP_LABEL_PREFIX$token", text).apply {
            description.extras = PersistableBundle().apply {
                val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ClipDescription.EXTRA_IS_SENSITIVE
                } else {
                    EXTRA_IS_SENSITIVE_COMPAT
                }
                putBoolean(key, true)
                putString(EXTRA_AERO_CLIP_TOKEN, token)
            }
        }

        val clipSet = runCatching {
            clipboard.setPrimaryClip(sensitiveClip)
            true
        }.getOrDefault(false)
        if (!clipSet) {
            synchronized(clipboardLock) {
                if (activeClipboardToken == token) {
                    activeClipboardToken = null
                    savedUserClipboard = null
                    hasSavedUserClipboard = false
                }
            }
            return false
        }

        val pasted = runCatching {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)

        if (pasted && submit) {
            trySubmitNode(targetNode)
        }

        // Restore or clear ONLY if this is still the latest AERO paste and the clipboard still carries our token.
        val restoreRunnable = Runnable {
            val clipToRestore: ClipData?
            val shouldRestore: Boolean
            synchronized(clipboardLock) {
                if (activeClipboardToken != token) {
                    return@Runnable
                }
                clipToRestore = savedUserClipboard
                shouldRestore = hasSavedUserClipboard
                pendingClipboardRestoreRunnable = null
                activeClipboardToken = null
                savedUserClipboard = null
                hasSavedUserClipboard = false
            }

            runCatching {
                val currentDesc = clipboard.primaryClipDescription
                val currentLabel = currentDesc?.label?.toString().orEmpty()
                val currentToken = currentDesc?.extras?.getString(EXTRA_AERO_CLIP_TOKEN)
                val matchesAeroClip = currentLabel == "$AERO_CLIP_LABEL_PREFIX$token" || currentToken == token
                if (!matchesAeroClip) {
                    return@runCatching
                }
                if (shouldRestore && clipToRestore != null) {
                    clipboard.setPrimaryClip(clipToRestore)
                } else {
                    clipboard.clearPrimaryClip()
                }
            }
        }

        synchronized(clipboardLock) {
            if (activeClipboardToken == token) {
                pendingClipboardRestoreRunnable = restoreRunnable
                mainHandler.postDelayed(restoreRunnable, CLIPBOARD_RESTORE_DELAY_MS)
            }
        }

        return pasted
    }

    private fun verifyTextLanded(expectedText: String, targetNodeId: Int?): Boolean {
        if (expectedText.isEmpty()) return true
        val root = findActiveRootNode() ?: return false
        return try {
            val node = resolveTargetEditableNode(root, targetNodeId) ?: return false
            try {
                isNodeTextVerified(node, expectedText)
            } finally {
                if (node !== root) recycleLegacy(node)
            }
        } finally {
            recycleLegacy(root)
        }
    }

    private fun isNodeTextVerified(node: AccessibilityNodeInfo, expectedText: String): Boolean {
        if (expectedText.isEmpty()) return true
        runCatching { node.refresh() }
        if (runCatching { node.isPassword }.getOrDefault(false)) {
            return true
        }
        val hint = runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
        val actual = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        if (actual.isEmpty()) return false
        // Reject false positive when node.text merely mirrors placeholder hintText.
        if (hint.isNotEmpty() && actual == hint && expectedText != hint) {
            return false
        }
        return actual == expectedText || actual.contains(expectedText)
    }

    private fun trySubmitNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }
    }

    private fun captureHierarchyInternal(screenWidth: Int, screenHeight: Int): CapturedHierarchy {
        val rawWindows = snapshotLiveWindows()
        val resolved = rootResolver.resolve(rawWindows)
        val traversal = traversalGuard.traverse(
            resolved = resolved,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
        )

        val locators = HashMap<Int, NodeLocator>(traversal.nodes.size)
        var editableOrdinal = 0
        var hasSensitive = false
        for (node in traversal.nodes) {
            if (node.isPassword || node.isSensitive) {
                hasSensitive = true
            }
            if (node.editable) {
                editableOrdinal++
            }
            locators[node.id] = NodeLocator(
                id = node.id,
                uid = node.uid,
                bounds = node.bounds,
                viewId = node.viewId,
                className = node.className,
                text = node.text,
                editable = node.editable,
                scrollable = node.scrollable,
                clickable = node.clickable,
                editableOrdinal = if (node.editable) editableOrdinal else -1,
            )
        }
        lastNodeLocators.set(Collections.unmodifiableMap(locators))

        val pkg = resolved.activeAppPackageName
            .ifBlank { resolved.topWindowPackageName }
            .ifBlank { lastWindowPackage.get().orEmpty() }

        return CapturedHierarchy(
            packageName = pkg,
            nodes = traversal.nodes,
            hasSensitiveNode = hasSensitive,
            degraded = false,
            imeVisible = resolved.imeVisible,
            imeBounds = resolved.imeBounds,
        )
    }

    private fun snapshotLiveWindows(): List<RawWindowSnapshot> {
        val hydratedWebView = AtomicBoolean(false)
        val liveWindows = runCatching { windows }.getOrNull().orEmpty()
        val out = ArrayList<RawWindowSnapshot>(liveWindows.size.coerceAtLeast(1))

        if (liveWindows.isNotEmpty()) {
            for (window in liveWindows) {
                val windowType = mapWindowType(runCatching { window.type }.getOrDefault(AccessibilityWindowInfo.TYPE_APPLICATION))
                if (windowType == AccessibilityRootResolver.WINDOW_TYPE_ACCESSIBILITY_OVERLAY) {
                    continue
                }
                val winBoundsRect = Rect()
                val winBounds = if (runCatching { window.getBoundsInScreen(winBoundsRect); true }.getOrDefault(false) &&
                    winBoundsRect.width() > 0 && winBoundsRect.height() > 0
                ) {
                    UiRect(winBoundsRect.left, winBoundsRect.top, winBoundsRect.right, winBoundsRect.bottom)
                } else {
                    null
                }
                val rootNode = runCatching { window.root }.getOrNull()
                val rawRoot = if (rootNode != null) {
                    try {
                        convertNodeToRaw(rootNode, 0, AtomicLong(0L), hydratedWebView)
                    } finally {
                        recycleLegacy(rootNode)
                    }
                } else {
                    null
                }
                val pkg = rawRoot?.packageName.orEmpty()
                out.add(
                    RawWindowSnapshot(
                        windowId = runCatching { window.id }.getOrDefault(out.size + 1),
                        packageName = pkg,
                        windowType = windowType,
                        layer = runCatching { window.layer }.getOrDefault(0),
                        isActive = runCatching { window.isActive }.getOrDefault(false),
                        isFocused = runCatching { window.isFocused }.getOrDefault(false),
                        root = rawRoot,
                        bounds = winBounds,
                    ),
                )
            }
        }

        if (out.none { it.root != null }) {
            val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
            if (activeRoot != null) {
                val rawRoot = try {
                    convertNodeToRaw(activeRoot, 0, AtomicLong(0L), hydratedWebView)
                } finally {
                    recycleLegacy(activeRoot)
                }
                if (rawRoot != null) {
                    out.add(
                        RawWindowSnapshot(
                            windowId = 1,
                            packageName = rawRoot.packageName,
                            windowType = AccessibilityRootResolver.WINDOW_TYPE_APPLICATION,
                            layer = 1,
                            isActive = true,
                            isFocused = true,
                            root = rawRoot,
                            bounds = rawRoot.bounds,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun convertNodeToRaw(
        node: AccessibilityNodeInfo,
        depth: Int,
        visitedCounter: AtomicLong,
        hydratedWebView: AtomicBoolean,
    ): RawUiNode? {
        if (depth > AccessibilityTraversalGuard.MAX_DEPTH || visitedCounter.incrementAndGet() > MAX_SNAPSHOT_RAW_NODES) {
            return null
        }

        val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
        var childCount = runCatching { node.childCount }.getOrDefault(0)
        val rawTextInitial = runCatching { node.text?.toString()?.trim().orEmpty() }.getOrDefault("")
        val rawDescInitial = runCatching { node.contentDescription?.toString()?.trim().orEmpty() }.getOrDefault("")

        // Hydrate empty lazy WebViews once per snapshot pass (180ms + refresh()).
        if (childCount == 0 &&
            rawTextInitial.isEmpty() &&
            rawDescInitial.isEmpty() &&
            className.contains("WebView", ignoreCase = true) &&
            hydratedWebView.compareAndSet(false, true)
        ) {
            runCatching {
                Thread.sleep(WEBVIEW_HYDRATE_DELAY_MS)
                node.refresh()
            }
            childCount = runCatching { node.childCount }.getOrDefault(0)
        }

        val isPwd = runCatching { node.isPassword }.getOrDefault(false)
        val isSens = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.isAccessibilityDataSensitive }.getOrDefault(false)
        } else {
            false
        }

        val rect = Rect()
        val gotBounds = runCatching {
            node.getBoundsInScreen(rect)
            true
        }.getOrDefault(false)
        val bounds = if (gotBounds) {
            UiRect(rect.left, rect.top, rect.right, rect.bottom)
        } else {
            UiRect(0, 0, 0, 0)
        }

        val text = if (isPwd || isSens) "" else runCatching { node.text?.toString()?.trim().orEmpty() }.getOrDefault("")
        val desc = if (isPwd || isSens) "" else runCatching { node.contentDescription?.toString()?.trim().orEmpty() }.getOrDefault("")
        val hint = if (isPwd || isSens) "" else runCatching { node.hintText?.toString()?.trim().orEmpty() }.getOrDefault("")
        val stateDesc = if (isPwd || isSens) {
            ""
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { node.stateDescription?.toString()?.trim().orEmpty() }.getOrDefault("")
        } else {
            ""
        }

        val children = if (childCount > 0) {
            val list = ArrayList<RawUiNode>(childCount.coerceAtMost(32))
            for (i in 0 until childCount) {
                if (visitedCounter.get() >= MAX_SNAPSHOT_RAW_NODES) break
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                try {
                    convertNodeToRaw(child, depth + 1, visitedCounter, hydratedWebView)?.let { list.add(it) }
                } finally {
                    recycleLegacy(child)
                }
            }
            list
        } else {
            emptyList()
        }

        val identityHash = (System.identityHashCode(node).toLong() shl 32) xor
            (runCatching { node.hashCode() }.getOrDefault(0).toLong() and 0xFFFFFFFFL)

        return RawUiNode(
            identityHash = identityHash,
            text = text,
            contentDesc = desc,
            hint = hint,
            stateDesc = stateDesc,
            viewId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault(""),
            className = className,
            packageName = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault(""),
            bounds = bounds,
            clickable = runCatching { node.isClickable }.getOrDefault(false),
            editable = runCatching { node.isEditable }.getOrDefault(false),
            scrollable = runCatching { node.isScrollable }.getOrDefault(false),
            checkable = runCatching { node.isCheckable }.getOrDefault(false),
            checked = runCatching { node.isChecked }.getOrDefault(false),
            enabled = runCatching { node.isEnabled }.getOrDefault(true),
            focused = runCatching { node.isFocused }.getOrDefault(false),
            selected = runCatching { node.isSelected }.getOrDefault(false),
            visibleToUser = runCatching { node.isVisibleToUser }.getOrDefault(false),
            isPassword = isPwd,
            isSensitive = isSens,
            children = children,
        )
    }

    private fun mapWindowType(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> AccessibilityRootResolver.WINDOW_TYPE_APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> AccessibilityRootResolver.WINDOW_TYPE_INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> AccessibilityRootResolver.WINDOW_TYPE_SYSTEM
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> AccessibilityRootResolver.WINDOW_TYPE_ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> AccessibilityRootResolver.WINDOW_TYPE_SPLIT_SCREEN_DIVIDER
        else -> AccessibilityRootResolver.WINDOW_TYPE_APPLICATION
    }

    private fun convertHardwareScreenshot(screenshot: ScreenshotResult): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Unavailable("Requires API 30+")
        }
        val hardwareBuffer = screenshot.hardwareBuffer
        return try {
            val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                ?: return ScreenshotOutcome.Unavailable("wrapHardwareBuffer returned null")
            val software = try {
                wrapped.copy(Bitmap.Config.ARGB_8888, true)
            } finally {
                if (!wrapped.isRecycled) wrapped.recycle()
            } ?: return ScreenshotOutcome.Unavailable("Failed to copy hardware screenshot bitmap")

            val stats = ScreenBlackoutDetector.analyzeBitmapCenter(software)
            if (stats.isBlackout) {
                software.recycle()
                val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
                onSecureScreenDetected?.invoke(pkg, "Blackout / FLAG_SECURE screen detected")
                return ScreenshotOutcome.SecureBlocked(
                    reason = "Blackout frame detected (<3% non-black center pixels)",
                )
            }

            ScreenshotOutcome.Success(
                bitmap = software,
                timestampMs = System.currentTimeMillis(),
                frameHash = stats.frameHash,
                meanLuma = stats.meanLuma,
                nonBlackRatio = stats.nonBlackRatio,
            )
        } catch (t: Throwable) {
            ScreenshotOutcome.Unavailable(t.message ?: "Screenshot conversion failed")
        } finally {
            runCatching { hardwareBuffer.close() }
        }
    }

    private fun isLiveSensitiveOrPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (runCatching { node.isPassword }.getOrDefault(false)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (runCatching { node.isAccessibilityDataSensitive }.getOrDefault(false)) return true
        }
        return false
    }

    private fun isTargetOrFocusedNodeSensitive(targetNodeId: Int?): Boolean {
        val root = findActiveRootNode() ?: return false
        return try {
            val targetNode = resolveTargetEditableNode(root, targetNodeId) ?: return false
            try {
                runCatching { targetNode.refresh() }
                isLiveSensitiveOrPasswordNode(targetNode)
            } finally {
                if (targetNode !== root) recycleLegacy(targetNode)
            }
        } finally {
            recycleLegacy(root)
        }
    }

    private fun tryPerformAccessibilityClick(
        nodeId: Int?,
        fallbackX: Int,
        fallbackY: Int,
        longClick: Boolean = false,
    ): Boolean {
        val root = findActiveRootNode() ?: return false
        return try {
            val locator = nodeId?.let { lastNodeLocators.get()[it] }
            val matched = locator?.let { findNodeMatchingLocator(root, it) }
                ?: findBestClickableNodeAtPoint(root, fallbackX, fallbackY)
                ?: return false
            try {
                // Live TOCTOU guard: refuse to click a password or sensitive node.
                runCatching { matched.refresh() }
                if (isLiveSensitiveOrPasswordNode(matched)) {
                    val pkg = lastWindowPackage.get().ifBlank { currentForegroundPackage() }
                    onSecureScreenDetected?.invoke(pkg, "Password or sensitive target detected")
                    return false
                }
                performClickOnNodeOrAncestor(matched, root, longClick)
            } finally {
                if (matched !== root) recycleLegacy(matched)
            }
        } finally {
            recycleLegacy(root)
        }
    }

    private fun performClickOnNodeOrAncestor(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        longClick: Boolean = false,
    ): Boolean {
        if (isLiveSensitiveOrPasswordNode(node)) return false
        val actionId = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        val supports = { n: AccessibilityNodeInfo -> if (longClick) n.isLongClickable || n.isClickable else n.isClickable }
        if (runCatching { supports(node) && node.performAction(actionId) }.getOrDefault(false)) {
            return true
        }
        var parent = runCatching { node.parent }.getOrNull()
        var hops = 0
        while (parent != null && hops < 5) {
            hops++
            val nextParent = runCatching { parent.parent }.getOrNull()
            try {
                if (isLiveSensitiveOrPasswordNode(parent)) {
                    nextParent?.let { if (it !== root) recycleLegacy(it) }
                    return false
                }
                if (runCatching { supports(parent) && parent.performAction(actionId) }.getOrDefault(false)) {
                    nextParent?.let { if (it !== root) recycleLegacy(it) }
                    return true
                }
            } finally {
                if (parent !== root) recycleLegacy(parent)
            }
            parent = nextParent
        }
        parent?.let { if (it !== root) recycleLegacy(it) }
        return runCatching { node.performAction(actionId) }.getOrDefault(false)
    }

    private fun performDirectionalScrollAction(node: AccessibilityNodeInfo, direction: ScrollDirection): Boolean {
        val directionalId = when (direction) {
            ScrollDirection.DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            ScrollDirection.UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            ScrollDirection.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            ScrollDirection.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        }
        if (runCatching { node.performAction(directionalId) }.getOrDefault(false)) {
            return true
        }
        val legacyAction = when (direction) {
            ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return runCatching { node.performAction(legacyAction) }.getOrDefault(false)
    }

    private fun findBestClickableNodeAtPoint(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var visited = 0

        fun search(node: AccessibilityNodeInfo, depth: Int) {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return
            visited++
            val rect = Rect()
            val got = runCatching { node.getBoundsInScreen(rect); true }.getOrDefault(false)
            if (got &&
                rect.contains(x, y) &&
                runCatching { node.isVisibleToUser }.getOrDefault(false) &&
                !isLiveSensitiveOrPasswordNode(node)
            ) {
                val clickable = runCatching { node.isClickable || node.isCheckable || node.isEditable }.getOrDefault(false)
                val area = rect.width().toLong() * rect.height().toLong()
                if (clickable && area in 1 until bestArea) {
                    best?.let { if (it !== root) recycleLegacy(it) }
                    best = if (node === root) root else AccessibilityNodeInfo.obtain(node)
                    bestArea = area
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                try {
                    search(child, depth + 1)
                } finally {
                    recycleLegacy(child)
                }
            }
        }

        search(root, 0)
        return best
    }

    private fun findFirstScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var visited = 0
        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return null
            visited++
            if (runCatching { node.isVisibleToUser && node.isScrollable }.getOrDefault(false)) {
                return node
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (found !== child) recycleLegacy(child)
                    return found
                }
                recycleLegacy(child)
            }
            return null
        }
        return search(root, 0)
    }

    private fun focusTargetNode(targetNodeId: Int) {
        val locator = lastNodeLocators.get()[targetNodeId] ?: return
        val root = findActiveRootNode() ?: return
        try {
            val targetNode = findNodeMatchingLocator(root, locator) ?: return
            try {
                if (isLiveSensitiveOrPasswordNode(targetNode)) return
                val alreadyFocused = runCatching { targetNode.isFocused }.getOrDefault(false)
                if (!alreadyFocused) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                } else if (SkydiveImeService.isActive() && !SkydiveImeService.hasInputConnection()) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }
            } finally {
                if (targetNode !== root) {
                    recycleLegacy(targetNode)
                }
            }
        } finally {
            recycleLegacy(root)
        }
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun abortAllGestures() {
        val pending = activeGestures.toList()
        activeGestures.clear()
        for (continuation in pending) {
            if (continuation.isActive) {
                continuation.resume(
                    ActionResult(
                        succeeded = false,
                        message = "Gesture aborted",
                        interruptedByUser = true,
                    ),
                )
            }
        }
    }

    private suspend fun dispatchGestureSuspending(
        gesture: GestureDescription,
        label: String,
    ): ActionResult = suspendCancellableCoroutine { cont ->
        val startedAt = SystemClock.elapsedRealtime()
        activeGestures.add(cont)
        cont.invokeOnCancellation {
            activeGestures.remove(cont)
        }

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                activeGestures.remove(cont)
                if (cont.isActive) {
                    cont.resume(
                        ActionResult(
                            succeeded = true,
                            message = "$label completed",
                            dispatchMs = elapsedSince(startedAt),
                        ),
                    )
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                activeGestures.remove(cont)
                onHardStopRequested?.invoke("User touched screen")
                if (cont.isActive) {
                    cont.resume(
                        ActionResult(
                            succeeded = false,
                            message = "Interrupted by user touch",
                            dispatchMs = elapsedSince(startedAt),
                            interruptedByUser = true,
                        ),
                    )
                }
            }
        }

        val dispatched = runCatching {
            dispatchGesture(gesture, callback, null)
        }.getOrDefault(false)

        if (!dispatched) {
            activeGestures.remove(cont)
            if (cont.isActive) {
                cont.resume(
                    ActionResult(
                        succeeded = false,
                        message = "$label rejected by system",
                        dispatchMs = elapsedSince(startedAt),
                    ),
                )
            }
        }
    }

    private fun findActiveRootNode(): AccessibilityNodeInfo? {
        runCatching { rootInActiveWindow }.getOrNull()?.let { return it }

        val windowList = runCatching { windows }.getOrNull().orEmpty()
        var bestAppWindow: AccessibilityWindowInfo? = null
        for (window in windowList) {
            val type = runCatching { window.type }.getOrNull() ?: continue
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) {
                continue
            }
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val activeOrFocused = runCatching { window.isFocused || window.isActive }.getOrDefault(false)
                if (activeOrFocused) {
                    runCatching { window.root }.getOrNull()?.let { return it }
                }
                val bestLayer = bestAppWindow?.let { runCatching { it.layer }.getOrDefault(Int.MIN_VALUE) } ?: Int.MIN_VALUE
                val currentLayer = runCatching { window.layer }.getOrDefault(Int.MIN_VALUE)
                if (bestAppWindow == null || currentLayer > bestLayer) {
                    bestAppWindow = window
                }
            }
        }
        return bestAppWindow?.let { runCatching { it.root }.getOrNull() }
    }

    private fun resolveTargetEditableNode(
        root: AccessibilityNodeInfo,
        targetNodeId: Int?,
    ): AccessibilityNodeInfo? {
        if (targetNodeId != null) {
            val locator = lastNodeLocators.get()[targetNodeId]
            if (locator != null) {
                findNodeMatchingLocator(root, locator)?.let { return it }
            }
        }

        runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()?.let { focused ->
            if (runCatching { focused.isEditable }.getOrDefault(false)) {
                return focused
            }
            if (focused !== root) {
                recycleLegacy(focused)
            }
        }

        return findFirstVisibleEditable(root)
    }

    private fun findNodeMatchingLocator(
        root: AccessibilityNodeInfo,
        locator: NodeLocator,
    ): AccessibilityNodeInfo? {
        var editableSeen = 0
        var visited = 0

        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return null
            visited++

            val rect = Rect()
            val gotBounds = runCatching {
                node.getBoundsInScreen(rect)
                true
            }.getOrDefault(false)
            val visible = gotBounds &&
                runCatching { node.isVisibleToUser }.getOrDefault(false) &&
                rect.width() > 0 &&
                rect.height() > 0
            val editable = runCatching { node.isEditable }.getOrDefault(false)

            if (visible && editable) {
                editableSeen++
            }

            val boundsMatch = rect.left == locator.bounds.left &&
                rect.top == locator.bounds.top &&
                rect.right == locator.bounds.right &&
                rect.bottom == locator.bounds.bottom
            val viewIdRes = runCatching { node.viewIdResourceName }.getOrNull()
            val viewIdMatch = locator.viewId.isNotEmpty() && viewIdRes == locator.viewId
            val ordinalMatch = locator.editableOrdinal > 0 && editable && editableSeen == locator.editableOrdinal

            if (visible && (editable || !locator.editable) && (boundsMatch || viewIdMatch || ordinalMatch)) {
                return node
            }

            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (found !== child) {
                        recycleLegacy(child)
                    }
                    return found
                }
                recycleLegacy(child)
            }
            return null
        }

        return search(root, 0)
    }

    private fun findFirstVisibleEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var visited = 0

        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return null
            visited++
            if (runCatching { node.isVisibleToUser && node.isEditable }.getOrDefault(false)) {
                return node
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (found !== child) {
                        recycleLegacy(child)
                    }
                    return found
                }
                recycleLegacy(child)
            }
            return null
        }

        return search(root, 0)
    }

    private fun readServiceDisplayDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun teardownConnection() {
        if (!connected.compareAndSet(true, false)) return
        consumedVolumeDown = false
        abortAllGestures()
        synchronized(clipboardLock) {
            pendingClipboardRestoreRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingClipboardRestoreRunnable = null
            activeClipboardToken = null
            savedUserClipboard = null
            hasSavedUserClipboard = false
        }
        runCatching {
            softKeyboardController.setShowMode(SHOW_MODE_AUTO)
        }
        lastNodeLocators.set(emptyMap())
        a11yReadGate.clearCache()
        raspShieldController = null
        runOnMain {
            overlayRenderer?.detach()
        }
        if (instance === this) {
            instance = null
        }
        onServiceConnectionChanged?.invoke(false)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun recycleLegacy(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun elapsedSince(startedAtMs: Long): Long =
        (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)

    companion object {
        private const val MAX_TRAVERSAL_NODES = 400
        private const val MAX_SNAPSHOT_RAW_NODES = 1_200L
        private const val MAX_TRAVERSAL_DEPTH = 32
        private const val SETTLE_POLL_INTERVAL_MS = 80L
        private const val WEBVIEW_HYDRATE_DELAY_MS = 180L
        private const val SCREENSHOT_TIMEOUT_MS = 3_000L
        private const val CLIPBOARD_RESTORE_DELAY_MS = 450L
        private const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"
        private const val AERO_CLIP_LABEL_PREFIX = "aero_input:"
        private const val EXTRA_AERO_CLIP_TOKEN = "aero.extra.CLIP_TOKEN"

        @Volatile
        var instance: SkydiveAccessibilityService? = null

        @Volatile
        var onHardStopRequested: ((String) -> Unit)? = null

        @Volatile
        var onSecureScreenDetected: ((String, String) -> Unit)? = null

        @Volatile
        var onServiceConnectionChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var isActivelyRunning: () -> Boolean = { false }

        @Volatile
        var overlayRenderer: OverlayRenderer? = null
            set(value) {
                val previous = field
                field = value
                val activeService = instance
                if (activeService != null && previous !== value) {
                    activeService.runOnMain {
                        previous?.detach()
                        if (activeService.raspShieldState()?.bankingDetected != true) {
                            value?.attach(activeService)
                        }
                    }
                }
            }
    }
}
