package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast
import com.example.makhoshelper.engine.MakhosEngine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class MakhosOverlayService : AccessibilityService() {
    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }
    private val worker = Executors.newSingleThreadExecutor()

    private var scanButton: TextView? = null
    private var colorButton: TextView? = null
    private var fromPill: TextView? = null
    private var toPill: TextView? = null

    private var scanParams: WindowManager.LayoutParams? = null
    private var colorParams: WindowManager.LayoutParams? = null
    private var fromParams: WindowManager.LayoutParams? = null
    private var toParams: WindowManager.LayoutParams? = null

    private var playerOrange: Boolean? = null
    private var scanning = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createOverlays()
        showToast("พร้อมทำงาน · เลือกสีก่อนสแกน")
    }

    private fun createOverlays() {
        scanParams = floatingParams(dp(18), dp(112))
        scanButton = makeFloatingButton("สแกน", scanParams!!) {
            if (playerOrange == null) showToast("เลือกสีก่อน!")
            else scanBoard()
        }
        wm.addView(scanButton, scanParams)

        colorParams = floatingParams(dp(18), dp(166))
        colorButton = makeFloatingButton("เลือกสีก่อน!", colorParams!!) {
            playerOrange = when (playerOrange) {
                null -> true
                true -> false
                false -> true
            }
            updateColorButton()
            showToast("ล็อกสี: ${lockedLabel()}")
        }
        wm.addView(colorButton, colorParams)
        updateColorButton()

        // Two separate, independently draggable stealth black numbers (no background, no border, no shadow)
        fromParams = floatingParams(dp(18), dp(224))
        fromPill = makeStealthNumber("--", fromParams!!)
        wm.addView(fromPill, fromParams)

        toParams = floatingParams(dp(72), dp(224))
        toPill = makeStealthNumber("--", toParams!!)
        wm.addView(toPill, toParams)
    }

    private fun floatingParams(x0: Int, y0: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = x0
        y = y0
    }

    private fun makeFloatingButton(
        label: String,
        params: WindowManager.LayoutParams,
        click: () -> Unit
    ): TextView {
        val v = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(13), dp(9), dp(13), dp(9))
            setBackgroundColor(Color.argb(235, 35, 35, 35))
            elevation = dp(8).toFloat()
            setOnClickListener { click() }
        }
        installDrag(v, params)
        return v
    }

    private fun makeStealthNumber(
        initial: String,
        params: WindowManager.LayoutParams
    ): TextView {
        val v = TextView(this).apply {
            text = initial
            textSize = 14f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            elevation = 0f
            stateListAnimator = null
            setOnClickListener { }
        }
        installDrag(v, params)
        return v
    }

    private fun installDrag(view: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    v.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragged && sqrt(dx * dx + dy * dy) >= 12f) dragged = true
                    if (dragged) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        try { wm.updateViewLayout(v, params) } catch (_: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (!dragged) v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    true
                }
                else -> true
            }
        }
    }
        private fun updateColorButton() {
        val b = colorButton ?: return
        when (playerOrange) {
            null -> {
                b.text = "เลือกสีก่อน!"
                b.setBackgroundColor(Color.argb(235, 198, 40, 40))
            }
            true -> {
                b.text = "เรา:ส้ม"
                b.setBackgroundColor(Color.argb(235, 230, 100, 10))
            }
            false -> {
                b.text = "เรา:ขาว"
                b.setBackgroundColor(Color.argb(235, 110, 110, 110))
            }
        }
    }

    private fun lockedLabel(): String = when (playerOrange) {
        true -> "ส้ม"
        false -> "ขาว"
        null -> "ยังไม่เลือกสี"
    }

    private fun setOverlayVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.INVISIBLE
        scanButton?.visibility = vis
        colorButton?.visibility = vis
        fromPill?.visibility = vis
        toPill?.visibility = vis
    }

    private fun updateNumbers(fromText: String, toText: String) {
        mainHandler.post {
            fromPill?.text = fromText
            toPill?.text = toText
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun boardNum(r: Int, c: Int): Int {
        val idx = r * 4 + c / 2 + 1
        return if (playerOrange == false) 33 - idx else idx
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun scanBoard() {
        if (playerOrange == null) {
            showToast("เลือกสีก่อน!")
            return
        }
        if (scanning) return
        if (Build.VERSION.SDK_INT < 30) {
            showToast("ต้องใช้ Android 11+")
            return
        }
        if ((serviceInfo.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) == 0) {
            showToast("เปิด canTakeScreenshot ใน config ก่อน")
            return
        }

        scanning = true
        setOverlayVisible(false)
        mainHandler.postDelayed({
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        setOverlayVisible(true)
                        var hardware: Bitmap? = null
                        try {
                            hardware = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                            if (bitmap == null) {
                                showToast("อ่านภาพหน้าจอไม่สำเร็จ")
                                scanning = false
                                return
                            }
                            worker.execute {
                                try {
                                    analyzeScreenshot(bitmap)
                                } catch (e: Exception) {
                                    showToast("ประมวลผลไม่ได้: ${e.javaClass.simpleName}")
                                    updateNumbers("--", "--")
                                } finally {
                                    bitmap.recycle()
                                    mainHandler.post { scanning = false }
                                }
                            }
                        } catch (e: Exception) {
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                            setOverlayVisible(true)
                            scanning = false
                            showToast("ประมวลผลไม่ได้: ${e.javaClass.simpleName}")
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        setOverlayVisible(true)
                        scanning = false
                        showToast("จับภาพไม่สำเร็จ: $errorCode")
                    }
                }
            )
        }, 200L)
    }

    private fun analyzeScreenshot(bitmap: Bitmap) {
        val orange = playerOrange ?: return
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val landscape = w > h

        val boardLeft = if (landscape) w * 0.561f else 0f
        val boardTop = if (landscape) 0f else h * 0.277f
        val boardW = if (landscape) w * 0.429f else w
        val boardH = if (landscape) h else w
        val cellW = boardW / 8f
        val cellH = boardH / 8f

        val topBg = estimateHalfBg(bitmap, boardLeft, boardTop, cellW, cellH, 0..3)
        val botBg = estimateHalfBg(bitmap, boardLeft, boardTop, cellW, cellH, 4..7)

        val board = Array(8) { IntArray(8) { MakhosEngine.EMPTY } }
        for (r in 0..7) {
            val bg = if (r <= 3) topBg else botBg
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val cellX = boardLeft + c * cellW
                val cellY = boardTop + r * cellH
                board[r][c] = classifyCell(bitmap, cellX, cellY, cellW, cellH, bg, orange)
            }
        }

        val move = MakhosEngine.findBestMove(board, isPlayerTurn = true)
        if (move == null) {
            updateNumbers("--", "--")
            showToast("ไม่มีตาเดินที่ถูกกติกา")
            return
        }

        val fromNum = boardNum(move.fromRow, move.fromCol).toString()
        val destNums = if (move.path.size > 2) {
            move.path.drop(1).joinToString(",") { boardNum(it.first, it.second).toString() }
        } else {
            boardNum(move.toRow, move.toCol).toString()
        }
        updateNumbers(fromNum, destNums)
    }
        private fun estimateHalfBg(
        bmp: Bitmap,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        rows: IntRange
    ): FloatArray {
        data class PatchStat(val std: Float, val r: Float, val g: Float, val b: Float)
        val stats = ArrayList<PatchStat>()
        for (r in rows) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val x0 = (boardLeft + c * cellW + cellW * 0.25f).toInt().coerceIn(0, bmp.width - 1)
                val x1 = (boardLeft + c * cellW + cellW * 0.75f).toInt().coerceIn(x0 + 1, bmp.width)
                val y0 = (boardTop + r * cellH + cellH * 0.25f).toInt().coerceIn(0, bmp.height - 1)
                val y1 = (boardTop + r * cellH + cellH * 0.75f).toInt().coerceIn(y0 + 1, bmp.height)

                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                var sumSq = 0.0
                var n = 0
                val step = max(1, (x1 - x0) / 8)
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val p = bmp.getPixel(x, y)
                        val pr = Color.red(p).toDouble()
                        val pg = Color.green(p).toDouble()
                        val pb = Color.blue(p).toDouble()
                        sumR += pr
                        sumG += pg
                        sumB += pb
                        val lum = 0.299 * pr + 0.587 * pg + 0.114 * pb
                        sumSq += lum * lum
                        n++
                        x += step
                    }
                    y += step
                }
                if (n == 0) continue
                val mr = (sumR / n).toFloat()
                val mg = (sumG / n).toFloat()
                val mb = (sumB / n).toFloat()
                val mLum = 0.299 * mr + 0.587 * mg + 0.114 * mb
                val variance = max(0.0, sumSq / n - mLum * mLum)
                stats.add(PatchStat(sqrt(variance).toFloat(), mr, mg, mb))
            }
        }
        if (stats.isEmpty()) return floatArrayOf(120f, 80f, 50f)
        val pick = stats.sortedBy { it.std }.take(4)
        val rs = pick.map { it.r }.sorted()
        val gs = pick.map { it.g }.sorted()
        val bs = pick.map { it.b }.sorted()
        val mid = pick.size / 2
        return floatArrayOf(rs[mid], gs[mid], bs[mid])
    }

    private fun classifyCell(
        bmp: Bitmap,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        bg: FloatArray,
        playerOrange: Boolean
    ): Int {
        // Inner 72% box (14% margin from all 4 edges) ignores green selection brackets [ ]
        val x0 = (cellX + cellW * 0.14f).toInt().coerceIn(0, bmp.width - 1)
        val x1 = (cellX + cellW * 0.86f).toInt().coerceIn(x0 + 1, bmp.width)
        val y0 = (cellY + cellH * 0.14f).toInt().coerceIn(0, bmp.height - 1)
        val y1 = (cellY + cellH * 0.86f).toInt().coerceIn(y0 + 1, bmp.height)

        val midX = (x0 + x1) / 2
        val midY = (y0 + y1) / 2
        val step = max(1, (x1 - x0) / 18)

        var total = 0
        var bgDiff = 0
        var whiteCnt = 0
        var tealCnt = 0
        var sumR = 0.0
        var sumRSq = 0.0
        var centerCnt = 0
        var centerSatSum = 0.0
        var darkCnt = 0
        var darkLeft = 0
        var darkRight = 0
        var leftTotal = 0
        var rightTotal = 0
        var capCount = 0
        var tlCap = 0
        var trCap = 0
        var blCap = 0
        var brCap = 0

        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val bl = Color.blue(p)
                val mx = max(r, max(g, bl))
                val mn = min(r, min(g, bl))
                val sat = if (mx == 0) 0f else (mx - mn) * 100f / mx

                val dr = abs(r - bg[0])
                val dg = abs(g - bg[1])
                val db = abs(bl - bg[2])
                if (dr + dg + db > 55f) bgDiff++

                if (r > 190 && g > 190 && bl > 190 && (mx - mn) < 30) whiteCnt++
                if (bl > 110 && g > 105 && (bl - r) > -15 && (g - r) > -10 && (mx - mn) > 25) tealCnt++

                sumR += r
                sumRSq += r.toDouble() * r.toDouble()

                val isDark = r < 70 && g < 70 && bl < 70
                if (isDark) darkCnt++
                if (x < midX) {
                    leftTotal++
                    if (isDark) darkLeft++
                } else {
                    rightTotal++
                    if (isDark) darkRight++
                }

                // Orange cap pixels for row-independent diagonal stacked-cap King detection
                if (r > 150 && (r - bl) > 50 && g in 50..185) {
                    capCount++
                    if (x < midX && y < midY) tlCap++
                    else if (x >= midX && y < midY) trCap++
                    else if (x < midX && y >= midY) blCap++
                    else brCap++
                }

                val dx = abs(x - midX) / (max(1, x1 - x0).toFloat() * 0.5f)
                val dy = abs(y - midY) / (max(1, y1 - y0).toFloat() * 0.5f)
                if (dx < 0.45f && dy < 0.45f) {
                    centerCnt++
                    centerSatSum += sat
                }

                total++
                x += step
            }
            y += step
        }

        if (total == 0) return MakhosEngine.EMPTY
        val bgDiffPct = bgDiff * 100f / total
        // Filters out faded ghost caps (~44%) and faint brown rings (~6%)
        if (bgDiffPct < 55f) return MakhosEngine.EMPTY

        val whitePct = whiteCnt * 100f / total
        val tealPct = tealCnt * 100f / total
        val meanR = sumR / total
        val stdR = sqrt(max(0.0, sumRSq / total - meanR * meanR))
        val centerSatAvg = if (centerCnt > 0) centerSatSum / centerCnt else 100.0
        val darkPct = darkCnt * 100f / total
        val darkLeftPct = if (leftTotal > 0) darkLeft * 100f / leftTotal else 0f
        val darkRightPct = if (rightTotal > 0) darkRight * 100f / rightTotal else 0f
        val diagCapPct = if (capCount > 0) ((trCap + blCap) - (tlCap + brCap)) * 100f / capCount else 0f

        val isDefaultOrange = whitePct < 10f && tealPct >= 3.0f && stdR > 42.0
        val isDefaultWhite = whitePct >= 5.0f && tealPct < 2.0f && centerSatAvg < 28.0

        // Full-width middle band (x: 0%..100%, y: 28%..72%), ignoring green selection brackets [ ]
        // Detects stacked 2-cap Kings whose lower cap juts out past the left edge of the square
        val my0 = (cellY + cellH * 0.28f).toInt().coerceIn(0, bmp.height - 1)
        val my1 = (cellY + cellH * 0.72f).toInt().coerceIn(my0 + 1, bmp.height)
        val mx0 = cellX.toInt().coerceIn(0, bmp.width - 1)
        val mx1 = (cellX + cellW).toInt().coerceIn(mx0 + 1, bmp.width)
        val mw = mx1 - mx0
        val leftCut = mx0 + max(1, (mw * 0.18f).toInt())
        var midTotal = 0
        var midDiffAll = 0
        var midLeftTotal = 0
        var midLeftDiff = 0
        var occupiedCols = 0
        val mStep = max(1, mw / 28)
        val yStep = max(1, (my1 - my0) / 14)
        var colX = mx0
        while (colX < mx1) {
            var colTot = 0
            var colHit = 0
            var yy = my0
            while (yy < my1) {
                val p = bmp.getPixel(colX, yy)
                val r = Color.red(p)
                val g = Color.green(p)
                val bl = Color.blue(p)
                val isBracket = (g - r) > 25 && (g - bl) > 25
                val isDiff = !isBracket && (abs(r - bg[0]) + abs(g - bg[1]) + abs(bl - bg[2]) > 55f)
                colTot++
                midTotal++
                if (isDiff) {
                    colHit++
                    midDiffAll++
                }
                if (colX < leftCut) {
                    midLeftTotal++
                    if (isDiff) midLeftDiff++
                }
                yy += yStep
            }
            if (colTot > 0 && colHit * 100f / colTot >= 25f) occupiedCols++
            colX += mStep
        }
        val totalCols = max(1, (mx1 - mx0 + mStep - 1) / mStep)
        val widthPct = occupiedCols * 100f / totalCols
        val midTotalDiff = if (midTotal > 0) midDiffAll * 100f / midTotal else 0f
        val midL = if (midLeftTotal > 0) midLeftDiff * 100f / midLeftTotal else 0f

        val isOrangeKing = (widthPct >= 95f && midL >= 50f) || diagCapPct >= 2.0f
        val isWhiteKing = (widthPct >= 95f && midTotalDiff >= 88f) ||
            (darkLeftPct - darkRightPct) > 12.0f || darkPct > 24.0f

        return if (playerOrange) {
            when {
                isDefaultOrange -> if (isOrangeKing) MakhosEngine.P_KING else MakhosEngine.P_MAN
                else -> if (isWhiteKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
            }
        } else {
            when {
                isDefaultWhite -> if (isWhiteKing) MakhosEngine.P_KING else MakhosEngine.P_MAN
                isDefaultOrange -> if (isOrangeKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
                else -> if (isWhiteKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { }

    override fun onInterrupt() { }

    override fun onDestroy() {
        super.onDestroy()
        try { scanButton?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { colorButton?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { fromPill?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { toPill?.let { wm.removeView(it) } } catch (_: Exception) { }
        scanButton = null
        colorButton = null
        fromPill = null
        toPill = null
        worker.shutdownNow()
    }
}
