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
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

class MakhosOverlayService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var arrowOverlayView: MoveArrowView? = null
    private var hintBadgeView: TextView? = null
    private var scanButtonView: Button? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var isScanning = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupOverlayViews()
    }

    private fun setupOverlayViews() {
        // 1. ชั้นวาดวงกลม/ลูกศร เต็มจอแบบไม่เลื่อนตามแถบสถานะ
        val arrowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        arrowOverlayView = MoveArrowView(this)
        windowManager.addView(arrowOverlayView, arrowParams)

        // 2. ป้ายข้อความแนะนำด้านบน
        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 140
        }
        hintBadgeView = TextView(this).apply {
            text = "Makhos Helper v2.1 พร้อมสแกน"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(215, 18, 18, 18))
            setPadding(28, 14, 28, 14)
        }
        windowManager.addView(hintBadgeView, badgeParams)

        // 3. ปุ่มลอย "สแกน" ด้านขวาล่าง
        val btnParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 24
            y = 260
        }
        scanButtonView = Button(this).apply {
            text = "สแกน"
            textSize = 15f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00FF66"))
            setPadding(36, 18, 36, 18)
            setOnClickListener { triggerScan() }
        }
        windowManager.addView(scanButtonView, btnParams)
    }

    private fun triggerScan() {
        if (isScanning) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            hintBadgeView?.text = "ต้องใช้ Android 11 ขึ้นไป"
            return
        }

        isScanning = true
        hintBadgeView?.text = "กำลังสแกน..."
        // ซ่อนวงกลมเก่าก่อนจับภาพ จะได้ไม่ติดสีเขียวไปปนตอนอ่านหมาก
        arrowOverlayView?.clear()

        mainHandler.postDelayed({
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        val softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuffer.close()

                        if (softBitmap == null) {
                            finishScan("จับภาพไม่สำเร็จ")
                            return
                        }

                        worker.execute {
                            processBoardBitmap(softBitmap)
                            softBitmap.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        finishScan("สแกนไม่ผ่าน (code $errorCode)")
                    }
                }
            )
        }, 120L)
    }

    private fun processBoardBitmap(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val boardLeft = 0f
        val boardSize = w.toFloat()
        val boardTop = h * 0.277f
        val cell = boardSize / 8f

        // 1) อ่านสีดิบบนทั้ง 32 ช่องดำ (r+c เป็นเลขคี่)
        val raw = Array(8) { IntArray(8) } // 0=empty, 1=white, 2=orange
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1) {
                    val cx = (boardLeft + (c + 0.5f) * cell).toInt()
                    val cy = (boardTop + (r + 0.5f) * cell).toInt()
                    val rad = (cell * 0.24f).toInt().coerceAtLeast(4)
                    raw[r][c] = classifyRawSquare(bmp, cx, cy, rad)
                }
            }
        }

        // 2) ตรวจอัตโนมัติว่าแถวล่าง (เรา) ใช้ฝาส้มหรือฝาขาว
        var botOrange = 0
        var botWhite = 0
        var topOrange = 0
        var topWhite = 0
        for (r in 0..7) {
            for (c in 0..7) {
                when (raw[r][c]) {
                    2 -> if (r >= 5) botOrange++ else if (r <= 2) topOrange++
                    1 -> if (r >= 5) botWhite++ else if (r <= 2) topWhite++
                }
            }
        }
        val orangeScore = (botOrange - topOrange)
        val whiteScore = (botWhite - topWhite)
        val playerIsOrange = orangeScore >= whiteScore

        val board = Array(8) { IntArray(8) }
        var pCount = 0
        var oCount = 0
        for (r in 0..7) {
            for (c in 0..7) {
                when (raw[r][c]) {
                    2 -> {
                        if (playerIsOrange) {
                            board[r][c] = MakhosEngine.P_MAN
                            pCount++
                        } else {
                            board[r][c] = MakhosEngine.O_MAN
                            oCount++
                        }
                    }
                    1 -> {
                        if (!playerIsOrange) {
                            board[r][c] = MakhosEngine.P_MAN
                            pCount++
                        } else {
                            board[r][c] = MakhosEngine.O_MAN
                            oCount++
                        }
                    }
                    else -> board[r][c] = MakhosEngine.EMPTY
                }
            }
        }

        if (pCount == 0 || oCount == 0) {
            finishScan("ไม่พบหมากครบ (เรา:$pCount คู่แข่ง:$oCount)")
            return
        }

        // 3) คำนวณตาเดินที่ดีที่สุด
        val bestMove = MakhosEngine.findBestMove(board, isPlayerTurn = true)
        if (bestMove == null) {
            finishScan("ไม่มีตาเดินที่ถูกกติกา")
            return
        }

        val fromX = boardLeft + (bestMove.fromCol + 0.5f) * cell
        val fromY = boardTop + (bestMove.fromRow + 0.5f) * cell
        val toX = boardLeft + (bestMove.toCol + 0.5f) * cell
        val toY = boardTop + (bestMove.toRow + 0.5f) * cell
        val radius = cell * 0.43f

        val fromSq = toGameIndySquare(bestMove.fromRow, bestMove.fromCol)
        val toSq = toGameIndySquare(bestMove.toRow, bestMove.toCol)
        val sideLabel = if (playerIsOrange) "ส้ม" else "ขาว"
        val text = "เรา:$sideLabel | $fromSq -> $toSq (แต้ม ${bestMove.score})"

        mainHandler.post {
            hintBadgeView?.text = text
            arrowOverlayView?.setMove(fromX, fromY, toX, toY, radius)
            isScanning = false
        }
    }

    /** แปลง (r, c) ให้ตรงกับตัวเลขที่พิมพ์บนกระดาน GameIndy (1 บนซ้าย -> 32 ล่างขวา) */
    private fun toGameIndySquare(row: Int, col: Int): Int {
        return row * 4 + (col / 2) + 1
    }

    /** แยกช่องว่าง / ฝาขาว / ฝาส้ม จากค่าสีเฉลี่ยและส่วนเบี่ยงเบนสีแดง */
    private fun classifyRawSquare(bmp: Bitmap, cx: Int, cy: Int, rad: Int): Int {
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumR2 = 0.0
        var count = 0

        val x0 = (cx - rad).coerceAtLeast(0)
        val x1 = (cx + rad).coerceAtMost(bmp.width - 1)
        val y0 = (cy - rad).coerceAtLeast(0)
        val y1 = (cy + rad).coerceAtMost(bmp.height - 1)

        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p).toDouble()
                val g = Color.green(p).toDouble()
                val b = Color.blue(p).toDouble()
                sumR += r
                sumG += g
                sumB += b
                sumR2 += r * r
                count++
                x += 2
            }
            y += 2
        }
        if (count == 0) return 0

        val meanR = sumR / count
        val meanG = sumG / count
        val meanB = sumB / count
        val varR = (sumR2 / count) - (meanR * meanR)
        val stdR = sqrt(varR.coerceAtLeast(0.0))

        // ฝาส้ม GameIndy: ลวดลายโลโก้ทำให้ค่า stdR สูงมาก (> 42)
        if (stdR > 42.0) return 2
        // ฝาขาว: สี R กับ G ใกล้กันมาก และสีฟ้า (B) สว่าง (> 105)
        if (abs(meanR - meanG) < 25.0 && meanB > 105.0) return 1
        // ช่องน้ำตาลว่าง
        return 0
    }

    private fun finishScan(message: String) {
        mainHandler.post {
            hintBadgeView?.text = message
            arrowOverlayView?.clear()
            isScanning = false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
        arrowOverlayView?.let { windowManager.removeView(it) }
        hintBadgeView?.let { windowManager.removeView(it) }
        scanButtonView?.let { windowManager.removeView(it) }
    }

    private class MoveArrowView(service: AccessibilityService) : View(service) {
        private var hasMove = false
        private var fx = 0f
        private var fy = 0f
        private var tx = 0f
        private var ty = 0f
        private var radius = 40f
        private val screenLoc = IntArray(2)

        private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FF66")
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 0, 255, 102)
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
            // ชดเชยตำแหน่ง View บนจอจริง กันวงกลมเลื่อนตามแถบสถานะ/รอยบาก
            getLocationOnScreen(screenLoc)
            val ox = -screenLoc[0].toFloat()
            val oy = -screenLoc[1].toFloat()
            canvas.save()
            canvas.translate(ox, oy)
            canvas.drawCircle(fx, fy, radius, srcPaint)
            canvas.drawCircle(tx, ty, radius, dstPaint)
            canvas.drawCircle(tx, ty, radius, srcPaint)
            canvas.drawLine(fx, fy, tx, ty, linePaint)
            canvas.restore()
        }
    }
}
