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
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.makhoshelper.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.makhoshelper.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "nxaim0zq_betting_capture"
        private const val NOTIF_ID = 4102

        @Volatile
        var isRunning: Boolean = false
            private set

        private val frameLock = Any()
        private var latestFrame: Bitmap? = null

        fun copyLatestFrame(): Bitmap? {
            synchronized(frameLock) {
                val src = latestFrame ?: return null
                if (src.isRecycled) return null
                return try {
                    src.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Exception) {
                    null
                }
            }
        }

        private fun updateLatestFrame(newBitmap: Bitmap) {
            synchronized(frameLock) {
                val old = latestFrame
                latestFrame = newBitmap
                if (old != null && old !== newBitmap && !old.isRecycled) {
                    old.recycle()
                }
            }
        }

        private fun clearLatestFrame() {
            synchronized(frameLock) {
                val old = latestFrame
                latestFrame = null
                if (old != null && !old.isRecycled) {
                    old.recycle()
                }
            }
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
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
    private var scratchBitmap: Bitmap? = null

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

        mediaProjection = projection
        projection.registerCallback(projectionCallback, captureHandler)
        setupOrResizeSurface()
        isRunning = true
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
            .setContentText("กำลังอ่านกระดานเรียลไทม์ (10 FPS)")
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

    private fun setupOrResizeSurface() {
        val projection = mediaProjection ?: return
        val handler = captureHandler ?: return
        val (w, h, dpi) = queryScreenSize()
        if (w == currentWidth && h == currentHeight && imageReader != null && virtualDisplay != null) {
            return
        }

        currentWidth = w
        currentHeight = h
        currentDpi = dpi

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        newReader.setOnImageAvailableListener({ reader ->
            onImageAvailable(reader)
        }, handler)
        imageReader = newReader

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "NxaimBettingDisplay",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                handler
            )
        } else {
            try {
                vd.resize(w, h, dpi)
                vd.surface = newReader.surface
            } catch (_: Exception) {
                try { vd.release() } catch (_: Exception) { }
                virtualDisplay = projection.createVirtualDisplay(
                    "NxaimBettingDisplay",
                    w,
                    h,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    handler
                )
            }
        }

        try { oldReader?.close() } catch (_: Exception) { }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val now = System.currentTimeMillis()
            if (now - lastFrameCopyMs < 75L) return
            lastFrameCopyMs = now

            val imgW = image.width
            val imgH = image.height
            if (imgW <= 0 || imgH <= 0) return

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0) return
            val rowPadding = rowStride - pixelStride * imgW
            val paddedW = imgW + rowPadding / pixelStride

            var scratch = scratchBitmap
            if (scratch == null || scratch.isRecycled || scratch.width != paddedW || scratch.height != imgH) {
                if (scratch != null && !scratch.isRecycled) scratch.recycle()
                scratch = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
                scratchBitmap = scratch
            }

            buffer.rewind()
            scratch.copyPixelsFromBuffer(buffer)

            val cleanFrame = if (paddedW == imgW) {
                scratch.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createBitmap(scratch, 0, 0, imgW, imgH)
            }
            if (cleanFrame != null) {
                updateLatestFrame(cleanFrame)
            }
        } catch (_: Exception) {
        } finally {
            try { image.close() } catch (_: Exception) { }
        }
    }

    private fun releaseCaptureResources() {
        isRunning = false
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) { }
        try { mediaProjection?.stop() } catch (_: Exception) { }
        mediaProjection = null
        try { captureThread?.quitSafely() } catch (_: Exception) { }
        captureThread = null
        captureHandler = null
        val sb = scratchBitmap
        scratchBitmap = null
        if (sb != null && !sb.isRecycled) sb.recycle()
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
