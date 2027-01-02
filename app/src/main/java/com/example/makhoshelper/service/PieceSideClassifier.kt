package com.example.makhoshelper.service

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
 *     กรอบเขียว > กรอบทอง+วงแหวนเจ้าของตา > สีส้ม/ขาวตามทิศเลขกระดาน
 *     > หมากธรรมดาที่ยืนแถวสุดขอบ > สกินของเราที่เคยจำ (แยกตามฝั่งผู้เดินก่อน)
 *     > ตำแหน่งบนล่าง (เฉพาะเมื่อห่างกันชัด)
 *  ถ้าไม่มีหลักฐานพอ จะคืน null แทนการเดา
 *
 * ทุกเมธอดต้องเรียกจาก thread เดียว (worker)
 */
class PieceSideClassifier(
    private val loadSkin: () -> String?,
    private val saveSkin: (String) -> Unit,
    private val isArrow: (Int, Int, Int) -> Boolean,
    private val isArrowAt: ((Int, Int, Int, Int, Int) -> Boolean)? = null,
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

    private var savedFirst: FloatArray? = null
    private var savedSecond: FloatArray? = null
    private var savedLegacy: FloatArray? = null
    private var savedLoaded = false
    private var lastOurOrange: Boolean? = null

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

    private fun checkArrowPx(x: Int, y: Int, r: Int, g: Int, b: Int): Boolean {
        val fn = isArrowAt
        return if (fn != null) fn(x, y, r, g, b) else isArrow(r, g, b)
    }

    fun feature(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        skipArrow: Boolean
    ): FloatArray {
        val hist = FloatArray(DIM)
        val hsv = FloatArray(3)
        val px = IntArray(GRID * GRID)
        val zone = IntArray(GRID * GRID)
        val arrowHit = BooleanArray(GRID * GRID)
        var n = 0
        var arrowPx = 0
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
                px[n] = p
                zone[n] = if (d2 <= INNER * INNER) 0 else BINS
                val hit = if (skipArrow) checkArrowPx(x, y, r, g, b) else isArrow(r, g, b)
                arrowHit[n] = hit
                if (hit) arrowPx++
                n++
            }
        }
        // ลูกศรพาดผ่านหมาก: ตัดพิกเซลก้านลูกศร/เงา/จุดพักออกเสมอเพื่อไม่ให้สีฟ้า/ชมพู/เงาดำปนเข้าฮิสโตแกรม
        val dropArrow = skipArrow || (arrowPx > 0 && arrowPx * 2 < n)
        for (i in 0 until n) {
            if (dropArrow && arrowHit[i]) continue
            val p = px[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            toHsv(r, g, b, hsv)
            addBin(hist, zone[i], hsv)
        }
        // sqrt ของสัดส่วน -> dot product คือ Bhattacharyya coefficient
        for (z in 0..1) {
            val off = z * BINS
            var sum = 0f
            for (i in 0 until BINS) sum += hist[off + i]
            val minPx = if (z == 0) 10f else 24f
            if (sum < minPx) {
                for (i in 0 until BINS) hist[off + i] = 0f
                continue
            }
            for (i in 0 until BINS) hist[off + i] = sqrt(hist[off + i] / sum * 0.5f)
        }
        return hist
    }

    /** อ่านฝั่งของหมากในช่องเดียวแบบไม่แก้สถานะภายใน ใช้แยกกรอบเขียว MINE vs OPP ในโหมดแนวตั้ง 2 ผู้เล่น */
    fun classifyCellSideReadOnly(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        skipArrow: Boolean
    ): Int {
        if (!ready) return 0
        val f = feature(bmp, cellX, cellY, cellW, cellH, skipArrow)
        var energy = 0f
        for (v in f) energy += v * v
        if (energy < 1e-4f) return 0
        return sideOf(f)
    }

    fun looksKnown(f: FloatArray): Boolean {
        loadSaved()
        return listOf(mine, opp, mineKing, oppKing, savedFirst, savedSecond, savedLegacy).any { it != null && dist(f, it) < KNOWN }
    }

    /**
     * คืน array ขนาด 64 (MINE/OPP ที่ช่องมีหมาก) หรือ null ถ้ายังไม่มั่นใจ
     *
     * @param goldBrackets  ช่องที่มีกรอบทอง [ ] (หมากที่เพิ่งเดินจบ)
     * @param ringOwner     เจ้าของตาปัจจุบันจากวงแหวนอวาตาร์ (MINE/OPP/0)
     * @param visualKings   ช่องที่ตัวตรวจฮอสจากภาพบอกว่าเป็นฮอส (ไม่นับเป็นหมากธรรมดา)
     * @param ourIsOrange   หมากของเราเป็นสีส้มหรือไม่ (null = ไม่ทราบ)
     * @param colorVotes    +1 = ช่องนี้เป็นหมากสีส้ม, -1 = หมากสีขาว/เงิน, 0 = ไม่แน่ใจ
     * @param allowGreenVeto อนุญาตให้กรอบเขียวสั่งสลับฝั่งได้หรือไม่ (ปิดในโหมดแนวตั้ง 2P เพราะฝั่งบนก็มีกรอบเขียว)
     */
    fun resolve(
        occ: List<Int>,
        feats: Array<FloatArray?>,
        brackets: Set<Int>,
        masked: Set<Int>,
        readOnly: Boolean = false,
        goldBrackets: Set<Int> = emptySet(),
        ringOwner: Int = 0,
        visualKings: Set<Int> = emptySet(),
        ourIsOrange: Boolean? = null,
        colorVotes: IntArray? = null,
        allowGreenVeto: Boolean = true
    ): IntArray? {
        if (!readOnly) {
            val now = clock()
            if (ourIsOrange != null) {
                if (ready && lastOurOrange != null && lastOurOrange != ourIsOrange) {
                    allowReEnroll()
                }
                lastOurOrange = ourIsOrange
            }
            var mask = 0L
            for (k in occ) mask = mask or (1L shl k)
            if (mask != pendMask) {
                pendMask = mask
                pendSince = now
            }
            val clean = occ.filter { it !in masked && feats[it] != null }
            val ev = Evidence(brackets, goldBrackets, ringOwner, visualKings, ourIsOrange, colorVotes, allowGreenVeto)

            // เริ่มกระดานใหม่ (หรือสลับสีในเกม 2): ยืนยันฝั่งจากแถวบ้านทันทีในเฟรมแรกไม่ต้องรอ STABLE_MS
            val fullHomeLayout = clean.count { it / 8 <= 1 } >= 7 && clean.count { it / 8 >= 6 } >= 7
            val enrolledImmediate = ((!ready || !confirmed || fullHomeLayout) && enrollFromHomeRows(clean, feats))
            // เรียนรู้เฉพาะเมื่อตำแหน่งนิ่ง กันเฟรมกลางแอนิเมชัน
            if (!enrolledImmediate && now - pendSince >= STABLE_MS) {
                if (!enrollFromHomeRows(clean, feats)) {
                    if (!ready) {
                        enrollByClustering(clean, feats, ev)
                    } else {
                        checkMismatch(clean, feats, now)
                        checkVeto(clean, feats, ev, now)
                    }
                }
            }
        }
        if (!ready) return null

        val side = IntArray(64)
        for (k in occ) {
            val f = feats[k] ?: return null
            side[k] = sideOf(f)
        }
        if (!readOnly) {
            lastFeats = feats
            lastSide = side
            lastMasked = masked
            lastStable = (clock() - pendSince >= STABLE_MS)
        }
        return side
    }

    private class Evidence(
        val green: Set<Int>,
        val gold: Set<Int>,
        val ringOwner: Int,
        val visualKings: Set<Int>,
        val ourIsOrange: Boolean?,
        val colorVotes: IntArray?,
        val allowGreenVeto: Boolean = true
    )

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

    private fun medoid(ids: List<Int>, feats: Array<FloatArray?>): FloatArray? {
        var best: FloatArray? = null
        var bestSum = Float.MAX_VALUE
        for (i in ids) {
            val f = feats[i] ?: continue
            var sum = 0f
            for (j in ids) {
                val g = feats[j] ?: continue
                sum += dist(f, g)
            }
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
        val t = medoid(top, feats) ?: return false
        val b = medoid(bot, feats) ?: return false
        if (dist(t, b) < MIN_SEP) return false
        assign(b, t, isConfirmed = true)
        return true
    }

    /**
     * ตัดสินว่ากลุ่ม a หรือ b เป็นของเรา ตามลำดับหลักฐาน
     * คืน +1 = a เป็นของเรา, -1 = b เป็นของเรา, 0 = ยังไม่ชัด
     */
    private fun decideByEvidence(
        a: List<Int>,
        b: List<Int>,
        pa: FloatArray,
        pb: FloatArray,
        ev: Evidence
    ): Int {
        // 1) กรอบเขียว = หมากเราที่เดินได้
        val va = a.count { it in ev.green }
        val vb = b.count { it in ev.green }
        if (va != vb) return if (va > vb) 1 else -1
        // 2) กรอบทอง = หมากที่เพิ่งเดินจบ: วงแหวนอยู่ฝั่งคู่แข่ง -> เป็นของเรา และกลับกัน
        if (ev.ringOwner != 0) {
            val ga = a.count { it in ev.gold }
            val gb = b.count { it in ev.gold }
            if (ga != gb) {
                val goldIsMine = ev.ringOwner == OPP
                val aHasGold = ga > gb
                return if (aHasGold == goldIsMine) 1 else -1
            }
        }
        // 3) สีส้ม/ขาวของหมากเทียบกับทิศเลขกระดาน (BoardNumberReader) — อยู่เหนือ rowScore เพื่อกันสลับฝั่งปลายกระดาน
        val orange = ev.ourIsOrange
        val votes = ev.colorVotes
        if (orange != null && votes != null) {
            val ca = a.sumOf { votes[it] }
            val cb = b.sumOf { votes[it] }
            val oppositeSides = (ca > 0 && cb < 0) || (ca < 0 && cb > 0)
            if (oppositeSides && kotlin.math.abs(ca - cb) >= 2) {
                val aMoreOrange = ca > cb
                return if (aMoreOrange == orange) 1 else -1
            }
        }
        // 4) หมากธรรมดาที่ยืนแถวสุดขอบ: แถวล่าง = เรา, แถวบน = คู่แข่ง (ถ้าเป็นฮอสต้องเลื่อนขั้นแล้ว)
        val sa = rowScore(a, ev)
        val sb = rowScore(b, ev)
        if (sa != sb) return if (sa > sb) 1 else -1
        // 5) สกินของเราจากแมตช์ก่อน (เลือกช่องที่ตรงกับฝั่งผู้เดินก่อน)
        loadSaved()
        val cands = savedCandidates(ev.ourIsOrange)
        if (cands.isNotEmpty()) {
            val da = cands.minOf { dist(it, pa) }
            val db = cands.minOf { dist(it, pb) }
            if (min(da, db) < SAVED_MATCH && kotlin.math.abs(da - db) >= SAVED_MARGIN) {
                return if (da < db) 1 else -1
            }
        }
        // 6) ตำแหน่ง: ใช้เฉพาะเมื่อสองกลุ่มอยู่ห่างกันอย่างน้อย 2 แถว
        val ra = a.sumOf { it / 8 }.toFloat() / max(1, a.size)
        val rb = b.sumOf { it / 8 }.toFloat() / max(1, b.size)
        if (ra - rb >= 2f) return 1
        if (rb - ra >= 2f) return -1
        return 0
    }

    /** คะแนนความเป็นของเรา: หมากธรรมดาแถวล่างสุด +1, หมากธรรมดาแถวบนสุด -1 */
    private fun rowScore(group: List<Int>, ev: Evidence): Int {
        var s = 0
        for (k in group) {
            if (k in ev.visualKings) continue
            val row = k / 8
            if (row == 7) s++ else if (row == 0) s--
        }
        return s
    }

    private fun savedCandidates(ourIsOrange: Boolean?): List<FloatArray> {
        val out = ArrayList<FloatArray>(3)
        when (ourIsOrange) {
            true -> savedFirst?.let { out.add(it) }
            false -> savedSecond?.let { out.add(it) }
            null -> {
                savedFirst?.let { out.add(it) }
                savedSecond?.let { out.add(it) }
            }
        }
        savedLegacy?.let { out.add(it) }
        return out
    }

    private fun enrollByClustering(
        clean: List<Int>,
        feats: Array<FloatArray?>,
        ev: Evidence
    ) {
        val n = clean.size
        if (n < 2) return
        val fs = ArrayList<FloatArray>(n)
        for (k in clean) fs.add(feats[k] ?: return)
        // 2-medoids แบบลองครบทุกคู่: n <= 16 จึงเบามากและได้ผลเดิมทุกครั้ง
        val d = Array(n) { i -> FloatArray(n) { j -> dist(fs[i], fs[j]) } }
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
        val pa = fs[bi]
        val pb = fs[bj]
        when (decideByEvidence(a, b, pa, pb, ev)) {
            1 -> assign(pa, pb, false)
            -1 -> assign(pb, pa, false)
            else -> Unit
        }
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
            when (lastOurOrange) {
                true -> savedFirst = newMine
                false -> savedSecond = newMine
                null -> savedLegacy = newMine
            }
            savedLoaded = true
            saveSkin(encodeSaved())
        }
    }

    private fun encodeSaved(): String {
        val f = savedFirst?.joinToString(",") ?: ""
        val s = savedSecond?.joinToString(",") ?: ""
        val l = savedLegacy
        return if (l != null && f.isEmpty() && s.isEmpty()) "v2:" + l.joinToString(",")
        else "v3:F:$f|S:$s"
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
            val f = feats[it]
            f != null && distTo(f, mine, mineKing) > UNKNOWN && distTo(f, opp, oppKing) > UNKNOWN
        }
        if (unknown * 2 <= clean.size) {
            mismatchSince = 0L
            return
        }
        if (mismatchSince == 0L) mismatchSince = now
        if (now - mismatchSince >= MISMATCH_MS) dropPrototypes()
    }

    /** ป้ายฝั่ง: กรอบเขียวแย้งได้ทุกสกินแม้ confirmed; ส่วน gold/colorVotes/row ทำงานเฉพาะเมื่อยังไม่ confirmed */
    private fun checkVeto(
        clean: List<Int>,
        feats: Array<FloatArray?>,
        ev: Evidence,
        now: Long
    ) {
        fun sideAt(k: Int): Int? = feats[k]?.let { sideOf(it) }

        // 0) กรอบเขียว (ev.green): อนุญาตให้แย้งเฉพาะโหมดแนวนอน 1P (ในโหมดแนวตั้ง 2P ผู้เล่นฝั่งบนก็มีกรอบเขียวในตาเขา)
        if (ev.allowGreenVeto) {
            val marked = clean.filter { it in ev.green }
            if (marked.isNotEmpty()) {
                if (marked.any { sideAt(it) == MINE }) {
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
                return
            }
        }

        // คง if (confirmed) return ก่อน gold และ colorVotes เพื่อไม่ให้สกินโทนอุ่นที่ยืนยันจากแถวบ้านแล้วโดนสลับฝั่ง
        if (confirmed) return

        var evidence = false
        var contradiction = false

        // 1) กรอบทอง + วงแหวนเจ้าของตา
        if (ev.ringOwner != 0) {
            val gold = clean.filter { it in ev.gold }
            if (gold.isNotEmpty()) {
                evidence = true
                val want = if (ev.ringOwner == OPP) MINE else OPP
                if (gold.none { sideAt(it) == want }) contradiction = true
            }
        }

        // 2) ourIsOrange + colorVotes Veto (เมื่อยังไม่ confirmed เช่น หลังสลับฝั่งเกม 2 หรือเปิดกลาง/ปลายเกม)
        val orange = ev.ourIsOrange
        val votes = ev.colorVotes
        if (!evidence && orange != null && votes != null) {
            var mineVote = 0
            var oppVote = 0
            for (k in clean) {
                val s = sideAt(k) ?: continue
                val v = votes[k]
                if (s == MINE) mineVote += v else if (s == OPP) oppVote += v
            }
            val oppositeSides = (mineVote > 0 && oppVote < 0) || (mineVote < 0 && oppVote > 0)
            if (oppositeSides && kotlin.math.abs(mineVote - oppVote) >= 2) {
                evidence = true
                val mineIsOrange = mineVote > oppVote
                if (mineIsOrange != orange) contradiction = true
            }
        }

        // 3) ห้ามใช้ bottomMen/topMen (row 0/7) สั่งสลับฝั่งเมื่อเข้ากลาง/ปลายกระดาน (clean.size <= 12)
        if (!evidence && clean.size > 12) {
            val bottomMen = clean.filter { it / 8 == 7 && it !in ev.visualKings }
            val topMen = clean.filter { it / 8 == 0 && it !in ev.visualKings }
            if (bottomMen.isNotEmpty() || topMen.isNotEmpty()) {
                evidence = true
                val badBottom = bottomMen.any { sideAt(it) == OPP }
                val badTop = topMen.any { sideAt(it) == MINE }
                val goodBottom = bottomMen.any { sideAt(it) == MINE }
                val goodTop = topMen.any { sideAt(it) == OPP }
                if ((badBottom || badTop) && !goodBottom && !goodTop) contradiction = true
            }
        }
        if (!evidence) return
        if (!contradiction) {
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
        if (s.startsWith("v2:")) {
            savedLegacy = parseVec(s.substring(3))
            return
        }
        if (s.startsWith("v3:F:")) {
            val body = s.substring(5)
            val cut = body.indexOf("|S:")
            if (cut < 0) return
            savedFirst = parseVec(body.substring(0, cut))
            savedSecond = parseVec(body.substring(cut + 3))
        }
    }

    private fun parseVec(csv: String): FloatArray? {
        if (csv.isEmpty()) return null
        val parts = csv.split(',')
        if (parts.size != DIM) return null
        val out = FloatArray(DIM)
        for (i in 0 until DIM) out[i] = parts[i].toFloatOrNull() ?: return null
        return out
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