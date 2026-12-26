package com.example.makhoshelper.service

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * แยกฝั่งหมากแบบไม่ผูกกับสีสกิน
 *
 * ลำดับความน่าเชื่อถือ:
 *  1) หมากยังอยู่บ้าน >= 6 ตัวทั้งสองฝั่ง -> แถวล่าง = เรา (confirmed)
 *  2) เปิดกลางเกม: แบ่ง 2 กลุ่ม (2-medoids) แล้วติดป้ายด้วย
 *     กรอบเขียว > สกินของเราที่เคยจำ > ตำแหน่งบนล่าง (เฉพาะเมื่อห่างกันชัด)
 *  ถ้าไม่มีหลักฐานพอ จะคืน null แทนการเดา
 *
 * ทุกเมธอดต้องเรียกจาก thread เดียว (worker)
 */
class PieceSideClassifier(
    private val loadSkin: () -> String?,
    private val saveSkin: (String) -> Unit,
    private val isArrow: (Int, Int, Int) -> Boolean,
    private val clock: () -> Long = { SystemClock.uptimeMillis() }
) {
    companion object {
        const val MINE = 1
        const val OPP = 2

        private const val GRID = 20
        private const val RADIUS = 0.34f        // ไม่โดนเลขช่องมุมขวาบนและกรอบ [ ]
        private const val INNER = 0.17f
        private const val BINS = 16             // 12 hue + 4 gray
        private const val DIM = BINS * 2        // วงใน + วงนอก

        private const val MIN_SEP = 0.35f       // สองฝั่งต้องต่างกันอย่างน้อยเท่านี้
        private const val KNOWN = 0.25f
        private const val SAVED_MATCH = 0.30f
        private const val SAVED_MARGIN = 0.15f
        private const val UNKNOWN = 0.55f       // ไม่เหมือนฝั่งไหนเลย
        private const val STABLE_MS = 150L
        private const val MISMATCH_MS = 1500L
        private const val VETO_MS = 300L
    }

    private var mine: FloatArray? = null
    private var opp: FloatArray? = null
    private var mineKing: FloatArray? = null
    private var oppKing: FloatArray? = null
    private var confirmed = false
    private var flipped = false

    private var saved: FloatArray? = null
    private var savedLoaded = false

    private var pendMask = -1L
    private var pendSince = 0L
    private var mismatchSince = 0L
    private var vetoSince = 0L
    private var vetoHits = 0

    private var lastFeats: Array<FloatArray?>? = null
    private var lastSide: IntArray? = null
    private var lastMasked: Set<Int> = emptySet()
    private var lastStable: Boolean = false

    val ready: Boolean get() = mine != null && opp != null

    /** ล้างความจำของแมตช์ (สกินของเราที่บันทึกไว้ยังอยู่) */
    fun reset() {
        dropPrototypes()
        flipped = false
        pendMask = -1L
        lastFeats = null
        lastSide = null
        lastMasked = emptySet()
        lastStable = false
    }

    /** ออกจากกระดานไปแล้วกลับมา: เก็บ prototype ไว้ แต่ยอมให้กรอบเขียวแย้งได้ */
    fun allowReEnroll() {
        confirmed = false
        pendMask = -1L
        mismatchSince = 0L
        vetoSince = 0L
        vetoHits = 0
    }

    /** true ครั้งเดียวเมื่อป้ายฝั่ง "สลับ" จากเดิม */
    fun consumeChanged(): Boolean {
        val f = flipped
        flipped = false
        return f
    }

    fun feature(
        bmp: Bitmap,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        skipArrow: Boolean
    ): FloatArray {
        val hist = FloatArray(DIM)
        val hsv = FloatArray(3)
        for (gy in 0 until GRID) {
            val v = 0.5f - RADIUS + 2f * RADIUS * (gy + 0.5f) / GRID
            for (gx in 0 until GRID) {
                val u = 0.5f - RADIUS + 2f * RADIUS * (gx + 0.5f) / GRID
                val du = u - 0.5f
                val dv = v - 0.5f
                val d2 = du * du + dv * dv
                if (d2 > RADIUS * RADIUS) continue
                val x = (cellX + cellW * u).toInt().coerceIn(0, bmp.width - 1)
                val y = (cellY + cellH * v).toInt().coerceIn(0, bmp.height - 1)
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (skipArrow && isArrow(r, g, b)) continue
                toHsv(r, g, b, hsv)
                addBin(hist, if (d2 <= INNER * INNER) 0 else BINS, hsv)
            }
        }
        // sqrt ของสัดส่วน -> dot product คือ Bhattacharyya coefficient
        for (zone in 0..1) {
            val off = zone * BINS
            var sum = 0f
            for (i in 0 until BINS) sum += hist[off + i]
            val minPx = if (zone == 0) 12f else 30f
            if (sum < minPx) {
                for (i in 0 until BINS) hist[off + i] = 0f
                continue
            }
            for (i in 0 until BINS) hist[off + i] = sqrt(hist[off + i] / sum * 0.5f)
        }
        return hist
    }

    fun looksKnown(f: FloatArray): Boolean {
        loadSaved()
        return listOf(mine, opp, mineKing, oppKing, saved).any { it != null && dist(f, it) < KNOWN }
    }

    /** คืน array ขนาด 64 (MINE/OPP ที่ช่องมีหมาก) หรือ null ถ้ายังไม่มั่นใจ */
    fun resolve(
        occ: List<Int>,
        feats: Array<FloatArray?>,
        brackets: Set<Int>,
        masked: Set<Int>,
        readOnly: Boolean = false
    ): IntArray? {
        if (!readOnly) {
            val now = clock()
            var mask = 0L
            for (k in occ) mask = mask or (1L shl k)
            if (mask != pendMask) {
                pendMask = mask
                pendSince = now
            }
            val clean = occ.filter { it !in masked && feats[it] != null }

            // เรียนรู้เฉพาะเมื่อตำแหน่งนิ่ง กันเฟรมกลางแอนิเมชัน
            if (now - pendSince >= STABLE_MS) {
                if (!enrollFromHomeRows(clean, feats)) {
                    if (!ready) {
                        enrollByClustering(clean, feats, brackets)
                    } else {
                        checkMismatch(clean, feats, now)
                        checkBracketVeto(clean, feats, brackets, now)
                    }
                }
            }
        }
        if (!ready) return null

        val side = IntArray(64)
        for (k in occ) side[k] = sideOf(feats[k] ?: return null)
        if (!readOnly) {
            lastFeats = feats
            lastSide = side
            lastMasked = masked
            lastStable = (clock() - pendSince >= STABLE_MS)
        }
        return side
    }

    /** จำหน้าตาฮอสจากตำแหน่งที่ตัวติดตามฮอสยืนยันแล้ว (เฉพาะเฟรมที่นิ่งและไม่โดนลูกศรทับ) */
    fun learnKings(myKings: Set<Int>, oppKings: Set<Int>) {
        if (!lastStable) return
        val feats = lastFeats ?: return
        val side = lastSide ?: return
        val masked = lastMasked
        for (k in myKings) if (k !in masked && side[k] == MINE) feats[k]?.let { mineKing = it }
        for (k in oppKings) if (k !in masked && side[k] == OPP) feats[k]?.let { oppKing = it }
    }

    private fun sideOf(f: FloatArray): Int =
        if (distTo(f, mine, mineKing) <= distTo(f, opp, oppKing)) MINE else OPP

    private fun distTo(f: FloatArray, man: FloatArray?, king: FloatArray?): Float {
        var d = 1f
        if (man != null) d = min(d, dist(f, man))
        if (king != null) d = min(d, dist(f, king))
        return d
    }

    private fun dist(a: FloatArray, b: FloatArray): Float {
        var dot0 = 0f
        var a0 = 0f
        var b0 = 0f
        for (i in 0 until BINS) {
            dot0 += a[i] * b[i]
            a0 += a[i] * a[i]
            b0 += b[i] * b[i]
        }
        var dot1 = 0f
        var a1 = 0f
        var b1 = 0f
        for (i in BINS until DIM) {
            dot1 += a[i] * b[i]
            a1 += a[i] * a[i]
            b1 += b[i] * b[i]
        }
        val has0 = a0 > 1e-6f && b0 > 1e-6f
        val has1 = a1 > 1e-6f && b1 > 1e-6f
        val dot = when {
            has0 && has1 -> dot0 + dot1
            has0 -> dot0 * 2f
            has1 -> dot1 * 2f
            else -> return 1f
        }
        return sqrt(max(0f, 1f - dot))
    }

    private fun medoid(ids: List<Int>, feats: Array<FloatArray?>): FloatArray {
        var best = feats[ids[0]]!!
        var bestSum = Float.MAX_VALUE
        for (i in ids) {
            val f = feats[i]!!
            var sum = 0f
            for (j in ids) sum += dist(f, feats[j]!!)
            if (sum < bestSum) {
                bestSum = sum
                best = f
            }
        }
        return best
    }

    private fun enrollFromHomeRows(clean: List<Int>, feats: Array<FloatArray?>): Boolean {
        val top = clean.filter { it / 8 <= 1 }
        val bot = clean.filter { it / 8 >= 6 }
        if (top.size < 6 || bot.size < 6) return false
        val t = medoid(top, feats)
        val b = medoid(bot, feats)
        if (dist(t, b) < MIN_SEP) return false
        assign(b, t, isConfirmed = true)
        return true
    }

    private fun enrollByClustering(
        clean: List<Int>,
        feats: Array<FloatArray?>,
        brackets: Set<Int>
    ) {
        val n = clean.size
        if (n < 2) return
        // 2-medoids แบบลองครบทุกคู่: n <= 16 จึงเบามากและได้ผลเดิมทุกครั้ง
        val d = Array(n) { i -> FloatArray(n) { j -> dist(feats[clean[i]]!!, feats[clean[j]]!!) } }
        var bi = -1
        var bj = -1
        var best = Float.MAX_VALUE
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (d[i][j] < MIN_SEP) continue
                var cost = 0f
                for (k in 0 until n) cost += min(d[i][k], d[j][k])
                if (cost < best) {
                    best = cost
                    bi = i
                    bj = j
                }
            }
        }
        if (bi < 0) return
        val a = clean.indices.filter { d[bi][it] <= d[bj][it] }.map { clean[it] }
        val b = clean.indices.filter { d[bi][it] > d[bj][it] }.map { clean[it] }
        val pa = feats[clean[bi]]!!
        val pb = feats[clean[bj]]!!

        // ก) กรอบเขียว = หมากเราที่เดินได้
        val va = a.count { it in brackets }
        val vb = b.count { it in brackets }
        if (va != vb) {
            if (va > vb) assign(pa, pb, false) else assign(pb, pa, false)
            return
        }
        // ข) สกินของเราจากแมตช์ก่อน
        loadSaved()
        saved?.let { s ->
            val da = dist(s, pa)
            val db = dist(s, pb)
            if (min(da, db) < SAVED_MATCH && kotlin.math.abs(da - db) >= SAVED_MARGIN) {
                if (da < db) assign(pa, pb, false) else assign(pb, pa, false)
                return
            }
        }
        // ค) ตำแหน่ง: ใช้เฉพาะเมื่อสองกลุ่มอยู่ห่างกันอย่างน้อย 2 แถว
        val ra = a.sumOf { it / 8 }.toFloat() / a.size
        val rb = b.sumOf { it / 8 }.toFloat() / b.size
        if (ra - rb >= 2f) assign(pa, pb, false) else if (rb - ra >= 2f) assign(pb, pa, false)
    }

    private fun assign(newMine: FloatArray, newOpp: FloatArray, isConfirmed: Boolean) {
        val oldMine = mine
        val oldOpp = opp
        val swapped = oldMine != null && oldOpp != null &&
            dist(newMine, oldOpp) + dist(newOpp, oldMine) < dist(newMine, oldMine) + dist(newOpp, oldOpp)
        val changed = oldMine == null || oldOpp == null ||
            dist(newMine, oldMine) > KNOWN || dist(newOpp, oldOpp) > KNOWN
        if (swapped) flipped = true
        if (changed) {
            mineKing = null
            oppKing = null
        }
        mine = newMine
        opp = newOpp
        confirmed = isConfirmed
        mismatchSince = 0L
        vetoSince = 0L
        vetoHits = 0
        // บันทึกเฉพาะป้ายที่ได้จากตำแหน่งเริ่มเกม
        if (isConfirmed && changed) {
            saved = newMine
            savedLoaded = true
            saveSkin("v2:" + newMine.joinToString(","))
        }
    }

    private fun dropPrototypes() {
        mine = null
        opp = null
        mineKing = null
        oppKing = null
        confirmed = false
        mismatchSince = 0L
        vetoSince = 0L
        vetoHits = 0
    }

    /** หมากส่วนใหญ่ไม่เหมือน prototype เลยนานพอ = สกินเปลี่ยน -> เรียนใหม่ */
    private fun checkMismatch(clean: List<Int>, feats: Array<FloatArray?>, now: Long) {
        val unknown = clean.count {
            val f = feats[it]!!
            distTo(f, mine, mineKing) > UNKNOWN && distTo(f, opp, oppKing) > UNKNOWN
        }
        if (unknown * 2 <= clean.size) {
            mismatchSince = 0L
            return
        }
        if (mismatchSince == 0L) mismatchSince = now
        if (now - mismatchSince >= MISMATCH_MS) dropPrototypes()
    }

    /** ป้ายที่ยังไม่ confirmed: ถ้ากรอบเขียวอยู่บนฝั่ง OPP ล้วนซ้ำๆ ให้สลับ */
    private fun checkBracketVeto(
        clean: List<Int>,
        feats: Array<FloatArray?>,
        brackets: Set<Int>,
        now: Long
    ) {
        if (confirmed) return
        val marked = clean.filter { it in brackets }
        if (marked.isEmpty()) return
        if (marked.any { sideOf(feats[it]!!) == MINE }) {
            vetoSince = 0L
            vetoHits = 0
            return
        }
        if (vetoSince == 0L) vetoSince = now
        vetoHits++
        if (vetoHits >= 2 && now - vetoSince >= VETO_MS) {
            mine = opp.also { opp = mine }
            mineKing = oppKing.also { oppKing = mineKing }
            flipped = true
            vetoSince = 0L
            vetoHits = 0
        }
    }

    private fun loadSaved() {
        if (savedLoaded) return
        savedLoaded = true
        val s = loadSkin() ?: return
        if (!s.startsWith("v2:")) return
        val parts = s.substring(3).split(',')
        if (parts.size != DIM) return
        val out = FloatArray(DIM)
        for (i in 0 until DIM) out[i] = parts[i].toFloatOrNull() ?: return
        saved = out
    }

    private fun toHsv(r: Int, g: Int, b: Int, out: FloatArray) {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val delta = (mx - mn).toFloat()
        out[2] = mx / 255f
        out[1] = if (mx == 0) 0f else delta / mx
        var h = 0f
        if (delta > 0f) {
            h = when (mx) {
                r -> (g - b) / delta
                g -> (b - r) / delta + 2f
                else -> (r - g) / delta + 4f
            } * 60f
            if (h < 0f) h += 360f
        }
        out[0] = h
    }

    /** soft binning กันค่าที่อยู่ตรงรอยต่อ bin แกว่งไปมา */
    private fun addBin(hist: FloatArray, off: Int, hsv: FloatArray) {
        if (hsv[1] < 0.22f || hsv[2] < 0.18f) {
            val pos = (hsv[2] * 4f - 0.5f).coerceIn(0f, 3f)
            val i = pos.toInt()
            val f = pos - i
            hist[off + 12 + i] += 1f - f
            hist[off + 12 + min(3, i + 1)] += f
        } else {
            val pos = hsv[0] / 30f
            val i = pos.toInt()
            val f = pos - i
            hist[off + i % 12] += 1f - f
            hist[off + (i + 1) % 12] += f
        }
    }
}