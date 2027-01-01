package com.example.makhoshelper.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import com.example.makhoshelper.MainActivity
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.makhoshelper.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.makhoshelper.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_ENABLE_ASSISTANT = "extra_enable_assistant"

        private const val CHANNEL_ID = "nxaim0zq_betting_capture"
        private const val NOTIF_ID = 4102

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var onStateChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var onFramePublished: (() -> Unit)? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        private fun notifyState(running: Boolean) {
            mainHandler.post { onStateChanged?.invoke(running) }
        }

        private const val MIN_FRAME_MS = 22L
        private val frameLock = Any()
        private var latestFrame: Bitmap? = null
        private var latestWidth = 0

        @Volatile
        var frameSeq: Long = 0L
            private set

        fun copyLatestFrameInto(dst: Bitmap?): Bitmap? {
            synchronized(frameLock) {
                val src = latestFrame ?: return null
                if (src.isRecycled || latestWidth <= 0 || src.height <= 0) return null
                return try {
                    val out = if (dst != null && !dst.isRecycled && dst.width == latestWidth && dst.height == src.height) {
                        dst
                    } else {
                        if (dst != null && !dst.isRecycled) dst.recycle()
                        Bitmap.createBitmap(latestWidth, src.height, Bitmap.Config.ARGB_8888)
                    }
                    Canvas(out).drawBitmap(src, 0f, 0f, null)
                    out
                } catch (_: Exception) {
                    null
                }
            }
        }

        fun copyLatestPixelsInto(dst: PixelFrame): Boolean {
            synchronized(frameLock) {
                val src = latestFrame ?: return false
                val w = latestWidth
                val h = src.height
                if (src.isRecycled || w <= 0 || h <= 0) return false
                return try {
                    val need = w * h
                    if (dst.pixels.size < need) {
                        dst.pixels = IntArray(need)
                    }
                    src.getPixels(dst.pixels, 0, w, 0, 0, w, h)
                    dst.width = w
                    dst.height = h
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun isLatestFrameOppRingOnly(): Boolean {
            synchronized(frameLock) {
                val src = latestFrame ?: return false
                val w = latestWidth
                val h = src.height
                if (src.isRecycled || w <= h || h <= 0) return false
                return try {
                    fun sampleYellow(left: Float, top: Float, rectW: Float, rectH: Float): Float {
                        val cols = 20
                        val rows = 20
                        var hits = 0
                        var total = 0
                        for (gy in 0 until rows) {
                            val y = (top + rectH * (gy + 0.5f) / rows).toInt().coerceIn(0, h - 1)
                            for (gx in 0 until cols) {
                                val x = (left + rectW * (gx + 0.5f) / cols).toInt().coerceIn(0, w - 1)
                                val p = src.getPixel(x, y)
                                val r = Color.red(p)
                                val g = Color.green(p)
                                val b = Color.blue(p)
                                if (r > 195 && g > 165 && b < 85 && (r - b) > 130 && (g - b) > 105) {
                                    hits++
                                }
                                total++
                            }
                        }
                        return if (total > 0) hits * 100f / total else 0f
                    }
                    val wf = w.toFloat()
                    val hf = h.toFloat()
                    val bot = sampleYellow(wf * 0.052f, hf * 0.865f, wf * 0.056f, hf * 0.118f)
                    val top = sampleYellow(wf * 0.052f, hf * 0.020f, wf * 0.056f, hf * 0.125f)
                    top >= 8f && bot < 2f
                } catch (_: Exception) {
                    false
                }
            }
        }

        private fun clearLatestFrame() {
            synchronized(frameLock) {
                val old = latestFrame
                latestFrame = null
                latestWidth = 0
                frameSeq++
                if (old != null && !old.isRecycled) {
                    old.recycle()
                }
            }
        }

        fun start(context: Context, resultCode: Int, data: Intent, enableAssistant: Boolean = false) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_ENABLE_ASSISTANT, enableAssistant)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ScreenCaptureService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingImage: Image? = null

    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDpi = 0
    private var lastFrameCopyMs = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCaptureAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        releaseCaptureResources()

        val thread = HandlerThread("NxaimScreenCapture").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = try {
            mpm?.getMediaProjection(resultCode, resultData)
        } catch (_: Exception) {
            null
        }
        if (projection == null) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        val enableAssistant = intent.getBooleanExtra(EXTRA_ENABLE_ASSISTANT, false)
        mediaProjection = projection
        projection.registerCallback(projectionCallback, captureHandler)
        captureHandler?.post {
            if (!setupOrResizeSurface()) return@post
            isRunning = true
            if (enableAssistant) {
                getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(MainActivity.KEY_ACTIVE_GAME, "makhos")
                    .putString(MainActivity.KEY_THINK_SPEED, MainActivity.SPEED_BETTING)
                    .putBoolean(MainActivity.KEY_ASSISTANT_ENABLED, true)
                    .apply()
            }
            notifyState(true)
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mediaProjection != null && isRunning) {
            captureHandler?.post { setupOrResizeSurface() }
        }
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "โหมดมหากษัตริย์เรียลไทม์",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setContentTitle("nxaim0zq • โหมดมหากษัตริย์")
            .setContentText("กำลังอ่านกระดานเรียลไทม์ (45 FPS)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun queryScreenSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), dm.densityDpi.coerceAtLeast(160))
        }
    }

    private fun setupOrResizeSurface(): Boolean {
        val projection = mediaProjection ?: return false
        val handler = captureHandler ?: return false
        val (w, h, dpi) = queryScreenSize()
        if (w == currentWidth && h == currentHeight && imageReader != null && virtualDisplay != null) {
            return true
        }

        currentWidth = w
        currentHeight = h
        currentDpi = dpi

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        newReader.setOnImageAvailableListener({ reader ->
            onImageAvailable(reader)
        }, handler)
        imageReader = newReader

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = try {
                projection.createVirtualDisplay(
                    "NxaimBettingDisplay",
                    w,
                    h,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    handler
                )
            } catch (_: Exception) {
                try { oldReader?.close() } catch (_: Exception) { }
                stopCaptureAndSelf()
                return false
            }
        } else {
            try {
                vd.resize(w, h, dpi)
                vd.surface = newReader.surface
            } catch (_: Exception) {
                try { vd.release() } catch (_: Exception) { }
                virtualDisplay = try {
                    projection.createVirtualDisplay(
                        "NxaimBettingDisplay",
                        w,
                        h,
                        dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        newReader.surface,
                        null,
                        handler
                    )
                } catch (_: Exception) {
                    try { oldReader?.close() } catch (_: Exception) { }
                    stopCaptureAndSelf()
                    return false
                }
            }
        }

        captureHandler?.removeCallbacks(publishPending)
        try { pendingImage?.close() } catch (_: Exception) { }
        pendingImage = null
        try { oldReader?.close() } catch (_: Exception) { }
        return true
    }

    private val publishPending = Runnable {
        val image = pendingImage ?: return@Runnable
        pendingImage = null
        lastFrameCopyMs = SystemClock.uptimeMillis()
        try {
            publish(image)
        } catch (_: Exception) {
        } finally {
            try { image.close() } catch (_: Exception) { }
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (reader !== imageReader) {
            try { reader.acquireLatestImage()?.close() } catch (_: Exception) { }
            return
        }
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try { pendingImage?.close() } catch (_: Exception) { }
        pendingImage = image
        val handler = captureHandler
        if (handler == null) {
            try { pendingImage?.close() } catch (_: Exception) { }
            pendingImage = null
            return
        }
        handler.removeCallbacks(publishPending)
        val wait = lastFrameCopyMs + MIN_FRAME_MS - SystemClock.uptimeMillis()
        if (wait <= 0L) publishPending.run() else handler.postDelayed(publishPending, wait)
    }

    private fun publish(image: Image) {
        val imgW = image.width
        val imgH = image.height
        if (imgW <= 0 || imgH <= 0) return
        val plane = image.planes[0]
        if (plane.pixelStride <= 0) return
        val paddedW = plane.rowStride / plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        synchronized(frameLock) {
            var dst = latestFrame
            if (dst == null || dst.isRecycled || dst.width != paddedW || dst.height != imgH) {
                if (dst != null && !dst.isRecycled) dst.recycle()
                dst = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
                latestFrame = dst
            }
            dst.copyPixelsFromBuffer(buffer)
            latestWidth = imgW
            frameSeq++
        }
        onFramePublished?.invoke()
    }

    private fun releaseCaptureResources() {
        val wasRunning = isRunning
        isRunning = false
        if (wasRunning) notifyState(false)
        val thread = captureThread
        captureThread = null
        captureHandler?.removeCallbacksAndMessages(null)
        captureHandler = null
        try { thread?.quitSafely() } catch (_: Exception) { }
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join(300) } catch (_: InterruptedException) { }
        }
        try { pendingImage?.close() } catch (_: Exception) { }
        pendingImage = null
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) { }
        try { mediaProjection?.stop() } catch (_: Exception) { }
        mediaProjection = null
        currentWidth = 0
        currentHeight = 0
        clearLatestFrame()
    }

    private fun stopCaptureAndSelf() {
        releaseCaptureResources()
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        releaseCaptureResources()
        super.onDestroy()
    }
}