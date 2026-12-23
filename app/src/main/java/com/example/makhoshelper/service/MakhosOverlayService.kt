package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import com.example.makhoshelper.engine.MakhosEngine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class MakhosOverlayService : AccessibilityService() {
    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }
    private val worker = Executors.newSingleThreadExecutor()
    private var arrowView: MoveArrowView? = null
    private var badge: TextView? = null
    private var scanButton: TextView? = null
    private var colorButton: TextView? = null
    private var scanParams: WindowManager.LayoutParams? = null
    private var colorParams: WindowManager.LayoutParams? = null

    private var playerOrange: Boolean? = null
    private var scanning = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createOverlays()
        refreshBadge("พร้อมทำงาน · เลือกสีก่อนสแกน")
    }

    private fun createOverlays() {
        val boardParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        arrowView = MoveArrowView()
        wm.addView(arrowView, boardParams)

        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(42)
        }
        badge = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(220, 20, 20, 20))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            maxWidth = dp(300)
        }
        wm.addView(badge, badgeParams)

        val sp = floatingParams(dp(18), dp(112))
        scanParams = sp
        scanButton = makeFloatingButton("สแกน", sp) {
            if (playerOrange == null) refreshBadge("เลือกสีก่อน! · แตะปุ่มสี")
            else scanBoard()
        }
        wm.addView(scanButton, sp)

        val cp = floatingParams(dp(18), dp(166))
        colorParams = cp
        colorButton = makeFloatingButton("เลือกสีก่อน!", cp) {
            playerOrange = when (playerOrange) {
                null -> true
                true -> false
                false -> true
            }
            updateColorButton()
            refreshBadge("เลือก ${lockedLabel()} แล้ว · กดสแกน")
        }
        wm.addView(colorButton, cp)
        updateColorButton()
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
        private fun scanBoard() {
        if (playerOrange == null) {
            refreshBadge("เลือกสีก่อน! · ยังไม่สแกน")
            return
        }
        if (scanning) return
        if (Build.VERSION.SDK_INT < 30) {
            refreshBadge("ต้องใช้ Android 11+ สำหรับ takeScreenshot()")
            return
        }
        if ((serviceInfo.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) == 0) {
            refreshBadge("เปิด canTakeScreenshot ใน accessibility_service_config.xml ก่อน")
            return
        }
        scanning = true
        arrowView?.clear()
        setOverlayVisible(false)
        mainHandler.postDelayed({
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            setOverlayVisible(true)
                            try {
                                val hardware = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                                if (bitmap == null) {
                                    refreshBadge("อ่านภาพหน้าจอไม่สำเร็จ")
                                    scanning = false
                                    return
                                }
                                worker.execute {
                                    try {
                                        analyzeScreenshot(bitmap)
                                    } catch (e: Exception) {
                                        refreshBadge("ประมวลผลภาพไม่ได้: ${e.javaClass.simpleName}")
                                    } finally {
                                        bitmap.recycle()
                                        mainHandler.post { scanning = false }
                                    }
                                }
                            } catch (e: Exception) {
                                try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                                scanning = false
                                refreshBadge("ประมวลผลภาพไม่ได้: ${e.javaClass.simpleName}")
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            setOverlayVisible(true)
                            scanning = false
                            refreshBadge("จับภาพไม่สำเร็จ · error $errorCode")
                        }
                    }
                )
            } catch (e: Exception) {
                setOverlayVisible(true)
                scanning = false
                refreshBadge("จับภาพไม่สำเร็จ: ${e.javaClass.simpleName}")
            }
        }, 200L)
    }

    private fun estimateHalfBg(
        bitmap: Bitmap,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        rows: IntRange
    ): Triple<Int, Int, Int> {
        data class Cand(val v: Double, val r: Int, val g: Int, val b: Int)
        val cands = ArrayList<Cand>(16)
        for (r in rows) for (c in 0..7) {
            if ((r + c) % 2 != 1) continue
            val x0 = (boardLeft + c * cellW).toInt().coerceIn(0, bitmap.width - 1)
            val y0 = (boardTop + r * cellH).toInt().coerceIn(0, bitmap.height - 1)
            val x1 = (boardLeft + (c + 1) * cellW).toInt().coerceIn(x0 + 1, bitmap.width)
            val y1 = (boardTop + (r + 1) * cellH).toInt().coerceIn(y0 + 1, bitmap.height)
            val w = x1 - x0
            val h = y1 - y0
            val sx = maxOf(1, w / 12)
            val sy = maxOf(1, h / 12)
            var n = 0
            var sr = 0.0
            var sg = 0.0
            var sb = 0.0
            var sq = 0.0
            for (y in (y0 + h / 4) until (y1 - h / 4) step sy) {
                for (x in (x0 + w / 4) until (x1 - w / 4) step sx) {
                    val px = bitmap.getPixel(x, y)
                    val rr = Color.red(px)
                    val gg = Color.green(px)
                    val bb = Color.blue(px)
                    sr += rr
                    sg += gg
                    sb += bb
                    sq += rr.toDouble() * rr
                    n++
                }
            }
            if (n > 0) {
                val mr = sr / n
                cands.add(Cand(sq / n - mr * mr, mr.toInt(), (sg / n).toInt(), (sb / n).toInt()))
            }
        }
        val top = cands.sortedBy { it.v }.take(4)
        if (top.isEmpty()) return Triple(172, 108, 72)
        val mid = top.size / 2
        return Triple(
            top.map { it.r }.sorted()[mid],
            top.map { it.g }.sorted()[mid],
            top.map { it.b }.sorted()[mid]
        )
    }

    private fun analyzeScreenshot(bitmap: Bitmap) {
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
        val myOrange = playerOrange == true
        val board = Array(8) { IntArray(8) }
        var seen = 0
        for (r in 0..7) for (c in 0..7) {
            if ((r + c) % 2 != 1) continue
            val (bgR, bgG, bgB) = if (r < 4) topBg else botBg
            val x0 = (boardLeft + c * cellW).toInt().coerceIn(0, bitmap.width - 1)
            val y0 = (boardTop + r * cellH).toInt().coerceIn(0, bitmap.height - 1)
            val x1 = (boardLeft + (c + 1) * cellW).toInt().coerceIn(x0 + 1, bitmap.width)
            val y1 = (boardTop + (r + 1) * cellH).toInt().coerceIn(y0 + 1, bitmap.height)
            val piece = classifyCell(bitmap, x0, y0, x1, y1, bgR, bgG, bgB, myOrange)
            if (piece != 0) {
                board[r][c] = piece
                seen++
            }
        }
        if (seen < 1) {
            mainHandler.post { arrowView?.clear() }
            refreshBadge("${lockedLabel()} · ไม่พบหมาก · ลองจัดกระดานให้เต็มจอ")
            return
        }

        val move = MakhosEngine.findBestMove(board, true)
        if (move == null) {
            mainHandler.post { arrowView?.clear() }
            refreshBadge("${lockedLabel()} · ไม่มีตาเดินที่ถูกกติกา")
            return
        }
        val pKings = board.sumOf { line -> line.count { it == MakhosEngine.P_KING } }
        val oKings = board.sumOf { line -> line.count { it == MakhosEngine.O_KING } }
        val status = when {
            move.score <= -MakhosEngine.MATE -> "แพ้บังคับ"
            move.score >= MakhosEngine.MATE -> "ชนะ 100%!"
            move.score >= 300 -> "ได้เปรียบ"
            move.score <= -300 -> "เสียเปรียบ"
            else -> "สูสี"
        }
        val route = move.path.ifEmpty {
            listOf(move.fromRow to move.fromCol, move.toRow to move.toCol)
        }
        mainHandler.post { arrowView?.setMove(route, boardLeft, boardTop, cellW, cellH) }
        val pathText = route.joinToString(" → ") {
            MakhosEngine.toSquareNum(it.first, it.second).toString()
        }
        refreshBadge(
            "${lockedLabel()} · ฮ:$pKings/$oKings · $status\nคะแนน ${move.score} · $pathText"
        )
    }
        private fun classifyCell(
        b: Bitmap,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        myOrange: Boolean
    ): Int {
        val w = x1 - x0
        val h = y1 - y0
        if (w < 4 || h < 4) return 0
        val ix0 = x0 + (w * 0.14f).toInt()
        val ix1 = x1 - (w * 0.14f).toInt()
        val iy0 = y0 + (h * 0.14f).toInt()
        val iy1 = y1 - (h * 0.14f).toInt()
        val bx0 = x0 + (w * 0.18f).toInt()
        val bx1 = x1 - (w * 0.18f).toInt()
        val by0 = y0 + (h * 0.18f).toInt()
        val by1 = y1 - (h * 0.18f).toInt()
        val cx0 = x0 + (w * 0.28f).toInt()
        val cx1 = x1 - (w * 0.28f).toInt()
        val cy0 = y0 + (h * 0.28f).toInt()
        val cy1 = y1 - (h * 0.28f).toInt()

        var total = 0
        var white = 0
        var teal = 0
        var capCount = 0
        var tlCap = 0
        var trCap = 0
        var blCap = 0
        var brCap = 0
        var bgTot = 0
        var bgDiff = 0
        var innerTotal = 0
        var innerDark = 0
        var innerDarkLeft = 0
        var innerDarkRight = 0
        var centerN = 0
        var centerSum = 0.0
        var centerSq = 0.0
        var centerSatSum = 0.0
        val stepX = maxOf(1, w / 42)
        val stepY = maxOf(1, h / 42)

        for (y in y0 until y1 step stepY) for (x in x0 until x1 step stepX) {
            val color = b.getPixel(x, y)
            val r = Color.red(color)
            val g = Color.green(color)
            val bl = Color.blue(color)
            total++
            if (abs(r - g) < 20 && bl > 120) white++
            val mx = max(r, max(g, bl))
            val mn = min(r, min(g, bl))
            val isTeal = bl > 110 && g > 105 && (bl - r) > -15 && (g - r) > -10 && (mx - mn) > 25
            val isOr = r > 155 && g in 55..155 && bl < 105 && (r - bl) > 70
            val isRing = r > 150 && g > 145 && bl > 130 && abs(r - bl) < 40
            if (isTeal) teal++
            if ((isOr || isRing || isTeal) &&
                abs(r - bgR) + abs(g - bgG) + abs(bl - bgB) > 55 &&
                x in (x0 + 3) until (x1 - 3) && y in (y0 + 3) until (y1 - 3)
            ) {
                capCount++
                val fx = (x - x0).toFloat() / w
                val fy = (y - y0).toFloat() / h
                if (fx < 0.30f && fy < 0.35f) tlCap++
                if (fx > 0.70f && fy < 0.35f) trCap++
                if (fx < 0.30f && fy > 0.65f) blCap++
                if (fx > 0.70f && fy > 0.65f) brCap++
            }
            if (x in bx0 until bx1 && y in by0 until by1) {
                bgTot++
                if (abs(r - bgR) + abs(g - bgG) + abs(bl - bgB) > 65) bgDiff++
            }
            if (x in ix0 until ix1 && y in iy0 until iy1) {
                innerTotal++
                if (r < 75 && g < 75 && bl < 75) {
                    innerDark++
                    if (x < x0 + w / 2) innerDarkLeft++ else innerDarkRight++
                }
            }
            if (x in cx0..cx1 && y in cy0..cy1) {
                centerN++
                centerSum += r
                centerSq += r.toDouble() * r
                centerSatSum += (mx - mn)
            }
        }
        if (total < 2 || bgTot < 2 || innerTotal < 2 || centerN == 0) return 0
        val bgDiffPct = bgDiff * 100f / bgTot
        if (bgDiffPct < 55f) return 0

        val half = innerTotal / 2f
        val mean = centerSum / centerN
        val stdR = sqrt(maxOf(0.0, centerSq / centerN - mean * mean))
        val centerSatAvg = centerSatSum / centerN
        val whitePct = white * 100f / total
        val tealPct = teal * 100f / total
        val darkPct = innerDark * 100f / innerTotal
        val darkLeftPct = innerDarkLeft * 100f / half
        val darkRightPct = innerDarkRight * 100f / half
        val diagCapPct = if (capCount > 10) ((tlCap - trCap) + (brCap - blCap)) * 100f / capCount else 0f

        val isDefaultOrange = whitePct < 10f && tealPct >= 3.0f && stdR > 42.0
        val isDefaultWhite = whitePct >= 15f && tealPct < 2.0f && centerSatAvg < 28.0
        val orangeKing = diagCapPct >= 5.0f ||
            darkPct > 10.0f || (darkLeftPct - darkRightPct) > 5.0f
        val whiteKing = (darkLeftPct - darkRightPct) > 12.0f || darkPct > 24.0f

        return if (myOrange) {
            if (isDefaultOrange) {
                if (orangeKing) MakhosEngine.P_KING else MakhosEngine.P_MAN
            } else {
                if (whiteKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
            }
        } else {
            if (isDefaultWhite) {
                if (whiteKing) MakhosEngine.P_KING else MakhosEngine.P_MAN
            } else {
                if (orangeKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
            }
        }
    }

    private fun lockedLabel(): String = when (playerOrange) {
        true -> "เรา:ส้ม"
        false -> "เรา:ขาว"
        null -> "เลือกสีก่อน!"
    }

    private fun setOverlayVisible(visible: Boolean) {
        val update = Runnable {
            val state = if (visible) View.VISIBLE else View.INVISIBLE
            arrowView?.visibility = state
            badge?.visibility = state
            scanButton?.visibility = state
            colorButton?.visibility = state
        }
        if (Looper.myLooper() == Looper.getMainLooper()) update.run()
        else mainHandler.post(update)
    }

    private fun updateColorButton() {
        val button = colorButton ?: return
        when (playerOrange) {
            true -> {
                button.text = "เรา:ส้ม"
                button.setBackgroundColor(Color.rgb(230, 81, 0))
                button.setTextColor(Color.WHITE)
            }
            false -> {
                button.text = "เรา:ขาว"
                button.setBackgroundColor(Color.rgb(238, 238, 238))
                button.setTextColor(Color.BLACK)
            }
            null -> {
                button.text = "เลือกสีก่อน!"
                button.setBackgroundColor(Color.rgb(211, 47, 47))
                button.setTextColor(Color.WHITE)
            }
        }
    }

    private fun refreshBadge(message: String) {
        mainHandler.post {
            badge?.text = message
            updateColorButton()
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        listOfNotNull(arrowView, badge, scanButton, colorButton).forEach {
            try { wm.removeView(it) } catch (_: Exception) { }
        }
        arrowView = null
        badge = null
        scanButton = null
        colorButton = null
        worker.shutdownNow()
    }

    private inner class MoveArrowView : View(this@MakhosOverlayService) {
        private var route: List<Pair<Int, Int>> = emptyList()
        private var left = 0f
        private var top = 0f
        private var cellW = 0f
        private var cellH = 0f
        private val location = IntArray(2)

        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = dp(4).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
        }
        private val blue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(25, 110, 255)
            style = Paint.Style.FILL
        }
        private val whiteText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = dp(13).toFloat()
            isFakeBoldText = true
        }

        fun setMove(
            points: List<Pair<Int, Int>>,
            boardLeft: Float,
            boardTop: Float,
            cw: Float,
            ch: Float
        ) {
            route = points.toList()
            left = boardLeft
            top = boardTop
            cellW = cw
            cellH = ch
            invalidate()
        }

        fun clear() {
            route = emptyList()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (route.size < 2) return
            getLocationOnScreen(location)
            canvas.save()
            canvas.translate(-location[0].toFloat(), -location[1].toFloat())

            val path = Path()
            val first = route.first()
            val fx = left + (first.second + 0.5f) * cellW
            val fy = top + (first.first + 0.5f) * cellH
            path.moveTo(fx, fy)
            for (i in 1 until route.size) {
                val p = route[i]
                path.lineTo(left + (p.second + 0.5f) * cellW, top + (p.first + 0.5f) * cellH)
            }
            canvas.drawPath(path, line)
            val last = route.last()
            canvas.drawCircle(fx, fy, minOf(cellW, cellH) * 0.38f, ring)
            val ex = left + (last.second + 0.5f) * cellW
            val ey = top + (last.first + 0.5f) * cellH
            canvas.drawCircle(ex, ey, minOf(cellW, cellH) * 0.38f, ring)

            if (route.size > 2) for (i in 1 until route.size) {
                val p = route[i]
                val x = left + (p.second + 0.5f) * cellW
                val y = top + (p.first + 0.5f) * cellH
                val radius = minOf(cellW, cellH) * 0.16f
                canvas.drawCircle(x, y, radius, blue)
                canvas.drawText(i.toString(), x, y + whiteText.textSize * 0.35f, whiteText)
            }
            canvas.restore()
        }
    }
}
