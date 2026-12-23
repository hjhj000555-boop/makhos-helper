package com.example.makhoshelper.engine

import java.util.Random
import kotlin.math.abs

/**
 * เอนจินหมากฮอสไทย (Thai Checkers / Makhos) v4.0 — 32-Bit Bitboard Grandmaster
 * - กระดาน Bitboard 32-bit (pm, pk, om, ok) ไร้การจองหน่วยความจำอาเรย์ 2 มิติในโหนดค้นหา
 * - Zobrist Hash + Transposition Table 524,288 ช่อง (primitive arrays, zero GC lag)
 * - Iterative Deepening (max 24 ply) + Aspiration Window + PVS + LMR + Killer + History + Quiescence
 * - กติกาฮอสไทยแท้: เดินธรรมดาวิ่งยาวได้, กินแล้วลง 1 ช่องติดหลังตัวที่กิน
 */
object MakhosEngine {

    const val EMPTY = 0
    const val P_MAN = 1
    const val P_KING = 2
    const val O_MAN = -1
    const val O_KING = -2

    private const val INF = 1_000_000
    private const val WIN_SCORE = 100_000
    private const val MATE_THRESHOLD = 90_000
    private const val TIME_LIMIT_MS = 3200L
    private const val MAX_DEPTH = 24
    private const val MAX_PLY = 64

    // Transposition Table: 2^19 = 524,288 slots (~12 MB)
    private const val TT_SIZE = 1 shl 19
    private const val TT_MASK = TT_SIZE - 1
    private const val TT_EMPTY = 0
    private const val TT_EXACT = 1
    private const val TT_LOWER = 2
    private const val TT_UPPER = 3

    private val ttHash = LongArray(TT_SIZE)
    private val ttScore = IntArray(TT_SIZE)
    private val ttDepth = IntArray(TT_SIZE)
    private val ttFlag = IntArray(TT_SIZE)
    private val ttBestMove = IntArray(TT_SIZE) // (fromSq shl 5) or toSq

    // Killer moves & History heuristic
    private val killers = Array(MAX_PLY) { IntArray(2) }
    private val history = Array(2) { Array(32) { IntArray(32) } }

    // Precomputed diagonal neighbors: [dir 0..3][sq 0..31] (-1 if off-board)
    // dir 0=(-1,-1), 1=(-1,+1), 2=(+1,-1), 3=(+1,+1)
    private val NEXT = Array(4) { IntArray(32) { -1 } }
    private val ROW_OF = IntArray(32)
    private val COL_OF = IntArray(32)

    // Precomputed bitmasks for fast popcount evaluation
    private val MASK_CENTER: Int
    private val MASK_RIM: Int
    private val MASK_LONG_DIAG: Int
    private val MASK_P_BACK = (1 shl 28) or (1 shl 29) or (1 shl 30) or (1 shl 31)
    private val MASK_O_BACK = (1 shl 0) or (1 shl 1) or (1 shl 2) or (1 shl 3)
    private val MASK_P_PROMO2 = (1 shl 4) or (1 shl 5) or (1 shl 6) or (1 shl 7)
    private val MASK_O_PROMO2 = (1 shl 24) or (1 shl 25) or (1 shl 26) or (1 shl 27)
    private val MASK_INNER_BOX: Int

    // Zobrist keys: [sq 0..31][pieceIdx 0..3] (0=P_MAN,1=P_KING,2=O_MAN,3=O_KING)
    private val zobrist = Array(32) { LongArray(4) }
    private val zobristSide: Long

    init {
        val drs = intArrayOf(-1, -1, 1, 1)
        val dcs = intArrayOf(-1, 1, -1, 1)
        var center = 0
        var rim = 0
        var longDiag = 0
        var innerBox = 0

        for (sq in 0 until 32) {
            val r = sq ushr 2
            val k = sq and 3
            val c = if ((r and 1) == 0) (k shl 1) + 1 else (k shl 1)
            ROW_OF[sq] = r
            COL_OF[sq] = c

            val bit = 1 shl sq
            if (c in 2..5) center = center or bit
            if (c == 0 || c == 7) rim = rim or bit
            if (r + c == 7 || r == c) longDiag = longDiag or bit
            if (r in 2..5 && c in 2..5) innerBox = innerBox or bit

            for (d in 0..3) {
                val nr = r + drs[d]
                val nc = c + dcs[d]
                if (nr in 0..7 && nc in 0..7 && ((nr + nc) and 1) == 1) {
                    NEXT[d][sq] = (nr shl 2) or (nc ushr 1)
                }
            }
        }
        MASK_CENTER = center
        MASK_RIM = rim
        MASK_LONG_DIAG = longDiag
        MASK_INNER_BOX = innerBox

        val rng = Random(20261223L)
        for (sq in 0 until 32) {
            for (p in 0..3) {
                zobrist[sq][p] = rng.nextLong()
            }
        }
        zobristSide = rng.nextLong()
    }

    // Internal zero-allocation move buffer per ply
    private class MoveList {
        val from = IntArray(128)
        val to = IntArray(128)
        val cap = IntArray(128)
        val capCount = IntArray(128)
        var size = 0

        fun clear() { size = 0 }

        fun add(f: Int, t: Int, c: Int, cc: Int) {
            val i = size
            if (i < 128) {
                from[i] = f
                to[i] = t
                cap[i] = c
                capCount[i] = cc
                size = i + 1
            }
        }

        fun code(i: Int): Int = (from[i] shl 5) or to[i]
    }

    private val moveLists = Array(MAX_PLY + 8) { MoveList() }
    private val qMoveLists = Array(12) { MoveList() }
    private val scoreBuf = Array(MAX_PLY + 8) { IntArray(128) }
    private val pathHashes = LongArray(MAX_PLY + 16)

    @Volatile
    private var deadlineMs = 0L

    @Volatile
    private var timeUp = false

    private var nodes = 0L

    data class Move(
        val fromRow: Int,
        val fromCol: Int,
        val toRow: Int,
        val toCol: Int,
        val captures: List<Pair<Int, Int>> = emptyList(),
        val score: Int = 0,
        val path: List<Pair<Int, Int>> = listOf(fromRow to fromCol, toRow to toCol)
    ) {
        fun toSquareNotation(): String =
            path.joinToString(" -> ") { toSquareNum(it.first, it.second).toString() }
    }

    fun toSquareNum(row: Int, col: Int): Int = row * 4 + (col ushr 1) + 1

    private fun boardToBitboards(board: Array<IntArray>): IntArray {
        var pm = 0; var pk = 0; var om = 0; var ok = 0
        for (sq in 0 until 32) {
            val r = ROW_OF[sq]
            val c = COL_OF[sq]
            val bit = 1 shl sq
            when (board[r][c]) {
                P_MAN -> pm = pm or bit
                P_KING -> pk = pk or bit
                O_MAN -> om = om or bit
                O_KING -> ok = ok or bit
            }
        }
        return intArrayOf(pm, pk, om, ok)
    }

    private fun computeHash(pm: Int, pk: Int, om: Int, ok: Int, isPlayer: Boolean): Long {
        var h = if (isPlayer) zobristSide else 0L
        var x = pm
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            h = h xor zobrist[sq][0]
            x = x and (x - 1)
        }
        x = pk
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            h = h xor zobrist[sq][1]
            x = x and (x - 1)
        }
        x = om
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            h = h xor zobrist[sq][2]
            x = x and (x - 1)
        }
        x = ok
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            h = h xor zobrist[sq][3]
            x = x and (x - 1)
        }
        return h
    }

    private fun toTTScore(score: Int, ply: Int): Int = when {
        score > MATE_THRESHOLD -> score + ply
        score < -MATE_THRESHOLD -> score - ply
        else -> score
    }

    private fun fromTTScore(score: Int, ply: Int): Int = when {
        score > MATE_THRESHOLD -> score - ply
        score < -MATE_THRESHOLD -> score + ply
        else -> score
    }

    private fun clearSearchTables() {
        ttFlag.fill(TT_EMPTY)
        for (p in 0 until MAX_PLY) {
            killers[p][0] = 0
            killers[p][1] = 0
        }
        for (s in 0..1) {
            for (f in 0 until 32) {
                history[s][f].fill(0)
            }
        }
    }

    fun findBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        depth: Int = MAX_DEPTH
    ): Move? {
        val bb = boardToBitboards(board)
        val pm = bb[0]; val pk = bb[1]; val om = bb[2]; val ok = bb[3]

        val rootMoves = getLegalMovesInternalWithPath(pm, pk, om, ok, isPlayerTurn)
        if (rootMoves.isEmpty()) return null
        if (rootMoves.size == 1) return rootMoves[0].copy(score = evaluate(pm, pk, om, ok))

        clearSearchTables()
        deadlineMs = System.currentTimeMillis() + TIME_LIMIT_MS
        timeUp = false
        nodes = 0L

        val rootHash = computeHash(pm, pk, om, ok, isPlayerTurn)
        pathHashes[0] = rootHash

        var bestMove = rootMoves[0]
        var bestScore = if (isPlayerTurn) -INF else INF
        var ordered = rootMoves

        val maxD = depth.coerceIn(2, MAX_DEPTH)
        for (curDepth in 2..maxD) {
            if (System.currentTimeMillis() >= deadlineMs) break

            val scored = ArrayList<Pair<Move, Int>>(ordered.size)
            var alpha = -INF
            var beta = INF

            // Aspiration window for deeper iterations
            val useWindow = curDepth >= 5 && abs(bestScore) < MATE_THRESHOLD
            if (useWindow) {
                alpha = bestScore - 60
                beta = bestScore + 60
            }

            var retryFull = false
            var aborted = false
            var curBestMove = ordered[0]
            var curBestScore = if (isPlayerTurn) -INF else INF

            for (pass in 0..1) {
                scored.clear()
                curBestMove = ordered[0]
                curBestScore = if (isPlayerTurn) -INF else INF
                var a = alpha
                var b = beta

                for (i in ordered.indices) {
                    val mv = ordered[i]
                    val f = (mv.fromRow shl 2) or (mv.fromCol ushr 1)
                    val t = (mv.toRow shl 2) or (mv.toCol ushr 1)
                    var capMask = 0
                    for ((cr, cc) in mv.captures) {
                        capMask = capMask or (1 shl ((cr shl 2) or (cc ushr 1)))
                    }

                    val np = makeMove(pm, pk, om, ok, f, t, capMask, isPlayerTurn)
                    val nh = computeHash(np[0], np[1], np[2], np[3], !isPlayerTurn)
                    pathHashes[1] = nh

                    val score = if (isPlayerTurn) {
                        -negamax(np[0], np[1], np[2], np[3], nh, curDepth - 1, 1, -b, -a, false)
                    } else {
                        negamax(np[0], np[1], np[2], np[3], nh, curDepth - 1, 1, a, b, true)
                    }

                    if (timeUp) {
                        aborted = true
                        break
                    }

                    scored.add(mv to score)
                    if (isPlayerTurn) {
                        if (score > curBestScore) {
                            curBestScore = score
                            curBestMove = mv.copy(score = score)
                        }
                        if (score > a) a = score
                    } else {
                        if (score < curBestScore) {
                            curBestScore = score
                            curBestMove = mv.copy(score = score)
                        }
                        if (score < b) b = score
                    }
                }

                if (aborted) break
                if (useWindow && pass == 0 && (curBestScore <= alpha || curBestScore >= beta)) {
                    alpha = -INF
                    beta = INF
                    retryFull = true
                    continue
                }
                break
            }

            if (!aborted) {
                bestMove = curBestMove
                bestScore = curBestScore
                ordered = if (isPlayerTurn) {
                    scored.sortedByDescending { it.second }.map { it.first }
                } else {
                    scored.sortedBy { it.second }.map { it.first }
                }
                if (abs(bestScore) >= MATE_THRESHOLD) break
            } else {
                if (retryFull) break
            }
        }

        return bestMove.copy(score = bestScore)
    }

    /**
     * Negamax with PVS + LMR + Transposition Table + Killer + History
     * Returns score from the perspective of `isPlayer` (side to move).
     */
    private fun negamax(
        pm: Int,
        pk: Int,
        om: Int,
        ok: Int,
        hash: Long,
        depth: Int,
        ply: Int,
        alphaInit: Int,
        betaInit: Int,
        isPlayer: Boolean
    ): Int {
        nodes++
        if ((nodes and 2047L) == 0L && System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        // Repetition check (draw = 0)
        for (i in ply - 2 downTo 0 step 2) {
            if (pathHashes[i] == hash) return 0
        }

        var alpha = alphaInit
        var beta = betaInit
        val origAlpha = alpha

        // TT probe
        val ttIdx = hash.toInt() and TT_MASK
        var ttMoveCode = -1
        if (ttFlag[ttIdx] != TT_EMPTY && ttHash[ttIdx] == hash) {
            ttMoveCode = ttBestMove[ttIdx]
            if (ttDepth[ttIdx] >= depth) {
                val cached = fromTTScore(ttScore[ttIdx], ply)
                when (ttFlag[ttIdx]) {
                    TT_EXACT -> return cached
                    TT_LOWER -> if (cached >= beta) return cached
                    TT_UPPER -> if (cached <= alpha) return cached
                }
            }
        }

        if (ply >= MAX_PLY - 2) {
            val e = evaluate(pm, pk, om, ok)
            return if (isPlayer) e else -e
        }

        val list = moveLists[ply]
        val isCapture = generateMoves(pm, pk, om, ok, isPlayer, list, capturesOnly = false)
        if (list.size == 0) {
            return -WIN_SCORE + ply
        }

        if (depth <= 0) {
            return quiescence(pm, pk, om, ok, alpha, beta, isPlayer, 6)
        }

        // Score moves for ordering
        val scBuf = scoreBuf[ply]
        val sideIdx = if (isPlayer) 1 else 0
        val k0 = killers[ply][0]
        val k1 = killers[ply][1]
        for (i in 0 until list.size) {
            val code = list.code(i)
            scBuf[i] = when {
                code == ttMoveCode -> 10_000_000
                list.capCount[i] > 0 -> 5_000_000 + list.capCount[i] * 1000
                code == k0 && k0 != 0 -> 2_000_000
                code == k1 && k1 != 0 -> 1_900_000
                else -> history[sideIdx][list.from[i]][list.to[i]]
            }
        }

        var bestScore = -INF
        var bestMoveCode = list.code(0)

        for (idx in 0 until list.size) {
            // Selection sort next best move
            var bestI = idx
            var bestS = scBuf[idx]
            for (j in idx + 1 until list.size) {
                if (scBuf[j] > bestS) {
                    bestS = scBuf[j]
                    bestI = j
                }
            }
            if (bestI != idx) {
                val tf = list.from[idx]; list.from[idx] = list.from[bestI]; list.from[bestI] = tf
                val tt = list.to[idx]; list.to[idx] = list.to[bestI]; list.to[bestI] = tt
                val tc = list.cap[idx]; list.cap[idx] = list.cap[bestI]; list.cap[bestI] = tc
                val tcc = list.capCount[idx]; list.capCount[idx] = list.capCount[bestI]; list.capCount[bestI] = tcc
                val ts = scBuf[idx]; scBuf[idx] = scBuf[bestI]; scBuf[bestI] = ts
            }

            val f = list.from[idx]
            val t = list.to[idx]
            val cMask = list.cap[idx]
            val code = (f shl 5) or t

            var npm = pm; var npk = pk; var nom = om; var nok = ok
            val fb = 1 shl f
            val tb = 1 shl t
            if (isPlayer) {
                if ((npk and fb) != 0) {
                    npk = (npk xor fb) or tb
                } else {
                    npm = npm xor fb
                    if (t < 4) npk = npk or tb else npm = npm or tb
                }
                nom = nom and cMask.inv()
                nok = nok and cMask.inv()
            } else {
                if ((nok and fb) != 0) {
                    nok = (nok xor fb) or tb
                } else {
                    nom = nom xor fb
                    if (t >= 28) nok = nok or tb else nom = nom or tb
                }
                npm = npm and cMask.inv()
                npk = npk and cMask.inv()
            }

            val nh = computeHash(npm, npk, nom, nok, !isPlayer)
            pathHashes[ply + 1] = nh

            // LMR for quiet late moves
            var score: Int
            if (idx == 0) {
                score = -negamax(npm, npk, nom, nok, nh, depth - 1, ply + 1, -beta, -alpha, !isPlayer)
            } else {
                val reduce = if (!isCapture && depth >= 4 && idx >= 4) 1 else 0
                score = -negamax(npm, npk, nom, nok, nh, depth - 1 - reduce, ply + 1, -alpha - 1, -alpha, !isPlayer)
                if (!timeUp && score > alpha && (reduce > 0 || score < beta)) {
                    score = -negamax(npm, npk, nom, nok, nh, depth - 1, ply + 1, -beta, -alpha, !isPlayer)
                }
            }

            if (timeUp) return 0

            if (score > bestScore) {
                bestScore = score
                bestMoveCode = code
            }
            if (score > alpha) alpha = score
            if (alpha >= beta) {
                if (!isCapture) {
                    if (killers[ply][0] != code) {
                        killers[ply][1] = killers[ply][0]
                        killers[ply][0] = code
                    }
                    history[sideIdx][f][t] += depth * depth
                    if (history[sideIdx][f][t] > 1_000_000) {
                        history[sideIdx][f][t] = history[sideIdx][f][t] ushr 1
                    }
                }
                break
            }
        }

        // TT store
        val flag = when {
            bestScore <= origAlpha -> TT_UPPER
            bestScore >= beta -> TT_LOWER
            else -> TT_EXACT
        }
        ttHash[ttIdx] = hash
        ttScore[ttIdx] = toTTScore(bestScore, ply)
        ttDepth[ttIdx] = depth
        ttFlag[ttIdx] = flag
        ttBestMove[ttIdx] = bestMoveCode

        return bestScore
    }

    private fun quiescence(
        pm: Int,
        pk: Int,
        om: Int,
        ok: Int,
        alphaInit: Int,
        betaInit: Int,
        isPlayer: Boolean,
        qDepth: Int
    ): Int {
        nodes++
        if ((nodes and 2047L) == 0L && System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        val standPat = if (isPlayer) evaluate(pm, pk, om, ok) else -evaluate(pm, pk, om, ok)
        if (qDepth <= 0) return standPat

        val list = qMoveLists[qDepth]
        generateMoves(pm, pk, om, ok, isPlayer, list, capturesOnly = true)
        if (list.size == 0) return standPat

        var alpha = alphaInit
        var beta = betaInit
        var best = -INF

        for (i in 0 until list.size) {
            val f = list.from[i]
            val t = list.to[i]
            val cMask = list.cap[i]
            val fb = 1 shl f
            val tb = 1 shl t
            var npm = pm; var npk = pk; var nom = om; var nok = ok
            if (isPlayer) {
                if ((npk and fb) != 0) npk = (npk xor fb) or tb
                else {
                    npm = npm xor fb
                    if (t < 4) npk = npk or tb else npm = npm or tb
                }
                nom = nom and cMask.inv()
                nok = nok and cMask.inv()
            } else {
                if ((nok and fb) != 0) nok = (nok xor fb) or tb
                else {
                    nom = nom xor fb
                    if (t >= 28) nok = nok or tb else nom = nom or tb
                }
                npm = npm and cMask.inv()
                npk = npk and cMask.inv()
            }

            val score = -quiescence(npm, npk, nom, nok, -beta, -alpha, !isPlayer, qDepth - 1)
            if (timeUp) return 0
            if (score > best) best = score
            if (score > alpha) alpha = score
            if (alpha >= beta) break
        }
        return best
    }

    /** Grandmaster Thai Checkers Evaluation (from Player's perspective) */
    private fun evaluate(pm: Int, pk: Int, om: Int, ok: Int): Int {
        val pMen = Integer.bitCount(pm)
        val pKings = Integer.bitCount(pk)
                val oMen = Integer.bitCount(om)
        val oKings = Integer.bitCount(ok)

        var score = (pMen - oMen) * 100 + (pKings - oKings) * 370

        score += (Integer.bitCount(pm and MASK_P_BACK) - Integer.bitCount(om and MASK_O_BACK)) * 16
        score += (Integer.bitCount(pm and MASK_P_PROMO2) - Integer.bitCount(om and MASK_O_PROMO2)) * 26
        score += (Integer.bitCount(pm and MASK_CENTER) - Integer.bitCount(om and MASK_CENTER)) * 6
        score += (Integer.bitCount(pm and MASK_RIM) - Integer.bitCount(om and MASK_RIM)) * 3

        score += (Integer.bitCount(pk and MASK_INNER_BOX) - Integer.bitCount(ok and MASK_INNER_BOX)) * 16
        score += (Integer.bitCount(pk and MASK_LONG_DIAG) - Integer.bitCount(ok and MASK_LONG_DIAG)) * 14

        var x = pm
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            score += (7 - ROW_OF[sq]) * 7
            x = x and (x - 1)
        }
        x = om
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            score -= ROW_OF[sq] * 7
            x = x and (x - 1)
        }

        val occ = pm or pk or om or ok
        var mobDiff = 0
        x = pk
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            mobDiff += kingMob(sq, occ)
            x = x and (x - 1)
        }
        x = ok
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            mobDiff -= kingMob(sq, occ)
            x = x and (x - 1)
        }
        score += mobDiff * 4

        val pTotal = pMen + pKings
        val oTotal = oMen + oKings
        if (pTotal + oTotal <= 8) {
            score += (pTotal - oTotal) * 32
        }
        return score
    }

    private fun kingMob(sq: Int, occ: Int): Int {
        var m = 0
        for (d in 0..3) {
            var n = NEXT[d][sq]
            while (n != -1 && ((occ ushr n) and 1) == 0) {
                m++
                n = NEXT[d][n]
            }
        }
        return m
    }

    private fun generateMoves(
        pm: Int,
        pk: Int,
        om: Int,
        ok: Int,
        isPlayer: Boolean,
        out: MoveList,
        capturesOnly: Boolean
    ): Boolean {
        out.clear()
        val occ = pm or pk or om or ok
        val myM = if (isPlayer) pm else om
        val myK = if (isPlayer) pk else ok
        val enemy = if (isPlayer) (om or ok) else (pm or pk)

        var x = myK
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            val lsb = 1 shl sq
            genKingCaps(sq, sq, 0, 0, occ xor lsb, enemy, out)
            x = x and (x - 1)
        }
        x = myM
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            val lsb = 1 shl sq
            genManCaps(sq, sq, 0, 0, isPlayer, occ xor lsb, enemy, out)
            x = x and (x - 1)
        }

        if (out.size > 0) return true
        if (capturesOnly) return false

        x = myK
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            for (d in 0..3) {
                var n = NEXT[d][sq]
                while (n != -1 && ((occ ushr n) and 1) == 0) {
                    out.add(sq, n, 0, 0)
                    n = NEXT[d][n]
                }
            }
            x = x and (x - 1)
        }
        val d0 = if (isPlayer) 0 else 2
        val d1 = if (isPlayer) 1 else 3
        x = myM
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            var n = NEXT[d0][sq]
            if (n != -1 && ((occ ushr n) and 1) == 0) out.add(sq, n, 0, 0)
            n = NEXT[d1][sq]
            if (n != -1 && ((occ ushr n) and 1) == 0) out.add(sq, n, 0, 0)
            x = x and (x - 1)
        }
        return false
    }

    private fun genKingCaps(
        start: Int,
        cur: Int,
        capMask: Int,
        capCount: Int,
        occNoCur: Int,
        enemy: Int,
        out: MoveList
    ) {
        var found = false
        for (d in 0..3) {
            var n = NEXT[d][cur]
            while (n != -1 && ((occNoCur ushr n) and 1) == 0) {
                n = NEXT[d][n]
            }
            if (n != -1 && ((enemy ushr n) and 1) != 0 && ((capMask ushr n) and 1) == 0) {
                val land = NEXT[d][n]
                if (land != -1 && ((occNoCur ushr land) and 1) == 0) {
                    found = true
                    val nb = 1 shl n
                    genKingCaps(start, land, capMask or nb, capCount + 1, occNoCur xor nb, enemy, out)
                }
            }
        }
        if (!found && capMask != 0) {
            out.add(start, cur, capMask, capCount)
        }
    }

    private fun genManCaps(
        start: Int,
        cur: Int,
        capMask: Int,
        capCount: Int,
        isPlayer: Boolean,
        occNoCur: Int,
        enemy: Int,
        out: MoveList
    ) {
        val d0 = if (isPlayer) 0 else 2
        val d1 = if (isPlayer) 1 else 3
        var found = false

        var mid = NEXT[d0][cur]
        if (mid != -1 && ((enemy ushr mid) and 1) != 0 && ((capMask ushr mid) and 1) == 0) {
            val land = NEXT[d0][mid]
            if (land != -1 && ((occNoCur ushr land) and 1) == 0) {
                found = true
                val mb = 1 shl mid
                val prom = (isPlayer && land < 4) || (!isPlayer && land >= 28)
                if (prom) out.add(start, land, capMask or mb, capCount + 1)
                else genManCaps(start, land, capMask or mb, capCount + 1, isPlayer, occNoCur xor mb, enemy, out)
            }
        }

        mid = NEXT[d1][cur]
        if (mid != -1 && ((enemy ushr mid) and 1) != 0 && ((capMask ushr mid) and 1) == 0) {
            val land = NEXT[d1][mid]
            if (land != -1 && ((occNoCur ushr land) and 1) == 0) {
                found = true
                val mb = 1 shl mid
                val prom = (isPlayer && land < 4) || (!isPlayer && land >= 28)
                if (prom) out.add(start, land, capMask or mb, capCount + 1)
                else genManCaps(start, land, capMask or mb, capCount + 1, isPlayer, occNoCur xor mb, enemy, out)
            }
        }

        if (!found && capMask != 0) {
            out.add(start, cur, capMask, capCount)
        }
    }

    private fun makeMove(pm: Int, pk: Int, om: Int, ok: Int, f: Int, t: Int, capMask: Int, isPlayer: Boolean): IntArray {
        var npm = pm; var npk = pk; var nom = om; var nok = ok
        val fb = 1 shl f; val tb = 1 shl t
        if (isPlayer) {
            if ((npk and fb) != 0) npk = (npk xor fb) or tb
            else {
                npm = npm xor fb
                if (t < 4) npk = npk or tb else npm = npm or tb
            }
            nom = nom and capMask.inv()
            nok = nok and capMask.inv()
        } else {
            if ((nok and fb) != 0) nok = (nok xor fb) or tb
            else {
                nom = nom xor fb
                if (t >= 28) nok = nok or tb else nom = nom or tb
            }
            npm = npm and capMask.inv()
            npk = npk and capMask.inv()
        }
        return intArrayOf(npm, npk, nom, nok)
    }

    private fun getLegalMovesInternalWithPath(
        pm: Int, pk: Int, om: Int, ok: Int, isPlayer: Boolean
    ): List<Move> {
        val occ = pm or pk or om or ok
        val myM = if (isPlayer) pm else om
        val myK = if (isPlayer) pk else ok
        val enemy = if (isPlayer) (om or ok) else (pm or pk)
        val caps = mutableListOf<Move>()

        fun recKing(start: Int, cur: Int, capMask: Int, occNoCur: Int, path: List<Pair<Int, Int>>, eaten: List<Pair<Int, Int>>) {
            var found = false
            for (d in 0..3) {
                var n = NEXT[d][cur]
                while (n != -1 && ((occNoCur ushr n) and 1) == 0) n = NEXT[d][n]
                if (n != -1 && ((enemy ushr n) and 1) != 0 && ((capMask ushr n) and 1) == 0) {
                    val land = NEXT[d][n]
                    if (land != -1 && ((occNoCur ushr land) and 1) == 0) {
                        found = true
                        val nb = 1 shl n
                        recKing(
                            start, land, capMask or nb, occNoCur xor nb,
                            path + (ROW_OF[land] to COL_OF[land]),
                            eaten + (ROW_OF[n] to COL_OF[n])
                        )
                    }
                }
            }
            if (!found && capMask != 0) {
                caps.add(Move(ROW_OF[start], COL_OF[start], ROW_OF[cur], COL_OF[cur], eaten, 0, path))
            }
        }

        fun recMan(start: Int, cur: Int, capMask: Int, occNoCur: Int, path: List<Pair<Int, Int>>, eaten: List<Pair<Int, Int>>) {
            val d0 = if (isPlayer) 0 else 2
            val d1 = if (isPlayer) 1 else 3
            var found = false
            for (d in intArrayOf(d0, d1)) {
                val mid = NEXT[d][cur]
                if (mid != -1 && ((enemy ushr mid) and 1) != 0 && ((capMask ushr mid) and 1) == 0) {
                    val land = NEXT[d][mid]
                    if (land != -1 && ((occNoCur ushr land) and 1) == 0) {
                        found = true
                        val mb = 1 shl mid
                        val np = path + (ROW_OF[land] to COL_OF[land])
                        val ne = eaten + (ROW_OF[mid] to COL_OF[mid])
                        val prom = (isPlayer && land < 4) || (!isPlayer && land >= 28)
                        if (prom) {
                            caps.add(Move(ROW_OF[start], COL_OF[start], ROW_OF[land], COL_OF[land], ne, 0, np))
                        } else {
                            recMan(start, land, capMask or mb, occNoCur xor mb, np, ne)
                        }
                    }
                }
            }
            if (!found && capMask != 0) {
                caps.add(Move(ROW_OF[start], COL_OF[start], ROW_OF[cur], COL_OF[cur], eaten, 0, path))
            }
        }

        var x = myK
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            recKing(sq, sq, 0, occ xor (1 shl sq), listOf(ROW_OF[sq] to COL_OF[sq]), emptyList())
            x = x and (x - 1)
        }
        x = myM
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            recMan(sq, sq, 0, occ xor (1 shl sq), listOf(ROW_OF[sq] to COL_OF[sq]), emptyList())
            x = x and (x - 1)
        }

        if (caps.isNotEmpty()) return caps.sortedByDescending { it.captures.size }

        val norms = mutableListOf<Move>()
        x = myK
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            for (d in 0..3) {
                var n = NEXT[d][sq]
                while (n != -1 && ((occ ushr n) and 1) == 0) {
                    norms.add(Move(ROW_OF[sq], COL_OF[sq], ROW_OF[n], COL_OF[n], emptyList(), 0, listOf(ROW_OF[sq] to COL_OF[sq], ROW_OF[n] to COL_OF[n])))
                    n = NEXT[d][n]
                }
            }
            x = x and (x - 1)
        }
        val d0 = if (isPlayer) 0 else 2
        val d1 = if (isPlayer) 1 else 3
        x = myM
        while (x != 0) {
            val sq = Integer.numberOfTrailingZeros(x)
            for (d in intArrayOf(d0, d1)) {
                val n = NEXT[d][sq]
                if (n != -1 && ((occ ushr n) and 1) == 0) {
                    norms.add(Move(ROW_OF[sq], COL_OF[sq], ROW_OF[n], COL_OF[n], emptyList(), 0, listOf(ROW_OF[sq] to COL_OF[sq], ROW_OF[n] to COL_OF[n])))
                }
            }
            x = x and (x - 1)
        }
        return norms
    }

    fun getLegalMoves(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val bb = boardToBitboards(board)
        return getLegalMovesInternalWithPath(bb[0], bb[1], bb[2], bb[3], isPlayer)
    }
}
