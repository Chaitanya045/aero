package com.skydive.mobile.system

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class CapturedFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val meanLuma: Double,
    val frameHash: Long,
    val timestampMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedFrame) return false
        return width == other.width &&
            height == other.height &&
            meanLuma == other.meanLuma &&
            frameHash == other.frameHash &&
            timestampMs == other.timestampMs &&
            jpegBytes.contentEquals(other.jpegBytes)
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + meanLuma.hashCode()
        result = 31 * result + frameHash.hashCode()
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/**
 * Android 14-16 compliant MediaProjection foreground service (API 28-29 primary / API 30+ fallback
 * when AccessibilityService.takeScreenshot() is unavailable), featuring clean orientation/rotation
 * VirtualDisplay resizing, raw bitmap single-pass handoff, and FLAG_SECURE black-frame detection.
 */
class ScreenCaptureService : Service() {

    private val stopping = AtomicBoolean(false)
    private val captureLock = Any()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var currentTargetW: Int = 0
    private var currentTargetH: Int = 0
    private var currentDensityDpi: Int = 0

    private var reusableBitmap: Bitmap? = null
    private var rowBuffer: ByteArray? = null
    private var lastEncodedHash: Long = 0L
    private var lastEncodedAtMs: Long = 0L
    private var inSecureFrameState: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        // Android 14+ requirement: enter foreground with mediaProjection type BEFORE getMediaProjection().
        promoteToForeground()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode == Int.MIN_VALUE || resultData == null) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        startProjectionPipeline(resultCode, resultData)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        resizeProjectionIfNeeded()
    }

    override fun onDestroy() {
        stopping.set(true)
        cleanupResources()
        super.onDestroy()
    }

    /**
     * Returns an immutable-safe ARGB_8888 copy of the latest non-secure raw frame bitmap so
     * [SomAnnotator.processBitmapSinglePass] can resize, annotate, mask PII, and encode once
     * without double-JPEG loss.
     */
    fun copyLatestRawBitmap(): Bitmap? = synchronized(captureLock) {
        if (stopping.get() || inSecureFrameState) return@synchronized null
        val bmp = reusableBitmap ?: return@synchronized null
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return@synchronized null
        runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    private fun promoteToForeground() {
        ensureNotificationChannel()
        val notification = buildCaptureNotification()
        val fgsType = resolveForegroundServiceTypes()

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (_: SecurityException) {
            // If Android 14+ rejects microphone FGS type from background state, fall back to mediaProjection only.
            val projectionOnlyType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, projectionOnlyType)
        }
    }

    private fun resolveForegroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasMicPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMicPermission) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        return type
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AERO Screen Capture",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Active while AERO observes the screen for assistant tasks."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildCaptureNotification(): Notification {
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("AERO screen vision active")
            .setContentText("Tap Stop to end screen capture immediately.")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPendingIntent,
            )
            .build()
    }

    private fun startProjectionPipeline(resultCode: Int, resultData: Intent) {
        cleanupResources()
        stopping.set(false)

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            stopCaptureAndSelf()
            return
        }

        val projection = runCatching {
            projectionManager.getMediaProjection(resultCode, resultData)
        }.getOrNull()

        if (projection == null) {
            stopCaptureAndSelf()
            return
        }

        val thread = HandlerThread("SkydiveScreenCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler
        mediaProjection = projection

        // Android 14+ requirement: register MediaProjection.Callback BEFORE createVirtualDisplay().
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Handler(Looper.getMainLooper()).post { stopCaptureAndSelf() }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                resizeProjectionIfNeeded()
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, handler)

        val (targetW, targetH) = computeScaledDimensions()
        val densityDpi = resources.displayMetrics.densityDpi
        currentTargetW = targetW
        currentTargetH = targetH
        currentDensityDpi = densityDpi

        val reader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, MAX_IMAGES)
        reader.setOnImageAvailableListener({ availableReader ->
            processAvailableImage(availableReader)
        }, handler)
        imageReader = reader

        val display = runCatching {
            projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                targetW,
                targetH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        }.getOrNull()

        if (display == null) {
            stopCaptureAndSelf()
            return
        }

        virtualDisplay = display
        registerDisplayRotationListener(handler)
        activeInstance = this
        runningFlag.set(true)
        onCaptureStateChanged?.invoke(true)
    }

    private fun registerDisplayRotationListener(handler: Handler) {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    resizeProjectionIfNeeded()
                }
            }
        }
        displayListener = listener
        runCatching { dm.registerDisplayListener(listener, handler) }
    }

    private fun resizeProjectionIfNeeded() {
        synchronized(captureLock) {
            if (stopping.get()) return
            val vd = virtualDisplay ?: return
            val handler = captureHandler ?: return
            val (newW, newH) = computeScaledDimensions()
            val newDpi = resources.displayMetrics.densityDpi
            if (newW == currentTargetW && newH == currentTargetH && newDpi == currentDensityDpi) {
                return
            }

            val oldReader = imageReader
            val newReader = runCatching {
                ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, MAX_IMAGES)
            }.getOrNull() ?: return

            newReader.setOnImageAvailableListener({ availableReader ->
                processAvailableImage(availableReader)
            }, handler)

            val resized = runCatching {
                vd.resize(newW, newH, newDpi)
                vd.surface = newReader.surface
                true
            }.getOrDefault(false)

            if (!resized) {
                runCatching { newReader.close() }
                return
            }

            imageReader = newReader
            currentTargetW = newW
            currentTargetH = newH
            currentDensityDpi = newDpi
            lastEncodedHash = 0L
            lastEncodedAtMs = 0L
            reusableBitmap?.let { if (!it.isRecycled) it.recycle() }
            reusableBitmap = null

            runCatching {
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
            }
        }
    }

    private fun computeScaledDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val rawW: Int
        val rawH: Int
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            rawW = bounds.width().coerceAtLeast(16)
            rawH = bounds.height().coerceAtLeast(16)
        } else if (wm != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            rawW = metrics.widthPixels.coerceAtLeast(16)
            rawH = metrics.heightPixels.coerceAtLeast(16)
        } else {
            val dm = resources.displayMetrics
            rawW = dm.widthPixels.coerceAtLeast(16)
            rawH = dm.heightPixels.coerceAtLeast(16)
        }

        val scale = if (rawW > MAX_CAPTURE_WIDTH) {
            MAX_CAPTURE_WIDTH.toDouble() / rawW.toDouble()
        } else {
            1.0
        }
        val scaledW = roundToMultipleOf16((rawW * scale).toInt())
        val scaledH = roundToMultipleOf16((rawH * scale).toInt())
        return scaledW to scaledH
    }

    private fun roundToMultipleOf16(value: Int): Int {
        val rounded = (value / 16) * 16
        return rounded.coerceAtLeast(16)
    }

    private fun processAvailableImage(reader: ImageReader) {
        var notifySecureLuma: Double? = null
        synchronized(captureLock) {
            if (stopping.get() || imageReader !== reader) return
            val image: Image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
            try {
                if (stopping.get()) return
                val width = image.width
                val height = image.height
                val plane = image.planes.firstOrNull() ?: return
                val buffer = plane.buffer ?: return
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                if (width <= 0 || height <= 0 || pixelStride < 4) return

                val (meanLuma, frameHash) = sampleGridStats(buffer, width, height, pixelStride, rowStride)
                val nowMs = SystemClock.elapsedRealtime()

                // FLAG_SECURE surfaces render blacked-out frames in MediaProjection.
                if (meanLuma < SECURE_LUMA_THRESHOLD) {
                    if (stopping.get()) return
                    latestCapturedFrame = CapturedFrame(
                        jpegBytes = ByteArray(0),
                        width = width,
                        height = height,
                        meanLuma = meanLuma,
                        frameHash = frameHash,
                        timestampMs = System.currentTimeMillis(),
                    )
                    if (!inSecureFrameState) {
                        inSecureFrameState = true
                        notifySecureLuma = meanLuma
                    }
                } else {
                    inSecureFrameState = false

                    val previous = latestCapturedFrame
                    val needsEncode = previous == null ||
                        previous.jpegBytes.isEmpty() ||
                        frameHash != lastEncodedHash ||
                        (nowMs - lastEncodedAtMs) >= CHANGE_GATE_INTERVAL_MS

                    if (!needsEncode || stopping.get()) return

                    val jpegBytes = copyAndEncodeRgbaToJpeg(buffer, width, height, pixelStride, rowStride)
                    if (stopping.get()) return
                    lastEncodedHash = frameHash
                    lastEncodedAtMs = nowMs
                    latestCapturedFrame = CapturedFrame(
                        jpegBytes = jpegBytes,
                        width = width,
                        height = height,
                        meanLuma = meanLuma,
                        frameHash = frameHash,
                        timestampMs = System.currentTimeMillis(),
                    )
                }
            } finally {
                image.close()
            }
        }

        notifySecureLuma?.let { luma ->
            onSecureFrameDetected?.invoke(luma)
        }
    }

    private fun sampleGridStats(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
    ): Pair<Double, Long> {
        val limit = buffer.limit()
        var lumaSum = 0L
        var sampleCount = 0
        var hash = FNV_OFFSET_BASIS

        // Sample only the interior content region (x: 5%..95%, y: 10%..88%) so bright
        // system status/nav bars do not pollute meanLuma on FLAG_SECURE screens.
        val minX = (width * 0.05).toInt().coerceIn(0, width - 1)
        val maxX = (width * 0.95).toInt().coerceIn(minX, width - 1)
        val minY = (height * 0.10).toInt().coerceIn(0, height - 1)
        val maxY = (height * 0.88).toInt().coerceIn(minY, height - 1)
        val denom = (SAMPLE_GRID_SIZE - 1).coerceAtLeast(1)

        for (gy in 0 until SAMPLE_GRID_SIZE) {
            val y = (minY + (gy * (maxY - minY)) / denom).coerceIn(minY, maxY)
            val rowOffset = y * rowStride
            for (gx in 0 until SAMPLE_GRID_SIZE) {
                val x = (minX + (gx * (maxX - minX)) / denom).coerceIn(minX, maxX)
                val idx = rowOffset + x * pixelStride
                if (idx + 2 >= limit) continue

                val r = buffer.get(idx).toInt() and 0xFF
                val g = buffer.get(idx + 1).toInt() and 0xFF
                val b = buffer.get(idx + 2).toInt() and 0xFF

                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                lumaSum += luma
                sampleCount++

                val quantized = ((r ushr 3) shl 10) or ((g ushr 3) shl 5) or (b ushr 3)
                hash = (hash xor quantized.toLong()) * FNV_PRIME
            }
        }

        val meanLuma = if (sampleCount > 0) lumaSum.toDouble() / sampleCount.toDouble() else 0.0
        return meanLuma to hash
    }

    private fun copyAndEncodeRgbaToJpeg(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
    ): ByteArray {
        val bitmap = obtainBitmap(width, height)
        val rgbaRowBytes = width * 4
        buffer.rewind()

        if (pixelStride == 4 && rowStride == rgbaRowBytes) {
            bitmap.copyPixelsFromBuffer(buffer)
        } else {
            val packedSize = rgbaRowBytes * height
            val packed = obtainRowBuffer(packedSize)
            val limit = buffer.limit()
            if (pixelStride == 4) {
                for (row in 0 until height) {
                    val srcOffset = row * rowStride
                    val copyLen = rgbaRowBytes.coerceAtMost((limit - srcOffset).coerceAtLeast(0))
                    if (copyLen <= 0) break
                    buffer.position(srcOffset)
                    buffer.get(packed, row * rgbaRowBytes, copyLen)
                }
            } else {
                var dst = 0
                for (row in 0 until height) {
                    val rowOffset = row * rowStride
                    for (col in 0 until width) {
                        val src = rowOffset + col * pixelStride
                        if (src + 3 >= limit) break
                        packed[dst++] = buffer.get(src)
                        packed[dst++] = buffer.get(src + 1)
                        packed[dst++] = buffer.get(src + 2)
                        packed[dst++] = buffer.get(src + 3)
                    }
                }
            }
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed, 0, packedSize))
        }

        val out = ByteArrayOutputStream(24 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return out.toByteArray()
    }

    private fun obtainBitmap(width: Int, height: Int): Bitmap {
        val existing = reusableBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            reusableBitmap = it
        }
    }

    private fun obtainRowBuffer(size: Int): ByteArray {
        val existing = rowBuffer
        if (existing != null && existing.size >= size) {
            return existing
        }
        return ByteArray(size).also { rowBuffer = it }
    }

    private fun stopCaptureAndSelf() {
        if (!stopping.compareAndSet(false, true)) return
        cleanupResources()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        val wasRunning = runningFlag.getAndSet(false)
        if (activeInstance === this) {
            activeInstance = null
        }

        displayListener?.let { listener ->
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            runCatching { dm?.unregisterDisplayListener(listener) }
        }
        displayListener = null

        synchronized(captureLock) {
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null

            runCatching {
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            }
            imageReader = null

            val callback = projectionCallback
            val projection = mediaProjection
            projectionCallback = null
            mediaProjection = null
            if (projection != null) {
                if (callback != null) {
                    runCatching { projection.unregisterCallback(callback) }
                }
                runCatching { projection.stop() }
            }

            runCatching { captureThread?.quitSafely() }
            captureThread = null
            captureHandler = null

            reusableBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            reusableBitmap = null
            rowBuffer = null
            currentTargetW = 0
            currentTargetH = 0
            currentDensityDpi = 0
            lastEncodedHash = 0L
            lastEncodedAtMs = 0L
            inSecureFrameState = false
            latestCapturedFrame = null
        }

        if (wasRunning) {
            onCaptureStateChanged?.invoke(false)
        }
    }

    companion object {
        private const val CHANNEL_ID = "skydive_capture"
        private const val NOTIFICATION_ID = 4201
        private const val STOP_REQUEST_CODE = 4202
        private const val VIRTUAL_DISPLAY_NAME = "SkydiveScreenCapture"
        private const val ACTION_START = "com.skydive.mobile.action.START_CAPTURE"
        private const val ACTION_STOP = "com.skydive.mobile.action.STOP_CAPTURE"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val MAX_CAPTURE_WIDTH = 720
        private const val MAX_IMAGES = 2
        private const val SAMPLE_GRID_SIZE = 32
        private const val SECURE_LUMA_THRESHOLD = 2.0
        private const val CHANGE_GATE_INTERVAL_MS = 1_200L
        private const val JPEG_QUALITY = 75
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L

        private val runningFlag = AtomicBoolean(false)

        @Volatile
        private var activeInstance: ScreenCaptureService? = null

        @Volatile
        private var latestCapturedFrame: CapturedFrame? = null

        @Volatile
        var onCaptureStateChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var onSecureFrameDetected: ((Double) -> Unit)? = null

        val isRunning: Boolean
            get() = runningFlag.get()

        fun latestFrame(): CapturedFrame? = latestCapturedFrame

        fun latestRawBitmapCopy(): Bitmap? = activeInstance?.copyLatestRawBitmap()

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context.applicationContext, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            if (isRunning) {
                runCatching { appCtx.startService(intent) }
                    .onFailure { appCtx.stopService(Intent(appCtx, ScreenCaptureService::class.java)) }
            } else {
                runCatching { appCtx.stopService(Intent(appCtx, ScreenCaptureService::class.java)) }
            }
        }
    }
}
