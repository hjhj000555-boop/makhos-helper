package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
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
    private var sideButtonView: Button? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var isScanning = false
    // null = ยังไม่เลือกสี (จะไม่ยอมสแกนเดามั่ว), true = ส้ม, false = ขาว
    private var playerIsOrange: Boolean? = null

    private companion object {
        const val RAW_EMPTY = 0
        const val RAW_WHITE_MAN = 1
        const val RAW_ORANGE_MAN = 2
        const val RAW_WHITE_KING = 3
        const val RAW_ORANGE_KING = 4
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupOverlayViews()
    }

    private fun setupOverlayViews() {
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
            text = "กดปุ่มสีแดงเพื่อเลือกสี (ส้ม/ขาว) ก่อน"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(230, 180, 30, 30))
            setPadding(24, 12, 24, 12)
        }
        windowManager.addView(hintBadgeView, badgeParams)

        val sideParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 24
            y = 370
        }
        sideButtonView = Button(this).apply {
            text = "เลือกสีก่อน!"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setPadding(28, 12, 28, 12)
            setOnClickListener {
                playerIsOrange = when (playerIsOrange) {
                    null -> true
                    true -> false
                    false -> true
                }
                updateSideButtonUI()
            }
        }
        windowManager.addView(sideButtonView, sideParams)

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

    private fun updateSideButtonUI() {
        sideButtonView?.apply {
            when (playerIsOrange) {
                true -> {
                    text = "เรา:ส้ม"
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#E65100"))
                    hintBadgeView?.setBackgroundColor(Color.argb(225, 18, 18, 18))
                    hintBadgeView?.text = "ล็อกฝั่ง: ส้ม พร้อมสแกน"
                }
                false -> {
                    text = "เรา:ขาว"
                    setTextColor(Color.BLACK)
                    setBackgroundColor(Color.parseColor("#EEEEEE"))
                    hintBadgeView?.setBackgroundColor(Color.argb(225, 18, 18, 18))
                    hintBadgeView?.text = "ล็อกฝั่ง: ขาว พร้อมสแกน"
                }
                null -> {
                    text = "เลือกสีก่อน!"
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#D32F2F"))
                }
            }
        }
    }

    private fun triggerScan() {
        if (isScanning) return
        if (playerIsOrange == null) {
            hintBadgeView?.setBackgroundColor(Color.argb(230, 180, 30, 30))
            hintBadgeView?.text = "กรุณากดปุ่มเลือกสี ส้ม/ขาว ก่อนสแกน!"
            arrowOverlayView?.clear()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            hintBadgeView?.text = "ต้องใช้ Android 11 ขึ้นไป"
            return
        }

        isScanning = true
        hintBadgeView?.setBackgroundColor(Color.argb(225, 18, 18, 18))
        hintBadgeView?.text = "กำลังสแกนและวิเคราะห์..."
        arrowOverlayView?.clear()

        val lockedOrange = playerIsOrange!!
        mainHandler.postDelayed({
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuffer = screenshot.hardwareBuffer
                        val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                        val softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuffer.close()
                        if (softBitmap == null) {
                            finishScan("จับภาพไม่สำเร็จ")
                            return
                        }
                        worker.execute {
                            processBoardBitmap(softBitmap, lockedOrange)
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

    private fun processBoardBitmap(bmp: Bitmap, isOrange: Boolean) {
        val w = bmp.width
        val h = bmp.height
        val boardSize = w.toFloat()
        val boardTop = h * 0.277f
        val cell = boardSize / 8f

        val board = Array(8) { IntArray(8) }
        var pCount = 0
        var oCount = 0
        var pKingCount = 0
        var oKingCount = 0

        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1) {
                    val raw = classifyRawSquare(bmp, (c + 0.5f) * cell, boardTop + (r + 0.5f) * cell, cell)
                    when (raw) {
                        RAW_ORANGE_MAN -> if (isOrange) { board[r][c] = MakhosEngine.P_MAN; pCount++ } else { board[r][c] = MakhosEngine.O_MAN; oCount++ }
                        RAW_ORANGE_KING -> if (isOrange) { board[r][c] = MakhosEngine.P_KING; pCount++; pKingCount++ } else { board[r][c] = MakhosEngine.O_KING; oCount++; oKingCount++ }
                        RAW_WHITE_MAN -> if (!isOrange) { board[r][c] = MakhosEngine.P_MAN; pCount++ } else { board[r][c] = MakhosEngine.O_MAN; oCount++ }
                        RAW_WHITE_KING -> if (!isOrange) { board[r][c] = MakhosEngine.P_KING; pCount++; pKingCount++ } else { board[r][c] = MakhosEngine.O_KING; oCount++; oKingCount++ }
                        else -> board[r][c] = MakhosEngine.EMPTY
                    }
                }
            }
        }

        if (pCount == 0 || oCount == 0) {
            finishScan("ไม่พบหมากครบ (เรา:$pCount เขา:$oCount)")
            return
        }

        val bestMove = MakhosEngine.findBestMove(board, isPlayerTurn = true)
        if (bestMove == null) {
            finishScan("ไม่มีตาเดินที่ถูกกติกา")
            return
        }

        val movePath = if (bestMove.path.size >= 2) bestMove.path
        else listOf(bestMove.fromRow to bestMove.fromCol, bestMove.toRow to bestMove.toCol)

        val points = movePath.map { (r, c) -> Pair((c + 0.5f) * cell, boardTop + (r + 0.5f) * cell) }
        val pathText = movePath.joinToString(" -> ") { (r, c) -> (r * 4 + (c / 2) + 1).toString() }
        val sideLabel = if (isOrange) "ส้ม" else "ขาว"
        val status = when {
            bestMove.score >= 90000 -> "ชนะ 100%!"
            bestMove.score <= -90000 -> "แพ้บังคับ"
            bestMove.score >= 180 -> "ได้เปรียบ"
            bestMove.score <= -180 -> "เสียเปรียบ"
            else -> "สูสี"
        }
        val text = "เรา:$sideLabel ฮ:$pKingCount/$oKingCount ($status ${bestMove.score})\n$pathText"

        mainHandler.post {
            hintBadgeView?.text = text
            arrowOverlayView?.setPath(points, cell * 0.42f)
            isScanning = false
        }
    }

    private fun classifyRawSquare(bmp: Bitmap, cx: Float, cy: Float, cell: Float): Int {
        val cRad = (cell * 0.24f).toInt().coerceAtLeast(4)
        var sumR = 0.0; var sumR2 = 0.0; var cCount = 0
        val cx0 = (cx.toInt() - cRad).coerceAtLeast(0)
        val cx1 = (cx.toInt() + cRad).coerceAtMost(bmp.width - 1)
        val cy0 = (cy.toInt() - cRad).coerceAtLeast(0)
        val cy1 = (cy.toInt() + cRad).coerceAtMost(bmp.height - 1)
        var y = cy0
        while (y <= cy1) {
            var x = cx0
            while (x <= cx1) {
                val r = Color.red(bmp.getPixel(x, y)).toDouble()
                sumR += r; sumR2 += r * r; cCount++
                x += 2
            }
            y += 2
        }
        if (cCount == 0) return RAW_EMPTY
        val meanR = sumR / cCount
        val stdR = sqrt(((sumR2 / cCount) - meanR * meanR).coerceAtLeast(0.0))

        val fx0 = (cx - 0.46f * cell).toInt().coerceAtLeast(0)
        val fx1 = (cx + 0.46f * cell).toInt().coerceAtMost(bmp.width - 1)
        val fy0 = (cy - 0.46f * cell).toInt().coerceAtLeast(0)
        val fy1 = (cy + 0.46f * cell).toInt().coerceAtMost(bmp.height - 1)
        val midX = cx.toInt()
        var whitePx = 0; var darkTotal = 0; var totalPx = 0
        var darkLeft = 0; var leftPx = 0; var darkRight = 0; var rightPx = 0
        y = fy0
        while (y <= fy1) {
            var x = fx0
            while (x <= fx1) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                totalPx++
                if (abs(r - g) < 20 && b > 120) whitePx++
                val isDark = (r < 75 && g < 75 && b < 75)
                if (isDark) darkTotal++
                if (x < midX) { leftPx++; if (isDark) darkLeft++ } else { rightPx++; if (isDark) darkRight++ }
                x += 2
            }
            y += 2
        }
        if (totalPx == 0) return RAW_EMPTY
        val whitePct = (whitePx * 100.0) / totalPx
        val darkPct = (darkTotal * 100.0) / totalPx
        val darkLeftPct = if (leftPx > 0) (darkLeft * 100.0) / leftPx else 0.0
        val darkRightPct = if (rightPx > 0) (darkRight * 100.0) / rightPx else 0.0
        if (whitePct > 15.0) return if (darkLeftPct > 17.5 || darkPct > 15.0) RAW_WHITE_KING else RAW_WHITE_MAN
        if (stdR > 42.0) return if (darkPct > 5.5 || (darkLeftPct - darkRightPct) > 3.0) RAW_ORANGE_KING else RAW_ORANGE_MAN
        return RAW_EMPTY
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
        sideButtonView?.let { windowManager.removeView(it) }
    }

    private class MoveArrowView(service: AccessibilityService) : View(service) {
        private var pathPoints: List<Pair<Float, Float>> = emptyList()
        private var radius = 40f
        private val screenLoc = IntArray(2)
        private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#00FF66"); style = Paint.Style.STROKE; strokeWidth = 9f }
        private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(95, 0, 255, 102); style = Paint.Style.FILL }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFE600"); style = Paint.Style.STROKE; strokeWidth = 10f; strokeCap = Paint.Cap.ROUND }
        private val stepCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 0, 150, 255); style = Paint.Style.FILL }
        private val stepTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }

        fun setPath(points: List<Pair<Float, Float>>, r: Float) { pathPoints = points; radius = r; invalidate() }
        fun clear() { pathPoints = emptyList(); invalidate() }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pathPoints.size < 2) return
            getLocationOnScreen(screenLoc)
            canvas.save()
            canvas.translate(-screenLoc[0].toFloat(), -screenLoc[1].toFloat())
            for (i in 0 until pathPoints.size - 1) {
                canvas.drawLine(pathPoints[i].first, pathPoints[i].second, pathPoints[i + 1].first, pathPoints[i + 1].second, linePaint)
            }
            canvas.drawCircle(pathPoints.first().first, pathPoints.first().second, radius, srcPaint)
            canvas.drawCircle(pathPoints.last().first, pathPoints.last().second, radius, dstPaint)
            canvas.drawCircle(pathPoints.last().first, pathPoints.last().second, radius, srcPaint)
            if (pathPoints.size > 2) {
                val textOffset = (stepTextPaint.descent() + stepTextPaint.ascent()) / 2f
                for (i in 1 until pathPoints.size) {
                    val (px, py) = pathPoints[i]
                    canvas.drawCircle(px, py, if (i == pathPoints.lastIndex) 24f else 22f, stepCirclePaint)
                    canvas.drawText(i.toString(), px, py - textOffset, stepTextPaint)
                }
            }
            canvas.restore()
        }
    }
}
