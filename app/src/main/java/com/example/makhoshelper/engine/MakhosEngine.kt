package com.example.makhoshelper.engine

/**
 * Thai checkers engine.
 * Internally every position is seen from the side to move, which always moves UP.
 * After a move the board is rotated 180 degrees (square s -> 31 - s = Integer.reverse).
 */
object MakhosEngine {
    const val EMPTY = 0
    const val P_MAN = 1
    const val P_KING = 2
    const val O_MAN = -1
    const val O_KING = -2
    const val MAX_DEPTH = 60
    const val MATE = 29000

    data class Move(
        val fromRow: Int, val fromCol: Int, val toRow: Int, val toCol: Int,
        val captures: List<Pair<Int, Int>>, val score: Int, val path: List<Pair<Int, Int>>
    )

    fun toSquareNum(r: Int, c: Int): Int = r * 4 + c / 2 + 1

    private const val WIN = 30000
    private const val INF = 32000
    private const val MAXPLY = 128
    private const val MAXM = 128
    private const val NOMOVE = 255
    private const val TTN = 1 shl 20 // 1M entries, about 13 MB (fallback engine only)
    private const val EXACT = 1
    private const val LOWER = 2
    private const val UPPER = 3
    private const val PROMO_ROW = 0xF // squares 0..3

    /** Test hook: when > 0, fixed time per move in milliseconds. */
    @JvmField internal var fixedTimeMs = 0L

    private fun row(s: Int) = s / 4
    private fun col(s: Int) = (s % 4) * 2 + if ((s / 4) % 2 == 0) 1 else 0

    // NEXT[s * 4 + d], d: 0 up-left, 1 up-right, 2 down-left, 3 down-right
    private val NEXT = IntArray(128) { i ->
        val s = i / 4
        val d = i % 4
        val r = row(s) + if (d < 2) -1 else 1
        val c = col(s) + if (d % 2 == 0) -1 else 1
        if (r in 0..7 && c in 0..7) r * 4 + c / 2 else -1
    }

    // Squares an unopposed man can still reach on its way up
    private val CONE = IntArray(32).also { cone ->
        for (s in 0 until 32) {
            for (d in 0..1) {
                val n = NEXT[s * 4 + d]
                if (n >= 0) cone[s] = cone[s] or (1 shl n) or cone[n]
            }
        }
    }

    // Transposition table: two slots per bucket
    private val ttKey = LongArray(TTN)
    private val ttInfo = IntArray(TTN)
    private val ttAge = ByteArray(TTN)
    private var age = 0

    // Per-ply buffers, no allocation during search
    private val mv = IntArray(MAXPLY * MAXM)
    private val cp = IntArray(MAXPLY * MAXM)
    private val ord = IntArray(MAXPLY * MAXM)
    private val cnt = IntArray(MAXPLY)
    private val line = LongArray(MAXPLY)
    private val played = IntArray(MAXPLY)
    private val killers = IntArray(MAXPLY * 2)
    private val history = IntArray(1024)
    private val counter = IntArray(1024)

    private val rootPath = Array(MAXM) { IntArray(16) }
    private val rootLen = IntArray(MAXM)
    private val curPath = IntArray(16)

    // Real game positions since the last irreversible move
    private val histOwn = LongArray(128) // our turn
    private val histOpp = LongArray(128) // opponent's turn
    private var nOwn = 0
    private var nOpp = 0
    private var lastMen = 0L
    private var lastCount = 0
    private var lastSide = -1

    private var nodes = 0
    private var deadline = 0L
    private var rootDepth = 0
    private var rootAhead = false
    private var rootBehind = false
    private val cancelGen = java.util.concurrent.atomic.AtomicInteger(0)
    private var runningGen = 0

    fun cancel() {
        cancelGen.incrementAndGet()
    }

    private object Timeout : RuntimeException()

    private fun hash(mm: Int, mk: Int, om: Int, ok: Int): Long {
        val a = (mm.toLong() and 0xffffffffL) or (om.toLong() shl 32)
        val b = (mk.toLong() and 0xffffffffL) or (ok.toLong() shl 32)
        var h = a * -0x61c8864680b583ebL
        h = h xor (h ushr 31)
        h = (h + b) * -0x40a7b892e31b1a47L
        h = h xor (h ushr 29)
        h *= -0x6b2fb644ecceee15L
        return h xor (h ushr 32)
    }

    // ---------------- Move generation ----------------

    private fun add(ply: Int, from: Int, to: Int, cap: Int, len: Int) {
        val base = ply * MAXM
        val m = from or (to shl 5)
        val n = cnt[ply]
        if (cap != 0) {
            for (i in base until base + n) if (mv[i] == m && cp[i] == cap) return
        }
        if (n >= MAXM) return
        mv[base + n] = m
        cp[base + n] = cap
        cnt[ply] = n + 1
        if (ply == 0) {
            curPath.copyInto(rootPath[n])
            rootLen[n] = minOf(len, 16)
        }
    }

    // Thai Checkers rule: captured pieces are removed immediately during a multi-jump
    // (matches Freed V2 movegen_ref.c), so a king may pass through or land on vacated squares.
    private fun jumps(
        ply: Int, from: Int, s: Int, king: Boolean,
        opp: Int, occ: Int, cap: Int, len: Int
    ) {
        var found = false
        val last = if (king) 3 else 1
        for (d in 0..last) {
            var n = NEXT[s * 4 + d]
            if (king) while (n >= 0 && (occ and (1 shl n)) == 0) n = NEXT[n * 4 + d]
            if (n < 0 || (opp and (1 shl n)) == 0) continue
            val l = NEXT[n * 4 + d]
            if (l < 0 || (occ and (1 shl l)) != 0) continue
            found = true
            val bitN = 1 shl n
            val c = cap or bitN
            if (ply == 0 && len < 16) curPath[len] = l
            if (!king && l < 4) add(ply, from, l, c, len + 1) // promotion ends the move
            else jumps(ply, from, l, king, opp and bitN.inv(), occ and bitN.inv(), c, len + 1)
        }
        if (!found && cap != 0) add(ply, from, s, cap, len)
    }

    private fun generate(ply: Int, mm: Int, mk: Int, om: Int, ok: Int, capturesOnly: Boolean) {
        cnt[ply] = 0
        val occ = mm or mk or om or ok
        var b = mm or mk
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            if (ply == 0) curPath[0] = s
            jumps(ply, s, s, (mk and (1 shl s)) != 0, om or ok, occ and (1 shl s).inv(), 0, 1)
        }
        if (cnt[ply] > 0 || capturesOnly) return
        b = mm or mk
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val king = (mk and (1 shl s)) != 0
            val last = if (king) 3 else 1
            for (d in 0..last) {
                var n = NEXT[s * 4 + d]
                while (n >= 0 && (occ and (1 shl n)) == 0) {
                    if (ply == 0) {
                        curPath[0] = s
                        curPath[1] = n
                    }
                    add(ply, s, n, 0, 2)
                    n = if (king) NEXT[n * 4 + d] else -1
                }
            }
        }
    }

    private fun hasQuiet(mm: Int, mk: Int, occ: Int): Boolean {
        var b = mm or mk
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val last = if ((mk and (1 shl s)) != 0) 3 else 1
            for (d in 0..last) {
                val n = NEXT[s * 4 + d]
                if (n >= 0 && (occ and (1 shl n)) == 0) return true
            }
        }
        return false
    }

    // ---------------- Evaluation ----------------

    /** Score of one side whose men move up. */
    private fun sideScore(men: Int, kings: Int, eMen: Int, eKings: Int, total: Int): Int {
        val occ = men or kings or eMen or eKings
        val phase = minOf(total, 16) // 16 = opening, 2 = bare ending
        var score = 0
        var b = men
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val r = s ushr 2
            val c = col(s)
            val adv = 7 - r
            var v = 100 + adv * 3 + adv * adv * (18 - phase) / 8
            if (r == 7) v += phase + if (c == 2 || c == 4) 6 else 0 // back-rank guard
            if (c in 2..5 && r in 2..5) v += 8
            if (c == 0 || c == 7) v += 2
            val bl = NEXT[s * 4 + 2]
            val br = NEXT[s * 4 + 3]
            val friends = men or kings
            if (bl >= 0 && (friends and (1 shl bl)) != 0) v += 6 // connected formation
            if (br >= 0 && (friends and (1 shl br)) != 0) v += 6
            if (adv >= 3 && (CONE[s] and (eMen or eKings)) == 0) {
                v += if (eKings == 0) adv * 10 else adv * 3 // free runway
            }
            score += v
        }
        b = kings
        while (b != 0) {
            val s = Integer.numberOfTrailingZeros(b)
            b = b and (b - 1)
            val r = s ushr 2
            val c = col(s)
            var v = 310
            if (r + c == 7) v += 28 // main long diagonal
            var mob = 0
            for (d in 0..3) {
                var n = NEXT[s * 4 + d]
                while (n >= 0 && (occ and (1 shl n)) == 0) {
                    mob++
                    n = NEXT[n * 4 + d]
                }
            }
            v += mob * 3
            if (mob <= 2) v -= 20
            if (r == 0 || r == 7 || c == 0 || c == 7) v -= 6
            score += v
        }
        return score
    }

    /** Bonus for the stronger side: hunt the weak pieces and keep our own. */
    private fun chase(strong: Int, strongKings: Int, weak: Int): Int {
        var v = Integer.bitCount(strong) * 30 - Integer.bitCount(weak) * 10
        if (strongKings == 0) return v
        var w = weak
        while (w != 0) {
            val s = Integer.numberOfTrailingZeros(w)
            w = w and (w - 1)
            val r = s ushr 2
            val c = col(s)
            v += 5 * maxOf(Math.abs(2 * r - 7), Math.abs(2 * c - 7)) // push to the edge
            if (r + c == 7) v -= 20 // dislodge from the long diagonal
        }
        var k = strongKings
        while (k != 0) {
            val s = Integer.numberOfTrailingZeros(k)
            k = k and (k - 1)
            var near = 8
            var wt = weak
            while (wt != 0) {
                val t = Integer.numberOfTrailingZeros(wt)
                wt = wt and (wt - 1)
                val dist = maxOf(Math.abs((s ushr 2) - (t ushr 2)), Math.abs(col(s) - col(t)))
                if (dist < near) near = dist
            }
            v += (8 - near) * 6
        }
        return v
    }

    private fun material(mm: Int, mk: Int, om: Int, ok: Int): Int =
        100 * (Integer.bitCount(mm) - Integer.bitCount(om)) +
            320 * (Integer.bitCount(mk) - Integer.bitCount(ok))

    private fun evaluate(mm: Int, mk: Int, om: Int, ok: Int): Int {
        val total = Integer.bitCount(mm or mk or om or ok)
        val rom = Integer.reverse(om)
        val rok = Integer.reverse(ok)
        var score = sideScore(mm, mk, om, ok, total) -
            sideScore(rom, rok, Integer.reverse(mm), Integer.reverse(mk), total) + 4
        if (total <= 10) {
            val diff = material(mm, mk, om, ok)
            if (diff > 0) score += chase(mm or mk, mk, om or ok)
            else if (diff < 0) score -= chase(om or ok, ok, mm or mk)
        }
        return score
    }

    // ---------------- Search ----------------

    private fun order(ply: Int, hashIdx: Int, mm: Int, ok: Int, prev: Int) {
        val base = ply * MAXM
        val cm = counter[prev]
        for (i in 0 until cnt[ply]) {
            val m = mv[base + i]
            val c = cp[base + i]
            ord[base + i] = when {
                i == hashIdx -> 1 shl 30
                c != 0 -> (1 shl 27) + Integer.bitCount(c) * 1000 + Integer.bitCount(c and ok) * 2000
                (mm and (1 shl (m and 31))) != 0 && (m shr 5) < 4 -> 1 shl 26
                m == killers[ply * 2] -> 1 shl 25
                m == killers[ply * 2 + 1] -> 1 shl 24
                m == cm -> 1 shl 23
                else -> history[m]
            }
        }
    }
        /** Selection sort step: returns the original index of the next best move. */
    private fun pick(ply: Int): Int {
        val base = ply * MAXM
        var best = 0
        var bestV = Int.MIN_VALUE
        for (i in 0 until cnt[ply]) {
            if (ord[base + i] > bestV) {
                bestV = ord[base + i]
                best = i
            }
        }
        ord[base + best] = Int.MIN_VALUE
        return best
    }

    private fun child(
        mm: Int, mk: Int, om: Int, ok: Int, m: Int, c: Int,
        depth: Int, alpha: Int, beta: Int, ply: Int
    ): Int {
        val fb = 1 shl (m and 31)
        val to = m shr 5
        val tb = 1 shl to
        var nm = mm
        var nk = mk
        if ((mk and fb) != 0) {
            nk = (mk and fb.inv()) or tb
        } else {
            nm = mm and fb.inv()
            if ((tb and PROMO_ROW) != 0) nk = nk or tb else nm = nm or tb
        }
        played[ply] = m
        return -search(
            Integer.reverse(om and c.inv()), Integer.reverse(ok and c.inv()),
            Integer.reverse(nm), Integer.reverse(nk),
            depth, -beta, -alpha, ply + 1
        )
    }

    private fun drawScore(ply: Int): Int {
        val v = if (rootAhead) -200 else if (rootBehind) 60 else 0
        return if ((ply and 1) == 0) v else -v
    }

    private fun isRepeat(h: Long, ply: Int): Boolean {
        var i = ply - 2
        while (i >= 0) {
            if (line[i] == h) return true
            i -= 2
        }
        val even = (ply and 1) == 0
        val hist = if (even) histOwn else histOpp
        val n = if (even) nOwn else nOpp
        for (j in 0 until n) if (hist[j] == h) return true
        return false
    }

    private fun search(
        mm: Int, mk: Int, om: Int, ok: Int, depth: Int,
        alpha0: Int, beta0: Int, ply: Int
    ): Int {
        if ((++nodes and 2047) == 0 && (runningGen != cancelGen.get() || System.currentTimeMillis() > deadline)) throw Timeout
        if ((mm or mk) == 0) return -WIN + ply
        if (ply >= MAXPLY - 1) return evaluate(mm, mk, om, ok)

        val h = hash(mm, mk, om, ok)
        line[ply] = h
        if ((mk or ok) != 0 && isRepeat(h, ply)) return drawScore(ply)

        // Mate distance pruning
        var alpha = maxOf(alpha0, -WIN + ply)
        val beta = minOf(beta0, WIN - ply - 1)
        if (alpha >= beta) return alpha

        // Quiescence: captures are mandatory, so resolve them all
        if (depth <= 0) {
            generate(ply, mm, mk, om, ok, true)
            val n = cnt[ply]
            if (n == 0) {
                return if (hasQuiet(mm, mk, mm or mk or om or ok)) evaluate(mm, mk, om, ok)
                else -WIN + ply
            }
            var best = -INF
            val base = ply * MAXM
            for (i in 0 until n) {
                val v = child(mm, mk, om, ok, mv[base + i], cp[base + i], 0, alpha, beta, ply)
                if (v > best) best = v
                if (v > alpha) alpha = v
                if (alpha >= beta) break
            }
            return best
        }

        val bucket = (h ushr 40).toInt() and (TTN - 2)
        val slot = if (ttKey[bucket] == h) bucket else if (ttKey[bucket + 1] == h) bucket + 1 else -1
        var hashIdx = NOMOVE
        if (slot >= 0) {
            val info = ttInfo[slot]
            hashIdx = info and 255
            // Scores are only reused within one search (game history changes between turns)
            if (ttAge[slot] == age.toByte() && ((info shr 10) and 63) >= depth) {
                var s = info shr 16
                if (s > MATE) s -= ply else if (s < -MATE) s += ply
                val flag = (info shr 8) and 3
                if (flag == EXACT && beta - alpha == 1) return s
                if (flag == LOWER && s >= beta) return s
                if (flag == UPPER && s <= alpha) return s
            }
        }

        generate(ply, mm, mk, om, ok, false)
        val n = cnt[ply]
        if (n == 0) return -WIN + ply

        val base = ply * MAXM
        val prev = played[ply - 1]
        order(ply, hashIdx, mm, ok, prev)
        val total = Integer.bitCount(mm or mk or om or ok)
        val single = if (n == 1 && ply < rootDepth * 2) 1 else 0
        val alphaStart = alpha
        var best = -INF
        var bestI = NOMOVE
        for (j in 0 until n) {
            val i = pick(ply)
            val m = mv[base + i]
            val c = cp[base + i]
            val promo = (mm and (1 shl (m and 31))) != 0 && (m shr 5) < 4
            val ext = if (single == 1 || (promo && depth <= 4 && ply < rootDepth * 2)) 1 else 0
            val nd = depth - 1 + ext
            var v: Int
            if (j == 0) {
                v = child(mm, mk, om, ok, m, c, nd, alpha, beta, ply)
            } else {
                var red = 0
                if (depth >= 3 && j >= 3 && c == 0 && !promo && total > 6) {
                    red = if (j >= 9 && depth >= 7) 2 else 1
                }
                v = child(mm, mk, om, ok, m, c, nd - red, alpha, alpha + 1, ply)
                if (v > alpha && red > 0) v = child(mm, mk, om, ok, m, c, nd, alpha, alpha + 1, ply)
                if (v > alpha && v < beta) v = child(mm, mk, om, ok, m, c, nd, alpha, beta, ply)
            }
            if (v > best) {
                best = v
                bestI = i
            }
            if (v > alpha) alpha = v
            if (alpha >= beta) {
                if (c == 0) {
                    if (killers[ply * 2] != m) {
                        killers[ply * 2 + 1] = killers[ply * 2]
                        killers[ply * 2] = m
                    }
                    counter[prev] = m
                    history[m] += depth * depth
                    if (history[m] > (1 shl 20)) for (k in 0 until 1024) history[k] = history[k] shr 1
                }
                break
            }
        }

        // Depth-preferred first slot, always-replace second slot
        val w = when {
            slot >= 0 -> slot
            ttAge[bucket] != age.toByte() || depth >= ((ttInfo[bucket] shr 10) and 63) -> bucket
            else -> bucket + 1
        }
        var s = best
        if (s > MATE) s += ply else if (s < -MATE) s -= ply
        val flag = if (best <= alphaStart) UPPER else if (best >= beta) LOWER else EXACT
        ttKey[w] = h
        ttInfo[w] = (s shl 16) or (minOf(depth, 63) shl 10) or (flag shl 8) or bestI
        ttAge[w] = age.toByte()
        return best
    }

    // ---------------- Root ----------------

    private fun remember(hist: LongArray, n: Int, h: Long): Int {
        for (j in 0 until n) if (hist[j] == h) return n
        if (n < hist.size) {
            hist[n] = h
            return n + 1
        }
        System.arraycopy(hist, 1, hist, 0, n - 1)
        hist[n - 1] = h
        return n
    }

    fun findBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        depth: Int = MAX_DEPTH,
        moveTimeMs: Long = 1200L
    ): Move? {
        val gen = cancelGen.incrementAndGet()
        val snap = Array(8) { board[it].copyOf() }
        return synchronized(this) {
            runningGen = gen
            if (gen != cancelGen.get()) null
            else searchRoot(snap, isPlayerTurn, depth, moveTimeMs)
        }
    }

    private fun searchRoot(board: Array<IntArray>, isPlayerTurn: Boolean, depth: Int, moveTimeMs: Long): Move? {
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
        val mm = if (side == 0) pm else Integer.reverse(em)
        val mk = if (side == 0) pk else Integer.reverse(ek)
        val om = if (side == 0) em else Integer.reverse(pm)
        val ok = if (side == 0) ek else Integer.reverse(pk)
        generate(0, mm, mk, om, ok, false)
        val n = cnt[0]
        if (n == 0) return null

        // A man moved or a piece vanished: earlier positions can never come back
        val men = (pm.toLong() and 0xffffffffL) or (em.toLong() shl 32)
        val count = Integer.bitCount(pm or pk or em or ek)
        if (men != lastMen || count != lastCount || side != lastSide) {
            nOwn = 0
            nOpp = 0
        }
        lastMen = men
        lastCount = count
        lastSide = side

        val diff = material(mm, mk, om, ok)
        rootAhead = diff > 0
        rootBehind = diff < 0
        val rootHash = hash(mm, mk, om, ok)
        line[0] = rootHash

        val start = System.currentTimeMillis()
        val hard = if (fixedTimeMs > 0) fixedTimeMs else moveTimeMs.coerceAtLeast(100L)
        val soft = hard * 6 / 10
        deadline = start + hard
        nodes = 0
        age = (age + 1) and 127
        for (k in 0 until 1024) history[k] = history[k] shr 2
        killers.fill(0)

        val list = IntArray(n) { it }
        var bestI = 0
        var bestScore = 0
        var stable = 0
        try {
            for (d in 1..depth.coerceIn(1, MAX_DEPTH)) {
                rootDepth = d
                val prevBest = bestI
                val prevScore = bestScore
                var window = if (d >= 5) 30 else INF
                while (true) {
                    val lo = maxOf(-INF, prevScore - window)
                    val hi = minOf(INF, prevScore + window)
                    var alpha = lo
                    var top = -INF
                    for (j in 0 until n) {
                        val i = list[j]
                        val m = mv[i]
                        val c = cp[i]
                        var v: Int
                        if (j == 0) {
                            v = child(mm, mk, om, ok, m, c, d - 1, alpha, hi, 0)
                        } else {
                            v = child(mm, mk, om, ok, m, c, d - 1, alpha, alpha + 1, 0)
                            if (v > alpha) v = child(mm, mk, om, ok, m, c, d - 1, alpha, hi, 0)
                        }
                        if (v > top) top = v
                        if (v > alpha) {
                            alpha = v
                            // Safe to keep even if time runs out later in this depth
                            bestI = i
                            bestScore = v
                            val at = list.indexOf(i)
                            System.arraycopy(list, 0, list, 1, at)
                            list[0] = i
                        }
                        if (alpha >= hi) break
                    }
                    if ((top <= lo && lo > -INF) || (top >= hi && hi < INF)) {
                        window = if (window >= 500) INF else window * 4
                        continue
                    }
                    bestScore = top
                    break
                }
                stable = if (bestI == prevBest) stable + 1 else 0
                val spent = System.currentTimeMillis() - start
                if (n == 1 && d >= 8) break
                if (Math.abs(bestScore) > MATE && d > WIN - Math.abs(bestScore) + 4) break
                val unsettled = stable < 2 || bestScore < prevScore - 30
                if (spent > soft && !unsettled) break
                if (spent > hard * 85 / 100) break
            }
        } catch (e: Timeout) {
            // keep the best move found so far
        }

        if (runningGen != cancelGen.get()) return null

        // Record only the real observed root position (never a hypothetical move that wasn't played yet)
        val c = cp[bestI]
        if ((mk or ok) != 0) {
            nOwn = remember(histOwn, nOwn, rootHash)
        }

        fun real(s: Int): Pair<Int, Int> {
            val t = if (side == 0) s else 31 - s
            return row(t) to col(t)
        }
        val path = (0 until rootLen[bestI]).map { real(rootPath[bestI][it]) }
        val caps = (0 until 32).filter { (c and (1 shl it)) != 0 }.map { real(it) }
        return Move(
            path.first().first, path.first().second, path.last().first, path.last().second,
            caps, bestScore, path
        )
    }
}