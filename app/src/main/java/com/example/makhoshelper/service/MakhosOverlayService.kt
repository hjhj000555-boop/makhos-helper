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
import com.example.makhoshelper.engine.FreedUciEngine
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
        FreedUciEngine.init(this)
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

        val move = FreedUciEngine.findBestMove(board, isPlayerTurn = true, moveTimeMs = 4500L)
            ?: MakhosEngine.findBestMove(board, isPlayerTurn = true)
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

    // 8x8 RGB templates (0xRRGGBB) built from real GameIndy bottle-cap screenshots
    private val T_OM = intArrayOf(
        0x9C5D3D, 0x9E6040, 0xA4643F, 0xAD673A, 0xAF683A, 0xA86F44, 0xA16F48, 0xA2724C,
        0xA66544, 0xB16E47, 0xBE7948, 0xCA8E5D, 0xCA905E, 0xBD804D, 0xAE7548, 0xA97951,
        0xA86643, 0xB4784C, 0xA29C83, 0xA0AC9A, 0x95A899, 0x909A86, 0xAD7F56, 0xB2774B,
        0xA96840, 0xBC8656, 0x86A59D, 0x78A7AA, 0x6AA2A6, 0x72A5A4, 0xB3926C, 0xBF7844,
        0xA86A40, 0xCE874B, 0xB49872, 0xAA9777, 0xA29779, 0xA89879, 0xC98E5B, 0xBF7842,
        0x935E3C, 0xC57638, 0xD69357, 0xD59E68, 0xD29C69, 0xD59762, 0xCE7C3F, 0xA86A3C,
        0x8B5638, 0x96582D, 0xC57A3E, 0xDA985D, 0xDA995F, 0xD08549, 0xAC6431, 0x925A39,
        0x965A3B, 0x804C2F, 0x844E27, 0xA26535, 0xA66838, 0x94582E, 0x885231, 0x925A3C
    )

    private val T_OK = intArrayOf(
        0x926541, 0xA16A3E, 0xB57141, 0xB77242, 0xAA6439, 0xA16542, 0x946742, 0x967449,
        0x9B6F42, 0xA0835E, 0xBF8A5E, 0xBE7C4B, 0xB27D51, 0xBC7849, 0xA3683A, 0x936E44,
        0xB57746, 0xA28B70, 0xC48755, 0xAD8F6E, 0x8F9C8E, 0xB39D80, 0xC4895D, 0xAB6639,
        0xC37A43, 0xA97B54, 0xCB834A, 0xAF8F6D, 0x759A9A, 0x779B9C, 0x9A9989, 0xAD6C46,
        0xB36D39, 0xAB6737, 0xCF854B, 0xC28B5F, 0x9A8871, 0x69878A, 0x648B93, 0x947361,
        0x8B5630, 0x925429, 0xC98048, 0xD09866, 0xBE845A, 0x9F7E64, 0x7E7A73, 0xA4694F,
        0x7C4E33, 0x6A4026, 0xA65E2F, 0xCC8756, 0xC9885A, 0xBD6E45, 0xAD6241, 0xA25231,
        0x8A5737, 0x75472E, 0x784324, 0x9B552E, 0xAF5F38, 0xAB522D, 0x984C29, 0x88492C
    )

    private val T_WM = intArrayOf(
        0xA95A47, 0x9D5F4D, 0x926557, 0x7B6457, 0x6D6051, 0x735D4C, 0x805D45, 0x967150,
        0x945A46, 0x876B5C, 0x888175, 0x858175, 0x787567, 0x6F6B5E, 0x675948, 0x87664A,
        0x715442, 0x827F74, 0x8A8A7E, 0x838274, 0x7D7A6C, 0x736F61, 0x6D695C, 0x725944,
        0x695748, 0x95958B, 0x898A7D, 0x8D8E81, 0x8A8A7C, 0x7B7769, 0x7C7A6E, 0x6C5746,
        0x6C5544, 0xA09E94, 0x9C9C8E, 0x9B9C8D, 0x969686, 0x8D8A7C, 0x8E897C, 0x725844,
        0x764E37, 0x8E8274, 0xA9A79A, 0xA7A899, 0xA1A192, 0x999588, 0x897C6D, 0x7C543D,
        0x8D5437, 0x73513D, 0x87786B, 0x90887B, 0x8F8679, 0x877769, 0x785744, 0x8D563B,
        0x945738, 0x804C31, 0x67442F, 0x6C5140, 0x6E5241, 0x6A4732, 0x7C4C32, 0x93583A
    )

    private val T_WK = intArrayOf(
        0x956042, 0x705A48, 0x5B584C, 0x494A3C, 0x423F35, 0x605645, 0x8A694E, 0xA37C54,
        0x6F5746, 0x646257, 0x4E4E43, 0x57564C, 0x64645A, 0x75756C, 0x7E786D, 0x837058,
        0x6A665A, 0x4F4F46, 0x605F56, 0x71716A, 0x82827A, 0x8C8C83, 0x9A9A92, 0x97968C,
        0x6F6E64, 0x4C4C44, 0x727269, 0x888880, 0xA2A29A, 0xA4A49C, 0x9E9F97, 0xBABAB4,
        0x645D52, 0x52534A, 0x77786F, 0x95958C, 0xADADA4, 0xAEAEA6, 0xA6A79E, 0xB9B9B3,
        0x5E4433, 0x464236, 0x6B6C63, 0x94968E, 0xACACA5, 0xAFAFA8, 0xACADA4, 0x9F9B90,
        0x814D33, 0x503424, 0x443A30, 0x76746C, 0x999790, 0xA29E98, 0x90867C, 0x725745,
        0x985A3B, 0x844F34, 0x5F3B27, 0x533A2A, 0x624C3D, 0x684E3E, 0x6E4A34, 0x885237
    )

    private fun samplePatch8x8(
        bmp: Bitmap,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float
    ): FloatArray {
        val margin = 0.08f
        val x0 = cellX + cellW * margin
        val y0 = cellY + cellH * margin
        val spanW = cellW * (1f - 2f * margin)
        val spanH = cellH * (1f - 2f * margin)
        val out = FloatArray(64 * 3)
        for (gy in 0 until 8) {
            val py0 = (y0 + spanH * gy / 8f).toInt().coerceIn(0, bmp.height - 1)
            val py1 = (y0 + spanH * (gy + 1) / 8f).toInt().coerceIn(py0 + 1, bmp.height)
            for (gx in 0 until 8) {
                val px0 = (x0 + spanW * gx / 8f).toInt().coerceIn(0, bmp.width - 1)
                val px1 = (x0 + spanW * (gx + 1) / 8f).toInt().coerceIn(px0 + 1, bmp.width)
                var sr = 0f
                var sg = 0f
                var sb = 0f
                var cnt = 0
                val sy = max(1, (py1 - py0) / 3)
                val sx = max(1, (px1 - px0) / 3)
                var yy = py0
                while (yy < py1) {
                    var xx = px0
                    while (xx < px1) {
                        val p = bmp.getPixel(xx, yy)
                        sr += Color.red(p)
                        sg += Color.green(p)
                        sb += Color.blue(p)
                        cnt++
                        xx += sx
                    }
                    yy += sy
                }
                val idx = (gy * 8 + gx) * 3
                val inv = if (cnt > 0) 1f / cnt else 0f
                out[idx] = sr * inv
                out[idx + 1] = sg * inv
                out[idx + 2] = sb * inv
            }
        }
        return out
    }
        private fun nccRgb(patch: FloatArray, tpl: IntArray): Float {
        var meanP = 0f
        var meanT = 0f
        for (i in 0 until 64) {
            val pIdx = i * 3
            val c = tpl[i]
            meanP += patch[pIdx] + patch[pIdx + 1] + patch[pIdx + 2]
            meanT += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
        }
        meanP /= 192f
        meanT /= 192f
        var num = 0f
        var denP = 0f
        var denT = 0f
        for (i in 0 until 64) {
            val pIdx = i * 3
            val c = tpl[i]
            val pr = patch[pIdx] - meanP
            val pg = patch[pIdx + 1] - meanP
            val pb = patch[pIdx + 2] - meanP
            val tr = ((c shr 16) and 0xFF) - meanT
            val tg = ((c shr 8) and 0xFF) - meanT
            val tb = (c and 0xFF) - meanT
            num += pr * tr + pg * tg + pb * tb
            denP += pr * pr + pg * pg + pb * pb
            denT += tr * tr + tg * tg + tb * tb
        }
        val den = sqrt(denP * denT)
        return if (den > 1e-4f) num / den else 0f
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
        // 1) Occupancy gate (inner 72% box ignores green selection brackets [ ])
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

                if (abs(r - bg[0]) + abs(g - bg[1]) + abs(bl - bg[2]) > 55f) bgDiff++
                if (r > 190 && g > 190 && bl > 190 && (mx - mn) < 30) whiteCnt++
                if (bl > 110 && g > 105 && (bl - r) > -15 && (g - r) > -10 && (mx - mn) > 25) tealCnt++
                sumR += r
                sumRSq += r.toDouble() * r.toDouble()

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
        // Filters out empty squares, faded ghost caps (~44%), and faint rings (~6%)
        if (bgDiff * 100f / total < 55f) return MakhosEngine.EMPTY

        val whitePct = whiteCnt * 100f / total
        val tealPct = tealCnt * 100f / total
        val meanR = sumR / total
        val stdR = sqrt(max(0.0, sumRSq / total - meanR * meanR))
        val centerSatAvg = if (centerCnt > 0) centerSatSum / centerCnt else 100.0

        // 2) 8x8 RGB Template Matching (immune to green brackets, board themes, and all 20+ skins)
        val patch = samplePatch8x8(bmp, cellX, cellY, cellW, cellH)
        val sOM = nccRgb(patch, T_OM)
        val sOK = nccRgb(patch, T_OK)
        val sWM = nccRgb(patch, T_WM)
        val sWK = nccRgb(patch, T_WK)

        val isDefaultOrange = whitePct < 10f && tealPct >= 3.0f && stdR > 42.0
        val isDefaultWhite = whitePct >= 5.0f && tealPct < 2.0f && centerSatAvg < 28.0 &&
            max(sWM, sWK) >= 0.45f
        val isOppWhiteKing = sWK >= 0.65f && sWK > sWM + 0.12f

        return if (playerOrange) {
            when {
                isDefaultOrange -> if (sOK > sOM) MakhosEngine.P_KING else MakhosEngine.P_MAN
                else -> if (isOppWhiteKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
            }
        } else {
            when {
                isDefaultWhite -> if (sWK > sWM) MakhosEngine.P_KING else MakhosEngine.P_MAN
                isDefaultOrange -> if (sOK > sOM) MakhosEngine.O_KING else MakhosEngine.O_MAN
                else -> if (isOppWhiteKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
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
        FreedUciEngine.shutdown()
        worker.shutdownNow()
    }
}
