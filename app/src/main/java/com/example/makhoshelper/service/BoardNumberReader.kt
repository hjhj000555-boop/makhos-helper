package com.example.makhoshelper.service

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max

/**
 * Reusable ARGB IntArray snapshot of a Bitmap so vision scans read plain array elements in Kotlin
 * with a single JNI copy (Bitmap.getPixels) instead of tens of thousands of Bitmap.getPixel calls.
 */
class PixelFrame(
    var pixels: IntArray = IntArray(0),
    var width: Int = 0,
    var height: Int = 0
) {
    fun loadFrom(bmp: Bitmap): PixelFrame {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) {
            width = 0
            height = 0
            return this
        }
        val need = w * h
        if (pixels.size < need) {
            pixels = IntArray(need)
        }
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        width = w
        height = h
        return this
    }

    fun clear() {
        pixels = IntArray(0)
        width = 0
        height = 0
    }

    fun getPixel(x: Int, y: Int): Int {
        if (width <= 0 || height <= 0) return 0
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return pixels[cy * width + cx]
    }
}

/**
 * บอกทิศเลขช่องจากเลขที่พิมพ์บนกระดาน โดยดูแค่ว่าเป็นเลข 1 หรือ 2 หลัก
 * ไม่ขึ้นกับสกินหมากเลย
 * คืน true = เลขแบบ orange (1..32 บนลงล่าง), false = แบบ white (32..1), null = ไม่ชัด
 */
object BoardNumberReader {
    private const val TWO_DIGIT_WIDTH = 0.23f

    fun detectOrange(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        isEmpty: (Int, Int) -> Boolean
    ): Boolean? {
        var orangeHits = 0
        var whiteHits = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1 || !isEmpty(r, c)) continue
                val idx = r * 4 + c / 2 + 1
                val orangeTwo = idx >= 10
                val whiteTwo = 33 - idx >= 10
                if (orangeTwo == whiteTwo) continue
                val width = labelWidth(bmp, boardLeft + c * cellW, boardTop + r * cellH, cellW, cellH)
                    ?: continue
                if ((width >= TWO_DIGIT_WIDTH) == orangeTwo) orangeHits++ else whiteHits++
            }
        }
        val total = orangeHits + whiteHits
        if (total < 2) return null
        return when {
            orangeHits >= total * 0.8f -> true
            whiteHits >= total * 0.8f -> false
            else -> null
        }
    }

    /** ความกว้างตัวเลขมุมขวาบน เป็นสัดส่วนของช่อง (รองรับทุกสกินพื้นกระดานทั้งมืด สว่าง และนีออน) */
    private fun labelWidth(bmp: PixelFrame, cellX: Float, cellY: Float, cellW: Float, cellH: Float): Float? {
        fun samplePx(u: Float, v: Float): Int {
            val x = (cellX + cellW * u).toInt().coerceIn(0, bmp.width - 1)
            val y = (cellY + cellH * v).toInt().coerceIn(0, bmp.height - 1)
            return bmp.getPixel(x, y)
        }
        // พื้นอ้างอิงจากมุมซ้ายบนของช่องเดียวกัน (ใช้ทั้งค่าความสว่างและ RGB เพื่อรองรับทุกสกินสนาม)
        var bgR = 0f
        var bgG = 0f
        var bgB = 0f
        for (i in 0 until 8) {
            val u = 0.08f + 0.035f * i
            for (j in 0 until 8) {
                val p = samplePx(u, 0.07f + 0.033f * j)
                bgR += Color.red(p)
                bgG += Color.green(p)
                bgB += Color.blue(p)
            }
        }
        bgR /= 64f
        bgG /= 64f
        bgB /= 64f
        val bgLum = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB

        var first = -1
        var last = -1
        val cols = 44
        for (i in 0 until cols) {
            val u = 0.50f + 0.50f * (i + 0.5f) / cols
            var bright = 0
            for (j in 0 until 24) {
                val p = samplePx(u, 0.05f + 0.28f * (j + 0.5f) / 24)
                val r = Color.red(p).toFloat()
                val g = Color.green(p).toFloat()
                val b = Color.blue(p).toFloat()
                val lumDiff = kotlin.math.abs(0.299f * r + 0.587f * g + 0.114f * b - bgLum)
                val rgbDiff = (kotlin.math.abs(r - bgR) + kotlin.math.abs(g - bgG) + kotlin.math.abs(b - bgB)) / 3f
                if (max(lumDiff, rgbDiff) > 35f) bright++
            }
            // คอลัมน์ที่สว่างเกือบทั้งแถบคือขอบช่องข้างๆ ไม่ใช่ตัวเลข
            if (bright in 2..21) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return null
        val width = max(1, last - first + 1) * 0.50f / cols
        return if (width < 0.06f) null else width
    }
}