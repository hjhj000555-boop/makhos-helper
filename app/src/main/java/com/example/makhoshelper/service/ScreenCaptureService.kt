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
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArraySet

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureSvc"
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
        var isStarting: Boolean = false
            private set

        @Volatile
        private var activeInstance: ScreenCaptureService? = null

        private val tokenLock = Any()
        private var pendingResultCode: Int = Activity.RESULT_CANCELED
        private var pendingResultData: Intent? = null

        private val stateListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

        @Volatile
        var onFramePublished: (() -> Unit)? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        fun addStateListener(listener: (Boolean) -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: (Boolean) -> Unit) {
            stateListeners.remove(listener)
        }

        private fun notifyState(running: Boolean) {
            mainHandler.post {
                for (listener in stateListeners) {
                    try {
                        listener.invoke(running)
                    } catch (_: Exception) {
                    }
                }
            }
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
            synchronized(tokenLock) {
                pendingResultCode = resultCode
                pendingResultData = data
            }
            isStarting = true
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_ENABLE_ASSISTANT, enableAssistant)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Throwable) {
                Log.e(TAG, "startForegroundService failed", e)
                synchronized(tokenLock) {
                    pendingResultCode = Activity.RESULT_CANCELED
                    pendingResultData = null
                }
                isStarting = false
                if (enableAssistant) {
                    context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putString(MainActivity.KEY_ACTIVE_GAME, "makhos")
                        .putString(MainActivity.KEY_THINK_SPEED, MainActivity.SPEED_BETTING)
                        .putBoolean(MainActivity.KEY_ASSISTANT_ENABLED, true)
                        .apply()
                }
                notifyState(false)
            }
        }

        fun stop(context: Context) {
            synchronized(tokenLock) {
                pendingResultCode = Activity.RESULT_CANCELED
                pendingResultData = null
            }
            isStarting = false
            try {
                activeInstance?.stopCaptureAndSelf()
            } catch (_: Exception) {
            }
            try {
                context.stopService(Intent(context, ScreenCaptureService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private val surfaceLock = Any()
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingImage: Image? = null
    private var displayListenerRegistered = false
    private var rowScratch: IntArray = IntArray(0)

    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDpi = 0
    private var lastFrameCopyMs = 0L

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && mediaProjection != null && isRunning) {
                captureHandler?.post {
                    synchronized(surfaceLock) {
                        if (mediaProjection != null && isRunning) {
                            setupOrResizeSurfaceLocked()
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun failStart(enableAssistant: Boolean): Int {
        isStarting = false
        stopCaptureAndSelf()
        if (enableAssistant) {
            getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(MainActivity.KEY_ACTIVE_GAME, "makhos")
                .putString(MainActivity.KEY_THINK_SPEED, MainActivity.SPEED_BETTING)
                .putBoolean(MainActivity.KEY_ASSISTANT_ENABLED, true)
                .apply()
        }
        notifyState(false)
        return START_NOT_STICKY
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        if (intent == null || intent.action == ACTION_STOP) {
            isStarting = false
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        val enableAssistant = intent.getBooleanExtra(EXTRA_ENABLE_ASSISTANT, false)

        if (!startForegroundCompat()) {
            return failStart(enableAssistant)
        }

        val stagedCode: Int
        val stagedData: Intent?
        synchronized(tokenLock) {
            stagedCode = pendingResultCode
            stagedData = pendingResultData
            pendingResultCode = Activity.RESULT_CANCELED
            pendingResultData = null
        }

        val intentCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val intentData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        val resultCode = if (stagedData != null && stagedCode == Activity.RESULT_OK) stagedCode else intentCode
        val resultData = stagedData ?: intentData

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.e(TAG, "Missing MediaProjection token (code=$resultCode, hasData=${resultData != null})")
            return failStart(enableAssistant)
        }

        releaseCaptureResources(notify = false)

        val thread = HandlerThread("NxaimScreenCapture").apply { start() }
        val handler = Handler(thread.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = try {
            mpm?.getMediaProjection(resultCode, resultData)
        } catch (e: Throwable) {
            Log.e(TAG, "getMediaProjection failed", e)
            null
        }
        if (projection == null) {
            try { thread.quitSafely() } catch (_: Exception) { }
            return failStart(enableAssistant)
        }

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (mediaProjection === projection) {
                    stopCaptureAndSelf()
                }
            }
        }

        val surfaceOk = synchronized(surfaceLock) {
            captureThread = thread
            captureHandler = handler
            mediaProjection = projection
            projectionCallback = cb
            try {
                projection.registerCallback(cb, handler)
            } catch (e: Throwable) {
                Log.e(TAG, "registerCallback failed", e)
                return@synchronized false
            }
            registerDisplayListenerSafe(handler)
            setupOrResizeSurfaceLocked()
        }

        if (!surfaceOk) {
            Log.e(TAG, "setupOrResizeSurfaceLocked failed on start")
            return failStart(enableAssistant)
        }

        isRunning = true
        isStarting = false
        if (enableAssistant) {
            getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(MainActivity.KEY_ACTIVE_GAME, "makhos")
                .putString(MainActivity.KEY_THINK_SPEED, MainActivity.SPEED_BETTING)
                .putBoolean(MainActivity.KEY_ASSISTANT_ENABLED, true)
                .apply()
        }
        notifyState(true)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mediaProjection != null && isRunning) {
            captureHandler?.post {
                synchronized(surfaceLock) {
                    if (mediaProjection != null && isRunning) {
                        setupOrResizeSurfaceLocked()
                    }
                }
            }
        }
    }

    private fun registerDisplayListenerSafe(handler: Handler) {
        if (displayListenerRegistered) return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            if (dm != null) {
                dm.registerDisplayListener(displayListener, handler)
                displayListenerRegistered = true
            }
        } catch (_: Throwable) {
        }
    }

    private fun unregisterDisplayListenerSafe() {
        if (!displayListenerRegistered) return
        displayListenerRegistered = false
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundCompat(): Boolean {
        return try {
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
            true
        } catch (e: Throwable) {
            Log.e(TAG, "startForegroundCompat failed", e)
            false
        }
    }

    /**
     * Queries full physical display bounds and density without calling WindowManager directly on a
     * non-visual Service Context (avoids Android 12+ visual-context violations while staying exact across rotations).
     */
    private fun queryScreenSize(): Triple<Int, Int, Int> {
        val fallbackDm = resources.displayMetrics
        var dpi = fallbackDm.densityDpi.coerceAtLeast(160)
        val dmService = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dmService?.getDisplay(Display.DEFAULT_DISPLAY)

        if (Build.VERSION.SDK_INT >= 30 && display != null) {
            try {
                val winCtx = createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
                val wm = winCtx.getSystemService(WindowManager::class.java)
                val bounds = wm?.maximumWindowMetrics?.bounds
                val cfgDpi = winCtx.resources.configuration.densityDpi
                if (cfgDpi > 0) dpi = cfgDpi.coerceAtLeast(160)
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return Triple(bounds.width(), bounds.height(), dpi)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "WindowContext metrics unavailable, falling back to Display", e)
            }
        }

        if (display != null) {
            try {
                val realDm = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(realDm)
                if (realDm.densityDpi > 0) dpi = realDm.densityDpi.coerceAtLeast(160)
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    return Triple(realDm.widthPixels, realDm.heightPixels, dpi)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Display.getRealMetrics fallback failed", e)
            }
        }

        return Triple(
            fallbackDm.widthPixels.coerceAtLeast(1),
            fallbackDm.heightPixels.coerceAtLeast(1),
            dpi
        )
    }

    private fun setupOrResizeSurfaceLocked(): Boolean {
        val projection = mediaProjection ?: return false
        val handler = captureHandler ?: return false
        val (w, h, dpi) = try {
            queryScreenSize()
        } catch (e: Throwable) {
            Log.e(TAG, "queryScreenSize failed", e)
            return false
        }
        if (w == currentWidth && h == currentHeight && imageReader != null && virtualDisplay != null) {
            return true
        }

        val oldReader = imageReader
        val newReader = try {
            ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        } catch (e: Throwable) {
            Log.e(TAG, "ImageReader.newInstance($w, $h) failed", e)
            return false
        }
        newReader.setOnImageAvailableListener({ reader ->
            onImageAvailable(reader)
        }, handler)

        val vd = virtualDisplay
        if (vd == null) {
            val created = try {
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
            } catch (e: Throwable) {
                Log.e(TAG, "createVirtualDisplay failed", e)
                null
            }
            if (created == null) {
                try { newReader.close() } catch (_: Exception) { }
                return false
            }
            virtualDisplay = created
        } else {
            try {
                vd.resize(w, h, dpi)
                vd.surface = newReader.surface
            } catch (e: Throwable) {
                Log.e(TAG, "VirtualDisplay resize($w, $h) failed", e)
                try { newReader.close() } catch (_: Exception) { }
                return false
            }
        }

        currentWidth = w
        currentHeight = h
        currentDpi = dpi
        imageReader = newReader

        handler.removeCallbacks(publishPending)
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
        } catch (_: Throwable) {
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
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride < imgW * pixelStride) return
        val paddedW = rowStride / pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        val fullPaddedBytes = paddedW * imgH * 4
        var published = false
        synchronized(frameLock) {
            if (rowStride == paddedW * 4 && pixelStride == 4 && buffer.remaining() >= fullPaddedBytes) {
                var dst = latestFrame
                if (dst == null || dst.isRecycled || dst.width != paddedW || dst.height != imgH) {
                    if (dst != null && !dst.isRecycled) dst.recycle()
                    dst = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
                    latestFrame = dst
                }
                dst.copyPixelsFromBuffer(buffer)
                latestWidth = imgW
                frameSeq++
                published = true
            } else if (pixelStride == 4 && buffer.remaining() >= (imgH - 1) * rowStride + imgW * 4) {
                var dst = latestFrame
                if (dst == null || dst.isRecycled || dst.width != imgW || dst.height != imgH) {
                    if (dst != null && !dst.isRecycled) dst.recycle()
                    dst = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                    latestFrame = dst
                }
                if (rowScratch.size < imgW) {
                    rowScratch = IntArray(imgW)
                }
                val scratch = rowScratch
                buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (row in 0 until imgH) {
                    buffer.position(row * rowStride)
                    val intBuf = buffer.asIntBuffer()
                    intBuf.get(scratch, 0, imgW)
                    for (x in 0 until imgW) {
                        val px = scratch[x]
                        val r = px and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = (px ushr 16) and 0xFF
                        val a = (px ushr 24) and 0xFF
                        scratch[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    dst.setPixels(scratch, 0, imgW, 0, row, imgW, 1)
                }
                latestWidth = imgW
                frameSeq++
                published = true
            }
        }
        if (published) {
            onFramePublished?.invoke()
        }
    }

    private fun releaseCaptureResources(notify: Boolean = true) {
        val wasRunning = isRunning
        isRunning = false
        unregisterDisplayListenerSafe()
        val thread: HandlerThread?
        val proj: MediaProjection?
        val cb: MediaProjection.Callback?
        synchronized(surfaceLock) {
            thread = captureThread
            captureThread = null
            captureHandler?.removeCallbacksAndMessages(null)
            captureHandler = null
            try { pendingImage?.close() } catch (_: Exception) { }
            pendingImage = null
            try { virtualDisplay?.release() } catch (_: Exception) { }
            virtualDisplay = null
            try { imageReader?.close() } catch (_: Exception) { }
            imageReader = null
            proj = mediaProjection
            cb = projectionCallback
            mediaProjection = null
            projectionCallback = null
            currentWidth = 0
            currentHeight = 0
        }
        try { thread?.quitSafely() } catch (_: Exception) { }
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join(300) } catch (_: InterruptedException) { }
        }
        if (proj != null && cb != null) {
            try { proj.unregisterCallback(cb) } catch (_: Exception) { }
        }
        try { proj?.stop() } catch (_: Exception) { }
        clearLatestFrame()
        if (notify && wasRunning) {
            notifyState(false)
        }
    }

    private fun stopCaptureAndSelf() {
        isStarting = false
        releaseCaptureResources(notify = true)
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        try {
            stopSelf()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        isStarting = false
        if (activeInstance === this) {
            activeInstance = null
        }
        releaseCaptureResources(notify = true)
        super.onDestroy()
    }
}