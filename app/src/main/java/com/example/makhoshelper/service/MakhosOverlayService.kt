package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.TextView
import com.example.makhoshelper.engine.MakhosEngine
import kotlin.math.abs
import kotlin.math.sqrt

class MakhosOverlayService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var arrowOverlayView: MoveArrowView? = null
    private var hintBadgeView: TextView? = null
    private var scanButtonView: Button? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var isBusy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupOverlayViews()
    }

    private fun setupOverlayViews() {
        // 1. ชั้นวาดวงกลม/ลูกศร (กดทะลุได้)
        val arrowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        arrowOverlayView = MoveArrowView(this)
        windowManager.addView(arrowOverlayView, arrowParams)

        // 2. ป้ายบอกเลขตาเดินมุมบน (แตะเพื่อซ่อนลูกศร)
        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 110
        }
        hintBadgeView = TextView(this).apply {
            text = "Makhos v2 พร้อม — กด 'สแกน' ตอนตาเรา"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(210, 20, 20, 20))
            setPadding(24, 12, 24, 12)
            setOnClickListener {
                arrowOverlayView?.clear()
                text = "ซ่อนลูกศรแล้ว"
            }
        }
        windowManager.addView(hintBadgeView, badgeParams)

        // 3. ปุ่มลอย "สแกน" ไว้ล่างขวา ไม่บังกระดาน
        val btnParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 24
            y = 220
        }
        scanButtonView = Button(this).apply {
            text = "สแกน"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00FF66"))
            setPadding(28, 12, 28, 12)
            setOnClickListener { scanAndSuggest() }
        }
        windowManager.addView(scanButtonView, btnParams)
    }

    private fun scanAndSuggest() {
        if (isBusy) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            hintBadgeView?.text = "ต้องใช้ Android 11 ขึ้นไป"
            return
        }
        isBusy = true
        hintBadgeView?.text = "กำลังอ่านกระดาน..."
        // ซ่อนลูกศรชั่วคราวก่อนแคปหน้าจอเพื่อไม่ให้สีทับหมาก
        arrowOverlayView?.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        arrowOverlayView?.visibility = View.VISIBLE
                        val hwBuf = screenshot.hardwareBuffer
                        val bitmap = try {
                            Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hwBuf.close()
                        }
                        if (bitmap == null) {
                            hintBadgeView?.text = "อ่านภาพไม่สำเร็จ ลองใหม่"
                            isBusy = false
                            return
                        }
                        Thread {
                            try {
                                processBitmap(bitmap)
                            } finally {
                                bitmap.recycle()
                                isBusy = false
                            }
                        }.start()
                    }

                    override fun onFailure(errorCode: Int) {
                        arrowOverlayView?.visibility = View.VISIBLE
                        hintBadgeView?.text = "แคปจอไม่สำเร็จ ($errorCode)"
                        isBusy = false
                    }
                }
            )
        }, 90L)
    }

    private fun processBitmap(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        val boardLeft = 0f
        val boardSize = w.toFloat()
        val boardTop = h * 0.277f
        val cell = boardSize / 8f

        val board = Array(8) { IntArray(8) }
        var pCount = 0
        var oCount = 0

        for (r in 0..7) {
            for (c in 0..7) {
                // ช่องเล่น (สีเข้ม) คือ (r + c) % 2 == 1
                if ((r + c) % 2 == 1) {
                    val cx = (boardLeft + (c + 0.5f) * cell).toInt()
                    val cy = (boardTop + (r + 0.5f) * cell).toInt()
                    val rad = (cell * 0.16f).toInt().coerceAtLeast(4)
                    val piece = classifySquare(bitmap, cx, cy, rad)
                    board[r][c] = piece
                    if (piece > 0) pCount++
                    if (piece < 0) oCount++
                }
            }
        }

        if (pCount == 0 || oCount == 0) {
            mainHandler.post {
                arrowOverlayView?.clear()
                hintBadgeView?.text = "ไม่พบกระดาน GameIndy (เรา $pCount : ส้ม $oCount)"
            }
            return
        }

        mainHandler.post {
            hintBadgeView?.text = "กำลังคิด... (เรา $pCount : ส้ม $oCount)"
        }

        val bestMove = MakhosEngine.findBestMove(
            board = board,
            isPlayerTurn = true,
            maxDepth = 14,
            timeLimitMs = 1500L
        )

        mainHandler.post {
            if (bestMove == null) {
                arrowOverlayView?.clear()
                hintBadgeView?.text = "ไม่พบตาเดิน"
                return@post
            }
            hintBadgeView?.text = "แนะนำ: ${bestMove.toSquareNotation()} (แต้ม ${bestMove.score})"
            val fx = boardLeft + (bestMove.fromCol + 0.5f) * cell
            val fy = boardTop + (bestMove.fromRow + 0.5f) * cell
            val tx = boardLeft + (bestMove.toCol + 0.5f) * cell
            val ty = boardTop + (bestMove.toRow + 0.5f) * cell
            arrowOverlayView?.setMove(fx, fy, tx, ty, cell * 0.44f)
        }
    }

    /** แยกชนิดหมากจากค่าสีจริงของกระดาน GameIndy */
    private fun classifySquare(bmp: Bitmap, cx: Int, cy: Int, rad: Int): Int {
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumR2 = 0.0
        var n = 0

        val xMin = (cx - rad).coerceAtLeast(0)
        val xMax = (cx + rad).coerceAtMost(bmp.width - 1)
        val yMin = (cy - rad).coerceAtLeast(0)
        val yMax = (cy + rad).coerceAtMost(bmp.height - 1)

        var y = yMin
        while (y <= yMax) {
            var x = xMin
            while (x <= xMax) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px).toDouble()
                val g = Color.green(px).toDouble()
                val b = Color.blue(px).toDouble()
                sumR += r
                sumG += g
                sumB += b
                sumR2 += r * r
                n++
                x += 2
            }
            y += 2
        }
        if (n == 0) return MakhosEngine.EMPTY

        val meanR = sumR / n
        val meanG = sumG / n
        val meanB = sumB / n
        val varR = (sumR2 / n) - (meanR * meanR)
        val stdR = sqrt(varR.coerceAtLeast(0.0))

        return when {
            stdR > 32.0 -> MakhosEngine.O_MAN
            abs(meanR - meanG) < 25.0 && meanB > 110.0 -> MakhosEngine.P_MAN
            else -> MakhosEngine.EMPTY
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        arrowOverlayView?.let { windowManager.removeView(it) }
        hintBadgeView?.let { windowManager.removeView(it) }
        scanButtonView?.let { windowManager.removeView(it) }
    }

    private class MoveArrowView(service: AccessibilityService) : View(service) {
        private var hasMove = false
        private var fx = 0f; private var fy = 0f
        private var tx = 0f; private var ty = 0f
        private var radius = 40f

        private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FF66")
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 0, 255, 102)
            style = Paint.Style.FILL
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFE600")
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
        }

        fun setMove(fromX: Float, fromY: Float, toX: Float, toY: Float, r: Float) {
            fx = fromX; fy = fromY; tx = toX; ty = toY; radius = r
            hasMove = true
            invalidate()
        }

        fun clear() {
            hasMove = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!hasMove) return
            canvas.drawCircle(fx, fy, radius, srcPaint)
            canvas.drawCircle(tx, ty, radius, dstPaint)
            canvas.drawCircle(tx, ty, radius, srcPaint)
            canvas.drawLine(fx, fy, tx, ty, linePaint)
        }
    }
}
