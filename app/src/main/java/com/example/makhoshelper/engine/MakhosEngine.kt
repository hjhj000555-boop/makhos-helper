package com.example.makhoshelper.engine

object MakhosEngine {
    const val EMPTY = 0
    const val P_MAN = 1
    const val P_KING = 2
    const val O_MAN = -1
    const val O_KING = -2
    const val MAX_DEPTH = 40
    const val MATE = 29000

    data class Move(
        val fromRow: Int, val fromCol: Int, val toRow: Int, val toCol: Int,
        val captures: List<Pair<Int, Int>>, val score: Int, val path: List<Pair<Int, Int>>
    )

    private const val WIN = 30000
    private const val INF = 32000
    private const val MAXPLY = 96
    private const val MAXM = 96
    private const val TTN = 1 shl 19
    private const val EXACT = 1
    private const val LOWER = 2
    private const val UPPER = 3

    private fun row(s: Int) = s / 4
    private fun col(s: Int) = (s % 4) * 2 + if ((s / 4) % 2 == 0) 1 else 0

    // GameIndy numbering: 1..32 from bottom-right (row 7, col 6) to top-left (row 0, col 1).
    fun toSquareNum(r: Int, c: Int): Int = (7 - r) * 4 + (7 - c) / 2 + 1

    // directions: 0 up-left, 1 up-right, 2 down-left, 3 down-right
    private val NEXT = Array(4) { d ->
        IntArray(32) { s ->
            val r = row(s) + if (d < 2) -1 else 1
            val c = col(s) + if (d % 2 == 0) -1 else 1
            if (r in 0..7 && c in 0..7) r * 4 + c / 2 else -1
        }
    }

    private val rnd = java.util.Random(20261223L)
    private val Z = Array(4) { LongArray(32) { rnd.nextLong() } }
    private val ZSIDE = rnd.nextLong()

    private val ttKey = LongArray(TTN)
    private val ttInfo = IntArray(TTN)
    private val ttMove = IntArray(TTN)
    private val ttCap = IntArray(TTN)

    private val mv = Array(MAXPLY) { IntArray(MAXM) }
    private val cp = Array(MAXPLY) { IntArray(MAXM) }
    private val ord = Array(MAXPLY) { IntArray(MAXM) }
    private val cnt = IntArray(MAXPLY)
    private val rootPath = Array(MAXM) { IntArray(16) }
    private val rootLen = IntArray(MAXM)
    private val curPath = IntArray(16)
    private val line = LongArray(MAXPLY)
    private val killers = Array(MAXPLY) { IntArray(2) }
    private val history = Array(2) { IntArray(1024) }
    private val played = HashMap<Long, Int>()

    private var lastRoot = 0L
    private var lastKey = 0L
    private var nodes = 0
    private var deadline = 0L
    private var repLow = MAXPLY

    private object Timeout : RuntimeException()

    private fun hash(mm: Int, mk: Int, om: Int, ok: Int, side: Int): Long {
        var h = if (side == 1) ZSIDE else 0L
        for (t in 0..3) {
            var b = when (t) {
                0 -> if (side == 0) mm else om
                1 -> if (side == 0) mk else ok
                2 -> if (side == 0) om else mm
                else -> if (side == 0) ok else mk
            }
            while (b != 0) {
                h = h xor Z[t][Integer.numberOfTrailingZeros(b)]
                b = b and (b - 1)
            }
        }
        return h
    }

    private fun add(ply: Int, from: Int, to: Int, cap: Int, len: Int) {
        val m = from or (to shl 5)
        val n = cnt[ply]
        for (i in 0 until n) if (mv[ply][i] == m && cp[ply][i] == cap) return
        if (n >= MAXM) return
        mv[ply][n] = m
        cp[ply][n] = cap
        cnt[ply] = n + 1
        if (ply == 0) {
            curPath.copyInto(rootPath[n])
            rootLen[n] = len
        }
    }

    // Captured pieces stay on the board as blockers until the whole move ends.
    private fun jumps(ply: Int, from: Int, s: Int, king: Boolean, side: Int, opp: Int, occ: Int, cap: Int, len: Int) {
        var found = false
        val d0 = if (king || side == 0) 0 else 2
        val d1 = if (king || side == 1) 3 else 1
        for (d in d0..d1) {
            var n = NEXT[d][s]
            if (king) while (n >= 0 && (occ and (1 shl n)) == 0) n = NEXT[d][n]
            if (n < 0 || (opp and (1 shl n)) == 0 || (cap and (1 shl n)) != 0) continue
            val l = NEXT[d][n]
            if (l < 0 || (occ and (1 shl l)) != 0) continue
            found = true
            val c = cap or (1 shl n)
            if (ply == 0 && len < 16) curPath[len] = l
            val promoted = !king && row(l) == (if (side == 0) 0 else 7)
            if (promoted) add(ply, from, l, c, minOf(len + 1, 16))
            else jumps(ply, from, l, king, side, opp, occ, c, len + 1)
        }
        if (!found && cap != 0) add(ply, from, s, cap, minOf(len, 16))
    }

    private fun generate(ply: Int, mm: Int, mk: Int, om: Int, ok: Int, side: Int, capturesOnly: Boolean) {
        cnt[ply] = 0
        val occ = mm or mk or om or ok
        var b = mm or mk
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            if (ply == 0) curPath[0] = s
            jumps(ply, s, s, (mk and (1 shl s)) != 0, side, om or ok, occ and (1 shl s).inv(), 0, 1)
        }
        if (cnt[ply] > 0 || capturesOnly) return
        b = mm or mk
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val king = (mk and (1 shl s)) != 0
            val d0 = if (king || side == 0) 0 else 2
            val d1 = if (king || side == 1) 3 else 1
            for (d in d0..d1) {
                var n = NEXT[d][s]
                while (n >= 0 && (occ and (1 shl n)) == 0) {
                    if (ply == 0) { curPath[0] = s; curPath[1] = n }
                    add(ply, s, n, 0, 2)
                    n = if (king) NEXT[d][n] else -1
                }
            }
        }
    }

    private fun evaluate(mm: Int, mk: Int, om: Int, ok: Int, side: Int): Int {
        val pm = if (side == 0) mm else om
        val pk = if (side == 0) mk else ok
        val em = if (side == 0) om else mm
        val ek = if (side == 0) ok else mk
        val total = Integer.bitCount(pm or pk or em or ek)
        val end = total <= 8
        val material = 100 * (Integer.bitCount(pm) - Integer.bitCount(em)) +
            300 * (Integer.bitCount(pk) - Integer.bitCount(ek))
        var score = material
        val occ = pm or pk or em or ek
        var b = occ
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val bit = 1 shl s
            val mine = ((pm or pk) and bit) != 0
            val r = row(s)
            val c = col(s)
            var v = 0
            if (((pk or ek) and bit) != 0) {
                if (r + c == 7) v += 18
                for (d in 0..3) {
                    var n = NEXT[d][s]
                    while (n >= 0 && (occ and (1 shl n)) == 0) { v += 3; n = NEXT[d][n] }
                }
            } else {
                val adv = if (mine) 7 - r else r
                v += if (end) adv * adv * 2 else adv * 4
                if (!end && adv == 0) v += 10
                if (c in 2..5) v += 4
            }
            score += if (mine) v else -v
        }
        if (end && material != 0) {
            val sign = if (material > 0) 1 else -1
            val strongKings = if (sign > 0) pk else ek
            var weak = if (sign > 0) em or ek else pm or pk
            var chase = (12 - total) * 15
            if (strongKings != 0) {
                var w = weak
                while (w != 0) {
                    val s = Integer.numberOfTrailingZeros(w)
                    w = w and (w - 1)
                    chase += 5 * maxOf(Math.abs(2 * row(s) - 7), Math.abs(2 * col(s) - 7))
                }
                var k = strongKings
                while (k != 0) {
                    val s = Integer.numberOfTrailingZeros(k)
                    k = k and (k - 1)
                    var best = 8
                    weak = if (sign > 0) em or ek else pm or pk
                    while (weak != 0) {
                        val t = Integer.numberOfTrailingZeros(weak)
                        weak = weak and (weak - 1)
                        best = minOf(best, maxOf(Math.abs(row(s) - row(t)), Math.abs(col(s) - col(t))))
                    }
                    chase += (8 - best) * 8
                }
            }
            score += sign * chase
        }
        return if (side == 0) score else -score
    }

    private fun order(ply: Int, side: Int, hashMove: Int, hashCap: Int, mm: Int) {
        for (i in 0 until cnt[ply]) {
            val m = mv[ply][i]
            val c = cp[ply][i]
            val to = m shr 5
            ord[ply][i] = when {
                m == hashMove && c == hashCap -> 1 shl 30
                c != 0 -> (1 shl 24) + Integer.bitCount(c) * 1000
                (mm and (1 shl (m and 31))) != 0 && row(to) == (if (side == 0) 0 else 7) -> 1 shl 23
                m == killers[ply][0] -> 1 shl 22
                m == killers[ply][1] -> 1 shl 21
                else -> history[side][m]
            }
        }
    }

    private fun pick(ply: Int, i: Int) {
        var best = i
        for (j in i + 1 until cnt[ply]) if (ord[ply][j] > ord[ply][best]) best = j
        if (best == i) return
        var t = mv[ply][i]; mv[ply][i] = mv[ply][best]; mv[ply][best] = t
        t = cp[ply][i]; cp[ply][i] = cp[ply][best]; cp[ply][best] = t
        t = ord[ply][i]; ord[ply][i] = ord[ply][best]; ord[ply][best] = t
    }

    private fun child(mm: Int, mk: Int, om: Int, ok: Int, side: Int, m: Int, c: Int,
                      depth: Int, a: Int, b: Int, ply: Int, q: Int): Int {
        val fb = 1 shl (m and 31)
        val to = m shr 5
        val tb = 1 shl to
        var nm = mm
        var nk = mk
        if ((mk and fb) != 0) nk = (mk and fb.inv()) or tb
        else {
            nm = mm and fb.inv()
            if (row(to) == (if (side == 0) 0 else 7)) nk = nk or tb else nm = nm or tb
        }
        return -search(om and c.inv(), ok and c.inv(), nm, nk, 1 - side, depth, -b, -a, ply + 1, q)
    }

    private fun search(mm: Int, mk: Int, om: Int, ok: Int, side: Int, depth: Int,
                       alpha0: Int, beta0: Int, ply: Int, q: Int): Int {
        if ((++nodes and 1023) == 0 && System.currentTimeMillis() > deadline) throw Timeout
        if ((mm or mk) == 0) return -WIN + ply
        if (ply >= MAXPLY - 1) return evaluate(mm, mk, om, ok, side)

        val h = hash(mm, mk, om, ok, side)
        var i = ply - 2
        while (i >= 0) {
            if (line[i] == h) { repLow = minOf(repLow, i); return 0 }
            i -= 2
        }

        var alpha = alpha0
        var beta = beta0
        val slot = (h.toInt() and (TTN - 1))
        var hm = -1
        var hc = 0
        if (ttKey[slot] == h) {
            hm = ttMove[slot]
            hc = ttCap[slot]
            val info = ttInfo[slot]
            val d = (info shr 2) and 255
            if (depth > 0 && d >= depth) {
                var s = info shr 10
                if (s > MATE) s -= ply else if (s < -MATE) s += ply
                val flag = info and 3
                if (flag == EXACT || (flag == LOWER && s >= beta) || (flag == UPPER && s <= alpha)) return s
            }
        }

        val quiescent = depth <= 0
        generate(ply, mm, mk, om, ok, side, quiescent)
        val n = cnt[ply]
        if (quiescent) {
            if (n == 0) {
                generate(ply, mm, mk, om, ok, side, false)
                return if (cnt[ply] == 0) -WIN + ply else evaluate(mm, mk, om, ok, side)
            }
            if (q >= 8) return evaluate(mm, mk, om, ok, side)
        } else if (n == 0) return -WIN + ply

        order(ply, side, hm, hc, mm)
        line[ply] = h
        val outerRep = repLow
        repLow = MAXPLY
        val endgame = Integer.bitCount(mm or mk or om or ok) <= 8
        val ext = if (n == 1 && depth > 0 && cp[ply][0] != 0 && ply < 40) 1 else 0
        var best = -INF
        var bestM = -1
        var bestC = 0
        for (j in 0 until n) {
            pick(ply, j)
            val m = mv[ply][j]
            val c = cp[ply][j]
            val nd = if (quiescent) 0 else depth - 1 + ext
            val nq = if (quiescent) q + 1 else 0
            var v: Int
            if (j == 0 || quiescent) v = child(mm, mk, om, ok, side, m, c, nd, alpha, beta, ply, nq)
            else {
                val red = if (!endgame && depth >= 3 && j >= 4 && c == 0) 1 else 0
                v = child(mm, mk, om, ok, side, m, c, nd - red, alpha, alpha + 1, ply, nq)
                if (v > alpha && red > 0) v = child(mm, mk, om, ok, side, m, c, nd, alpha, alpha + 1, ply, nq)
                if (v > alpha && v < beta) v = child(mm, mk, om, ok, side, m, c, nd, alpha, beta, ply, nq)
            }
            if (v > best) { best = v; bestM = m; bestC = c }
            if (v > alpha) alpha = v
            if (alpha >= beta) {
                if (c == 0 && !quiescent) {
                    if (killers[ply][0] != m) { killers[ply][1] = killers[ply][0]; killers[ply][0] = m }
                    history[side][m] = minOf(history[side][m] + depth * depth, 1 shl 20)
                }
                break
            }
        }
        val myRep = repLow
        repLow = minOf(outerRep, myRep)
        if (!quiescent) {
            var s = best
            if (s > MATE) s += ply else if (s < -MATE) s -= ply
            val flag = if (best <= alpha0) UPPER else if (best >= beta) LOWER else EXACT
            val d = if (myRep < ply) 0 else minOf(depth, 255)
            ttKey[slot] = h
            ttInfo[slot] = (s shl 10) or (d shl 2) or flag
            ttMove[slot] = bestM
            ttCap[slot] = bestC
        }
        return best
    }

    @Synchronized
    fun findBestMove(board: Array<IntArray>, isPlayerTurn: Boolean = true, depth: Int = MAX_DEPTH): Move? {
        var pm = 0
        var pk = 0
        var em = 0
        var ek = 0
        for (s in 0 until 32) when (board[row(s)][col(s)]) {
            P_MAN -> pm = pm or (1 shl s)
            P_KING -> pk = pk or (1 shl s)
            O_MAN -> em = em or (1 shl s)
            O_KING -> ek = ek or (1 shl s)
        }
        val side = if (isPlayerTurn) 0 else 1
        val mm = if (side == 0) pm else em
        val mk = if (side == 0) pk else ek
        val om = if (side == 0) em else pm
        val ok = if (side == 0) ek else pk
        generate(0, mm, mk, om, ok, side, false)
        val n = cnt[0]
        if (n == 0) return null

        val total = Integer.bitCount(pm or pk or em or ek)
        if (total >= 16) played.clear()
        val start = System.currentTimeMillis()
        val budget = if (total <= 6) 5500L else 4000L
        deadline = start + budget
        nodes = 0
        repLow = MAXPLY
        history.forEach { it.fill(0) }
        killers.forEach { it.fill(0) }
        line[0] = hash(mm, mk, om, ok, side)

        if (line[0] == lastRoot) played[lastKey]?.let { played[lastKey] = maxOf(0, it - 1) }
        val list = IntArray(n) { it }
        var bestI = 0
        var bestScore = 0
        try {
            for (d in 1..depth.coerceIn(1, 60)) {
                var window = if (d >= 5) 50 else INF
                while (true) {
                    val lo = maxOf(-INF, bestScore - window)
                    val hi = minOf(INF, bestScore + window)
                    var alpha = lo
                    var top = -INF
                    var topI = list[0]
                    for ((j, i) in list.withIndex()) {
                        val m = mv[0][i]
                        val c = cp[0][i]
                        var v = if (j == 0) child(mm, mk, om, ok, side, m, c, d - 1, alpha, hi, 0, 0)
                        else child(mm, mk, om, ok, side, m, c, d - 1, alpha, alpha + 1, 0, 0)
                        if (j > 0 && v > alpha && v < hi) v = child(mm, mk, om, ok, side, m, c, d - 1, alpha, hi, 0, 0)
                        if (v > 0 && v < MATE) v -= 40 * (played[after(mm, mk, om, ok, side, m, c)] ?: 0)
                        if (v > top) { top = v; topI = i }
                        if (v > alpha) alpha = v
                        if (alpha >= hi) break
                    }
                    if ((top <= lo || top >= hi) && window < INF) { window = INF; continue }
                    bestScore = top
                    bestI = topI
                    break
                }
                val at = list.indexOf(bestI)
                System.arraycopy(list, 0, list, 1, at)
                list[0] = bestI
                val spent = System.currentTimeMillis() - start
                if (n == 1 && d >= 8) break
                if (Math.abs(bestScore) > MATE && d > WIN - Math.abs(bestScore) + 2) break
                if (spent > budget * 6 / 10) break
            }
        } catch (e: Timeout) {
            // keep the result of the last completed depth
        }

        val key = after(mm, mk, om, ok, side, mv[0][bestI], cp[0][bestI])
        played[key] = (played[key] ?: 0) + 1
        lastRoot = line[0]
        lastKey = key
        val path = (0 until rootLen[bestI]).map { row(rootPath[bestI][it]) to col(rootPath[bestI][it]) }
        val caps = (0 until 32).filter { (cp[0][bestI] and (1 shl it)) != 0 }.map { row(it) to col(it) }
        return Move(path.first().first, path.first().second, path.last().first, path.last().second,
            caps, bestScore, path)
    }

    private fun after(mm: Int, mk: Int, om: Int, ok: Int, side: Int, m: Int, c: Int): Long {
        val fb = 1 shl (m and 31)
        val to = m shr 5
        val tb = 1 shl to
        val king = (mk and fb) != 0 || row(to) == (if (side == 0) 0 else 7)
        val nm = if (king) mm and fb.inv() else (mm and fb.inv()) or tb
        val nk = if (king) (mk and fb.inv()) or tb else mk
        return hash(om and c.inv(), ok and c.inv(), nm, nk, 1 - side)
    }
}
