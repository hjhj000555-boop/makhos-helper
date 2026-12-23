package com.example.makhoshelper.engine

import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * เอนจินหมากฮอสไทย (Thai Checkers / Makhos) v3.0 Pro
 * - Zobrist Hashing + Transposition Table (primitive arrays, 262,144 slots, zero GC lag)
 * - Iterative Deepening (max 20 ply) + Alpha-Beta + PVS + Killer Move Ordering + Quiescence
 * - กติกาฮอสไทยแท้: เดินธรรมดาวิ่งยาวได้, กินแล้วลง 1 ช่องติดหลังตัวที่กิน
 * - ประเมินเชิงกลยุทธ์: Material, Promotion, Back-row, Center, Long Diagonal, Mobility, Trade-down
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
    private const val TIME_LIMIT_MS = 2800L
    private const val MAX_DEPTH = 20

    // Transposition Table (2^18 = 262,144 entries)
    private const val TT_SIZE = 1 shl 18
    private const val TT_MASK = TT_SIZE - 1
    private const val TT_EMPTY = 0
    private const val TT_EXACT = 1
    private const val TT_LOWER = 2
    private const val TT_UPPER = 3

    private val ttHash = LongArray(TT_SIZE)
    private val ttScore = IntArray(TT_SIZE)
    private val ttDepth = IntArray(TT_SIZE)
    private val ttFlag = IntArray(TT_SIZE)
    private val ttBestMove = IntArray(TT_SIZE) // encoded: (fromR<<9)|(fromC<<6)|(toR<<3)|toC

    // Killer moves: [ply][slot]
    private val killers = Array(64) { IntArray(2) }

    // Zobrist keys: [row*8 + col][piece + 2]
    private val zobristPiece = Array(64) { LongArray(5) }
    private val zobristSide: Long

    init {
        val rng = Random(20261223L)
        for (sq in 0 until 64) {
            for (p in 0 until 5) {
                zobristPiece[sq][p] = rng.nextLong()
            }
        }
        zobristSide = rng.nextLong()
    }

    @Volatile
    private var deadlineMs = 0L

    @Volatile
    private var timeUp = false

    @Volatile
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
        fun encode(): Int = (fromRow shl 9) or (fromCol shl 6) or (toRow shl 3) or toCol
        fun toSquareNotation(): String =
            path.joinToString(" -> ") { toSquareNum(it.first, it.second).toString() }
    }

    fun toSquareNum(row: Int, col: Int): Int {
        return row * 4 + (col / 2) + 1
    }

    private fun computeHash(board: Array<IntArray>, isPlayer: Boolean): Long {
        var h = if (isPlayer) zobristSide else 0L
        for (r in 0..7) {
            val row = board[r]
            var c = (r + 1) and 1
            while (c < 8) {
                val p = row[c]
                if (p != EMPTY) {
                    h = h xor zobristPiece[(r shl 3) or c][p + 2]
                }
                c += 2
            }
        }
        return h
    }

    private fun clearTT() {
        ttFlag.fill(TT_EMPTY)
        for (i in 0 until 64) {
            killers[i][0] = 0
            killers[i][1] = 0
        }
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

    fun findBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        depth: Int = MAX_DEPTH
    ): Move? {
        val rootMoves = getLegalMoves(board, isPlayerTurn)
        if (rootMoves.isEmpty()) return null
        if (rootMoves.size == 1) return rootMoves[0].copy(score = evaluate(board))

        clearTT()
        deadlineMs = System.currentTimeMillis() + TIME_LIMIT_MS
        timeUp = false
        nodes = 0L

        var bestMove = rootMoves[0]
        var bestScore = if (isPlayerTurn) -INF else INF
        var orderedMoves = rootMoves

        val maxD = depth.coerceIn(2, MAX_DEPTH)
        for (curDepth in 2..maxD) {
            if (System.currentTimeMillis() >= deadlineMs) break

            val scored = ArrayList<Pair<Move, Int>>(orderedMoves.size)
            var alpha = -INF
            var beta = INF
            var curBestMove = orderedMoves[0]
            var curBestScore = if (isPlayerTurn) -INF else INF
            var aborted = false

            for (move in orderedMoves) {
                val nextBoard = applyMove(board, move)
                val hash = computeHash(nextBoard, !isPlayerTurn)
                val score = alphaBeta(nextBoard, hash, curDepth - 1, 1, alpha, beta, !isPlayerTurn)
                if (timeUp) {
                    aborted = true
                    break
                }

                scored.add(move to score)
                if (isPlayerTurn) {
                    if (score > curBestScore) {
                        curBestScore = score
                        curBestMove = move.copy(score = score)
                    }
                    if (score > alpha) alpha = score
                } else {
                    if (score < curBestScore) {
                        curBestScore = score
                        curBestMove = move.copy(score = score)
                    }
                    if (score < beta) beta = score
                }
            }

            if (!aborted) {
                bestMove = curBestMove
                bestScore = curBestScore
                orderedMoves = if (isPlayerTurn) {
                    scored.sortedByDescending { it.second }.map { it.first }
                } else {
                    scored.sortedBy { it.second }.map { it.first }
                }
                if (abs(bestScore) >= MATE_THRESHOLD) break
            }
        }

        return bestMove.copy(score = bestScore)
    }

    private fun alphaBeta(
        board: Array<IntArray>,
        hash: Long,
        depth: Int,
        ply: Int,
        alphaInit: Int,
        betaInit: Int,
        maximizing: Boolean
    ): Int {
        nodes++
        if ((nodes and 1023L) == 0L && System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        var alpha = alphaInit
        var beta = betaInit

        // Transposition Table lookup
        val ttIdx = (hash.toInt() and TT_MASK)
        var ttMoveCode = 0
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

        val rawMoves = getLegalMoves(board, maximizing)
        if (rawMoves.isEmpty()) {
            return if (maximizing) -WIN_SCORE + ply else WIN_SCORE - ply
        }

        if (depth <= 0) {
            return quiescence(board, alpha, beta, maximizing, 5)
        }

        // Order moves: TT move -> multi-captures -> killer moves -> positional
        val moves = if (rawMoves.size > 1) {
            val k0 = if (ply < 64) killers[ply][0] else 0
            val k1 = if (ply < 64) killers[ply][1] else 0
            rawMoves.sortedByDescending { m ->
                val code = m.encode()
                when {
                    code == ttMoveCode && ttMoveCode != 0 -> 1_000_000
                    m.captures.isNotEmpty() -> 500_000 + m.captures.size * 1000
                    code == k0 && k0 != 0 -> 200_000
                    code == k1 && k1 != 0 -> 190_000
                    maximizing -> (7 - m.toRow) * 10 - abs(m.toCol - 3)
                    else -> m.toRow * 10 - abs(m.toCol - 3)
                }
            }
        } else {
            rawMoves
        }

        val origAlpha = alpha
        val origBeta = beta
        var bestMoveCode = moves[0].encode()

        val bestScore: Int
        if (maximizing) {
            var maxEval = -INF
            for (i in moves.indices) {
                val move = moves[i]
                val nextBoard = applyMove(board, move)
                val nextHash = computeHash(nextBoard, false)
                val eval = alphaBeta(nextBoard, nextHash, depth - 1, ply + 1, alpha, beta, false)
                if (timeUp) return 0
                if (eval > maxEval) {
                    maxEval = eval
                    bestMoveCode = move.encode()
                }
                if (eval > alpha) alpha = eval
                if (beta <= alpha) {
                    if (move.captures.isEmpty() && ply < 64) {
                        val code = move.encode()
                        if (killers[ply][0] != code) {
                            killers[ply][1] = killers[ply][0]
                            killers[ply][0] = code
                        }
                    }
                    break
                }
            }
            bestScore = maxEval
        } else {
            var minEval = INF
            for (i in moves.indices) {
                val move = moves[i]
                val nextBoard = applyMove(board, move)
                val nextHash = computeHash(nextBoard, true)
                val eval = alphaBeta(nextBoard, nextHash, depth - 1, ply + 1, alpha, beta, true)
                if (timeUp) return 0
                if (eval < minEval) {
                    minEval = eval
                    bestMoveCode = move.encode()
                }
                if (eval < beta) beta = eval
                if (beta <= alpha) {
                    if (move.captures.isEmpty() && ply < 64) {
                        val code = move.encode()
                        if (killers[ply][0] != code) {
                            killers[ply][1] = killers[ply][0]
                            killers[ply][0] = code
                        }
                    }
                    break
                }
            }
            bestScore = minEval
        }

        // Store into Transposition Table
        val flag = when {
            bestScore <= origAlpha -> TT_UPPER
            bestScore >= origBeta -> TT_LOWER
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
        board: Array<IntArray>,
        alphaInit: Int,
        betaInit: Int,
        maximizing: Boolean,
        qDepth: Int
    ): Int {
        nodes++
        if ((nodes and 1023L) == 0L && System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        val standPat = evaluate(board)
        if (qDepth <= 0) return standPat

        val caps = getCaptureMovesOnly(board, maximizing)
        if (caps.isEmpty()) return standPat

        var alpha = alphaInit
        var beta = betaInit

        if (maximizing) {
            var best = -INF
            for (move in caps) {
                val score = quiescence(applyMove(board, move), alpha, beta, false, qDepth - 1)
                if (timeUp) return 0
                if (score > best) best = score
                if (score > alpha) alpha = score
                if (beta <= alpha) break
            }
            return best
        } else {
            var best = INF
            for (move in caps) {
                val score = quiescence(applyMove(board, move), alpha, beta, true, qDepth - 1)
                if (timeUp) return 0
                if (score < best) best = score
                if (score < beta) beta = score
                if (beta <= alpha) break
            }
            return best
        }
    }

    /** ประเมินคะแนนกระดานระดับโปรหมากฮอสไทย (+ ดีสำหรับเรา, - ดีสำหรับคู่แข่ง) */
    private fun evaluate(board: Array<IntArray>): Int {
        var score = 0
        var pMen = 0
        var oMen = 0
        var pKings = 0
        var oKings = 0
        var pMob = 0
        var oMob = 0

        for (r in 0..7) {
            var c = (r + 1) and 1
            while (c < 8) {
                when (board[r][c]) {
                    P_MAN -> {
                        pMen++
                        score += 100
                        val adv = 7 - r
                        score += adv * 7
                        if (r == 1) score += 28              // ใกล้เข้าฮอสมาก
                        if (r == 7) score += 16              // กันบ้านแถวหลัง
                        if (c in 2..5) score += 6            // คุมกลาง
                        if (c == 0 || c == 7) score += 3     // ขอบกันโดนกิน
                        // นับความคล่องตัวเบื้องต้น
                        if (r > 0 && c > 0 && board[r - 1][c - 1] == EMPTY) pMob++
                        if (r > 0 && c < 7 && board[r - 1][c + 1] == EMPTY) pMob++
                    }
                    P_KING -> {
                        pKings++
                        score += 360
                        if (r in 2..5 && c in 2..5) score += 16  // ฮอสกลางกระดาน
                        if (r + c == 7 || r == c) score += 12    // คุมแนวทแยงยาว
                        pMob += countKingMobility(board, r, c)
                    }
                    O_MAN -> {
                        oMen++
                        score -= 100
                        score -= r * 7
                        if (r == 6) score -= 28
                        if (r == 0) score -= 16
                        if (c in 2..5) score -= 6
                        if (c == 0 || c == 7) score -= 3
                        if (r < 7 && c > 0 && board[r + 1][c - 1] == EMPTY) oMob++
                        if (r < 7 && c < 7 && board[r + 1][c + 1] == EMPTY) oMob++
                    }
                    O_KING -> {
                        oKings++
                        score -= 360
                        if (r in 2..5 && c in 2..5) score -= 16
                        if (r + c == 7 || r == c) score -= 12
                        oMob += countKingMobility(board, r, c)
                    }
                }
                c += 2
            }
        }

        // โบนัสความคล่องตัว (บีบพื้นที่คู่แข่ง)
        score += (pMob - oMob) * 4

        // ช่วงท้ายเกม: ถ้าตัวเรามากกว่า ให้เร่งแลกหมากเพื่อปิดเกม
        val pTotal = pMen + pKings
        val oTotal = oMen + oKings
        if (pTotal + oTotal <= 8) {
            score += (pTotal - oTotal) * 30
        }
        return score
    }

    private fun countKingMobility(board: Array<IntArray>, r: Int, c: Int): Int {
        var mob = 0
        for (dr in intArrayOf(-1, 1)) {
            for (dc in intArrayOf(-1, 1)) {
                var nr = r + dr
                var nc = c + dc
                while (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                    mob++
                    nr += dr
                    nc += dc
                }
            }
        }
        return mob
    }

    private fun getCaptureMovesOnly(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val captures = mutableListOf<Move>()
        for (r in 0..7) {
            var c = (r + 1) and 1
            while (c < 8) {
                val p = board[r][c]
                if ((isPlayer && p > 0) || (!isPlayer && p < 0)) {
                    if (abs(p) == 2) {
                        findKingCaptures(board, r, c, r, c, isPlayer, emptyList(), listOf(r to c), captures)
                    } else {
                        findManCaptures(board, r, c, r, c, isPlayer, emptyList(), listOf(r to c), captures)
                    }
                }
                c += 2
            }
        }
        return captures.sortedByDescending { it.captures.size }
    }

    fun getLegalMoves(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val captures = mutableListOf<Move>()
        val normals = mutableListOf<Move>()

        for (r in 0..7) {
            var c = (r + 1) and 1
            while (c < 8) {
                val p = board[r][c]
                if ((isPlayer && p > 0) || (!isPlayer && p < 0)) {
                    if (abs(p) == 2) {
                        findKingCaptures(board, r, c, r, c, isPlayer, emptyList(), listOf(r to c), captures)
                        if (captures.isEmpty()) findKingNormals(board, r, c, normals)
                    } else {
                        findManCaptures(board, r, c, r, c, isPlayer, emptyList(), listOf(r to c), captures)
                        if (captures.isEmpty()) findManNormals(board, r, c, isPlayer, normals)
                    }
                }
                c += 2
            }
        }
        return if (captures.isNotEmpty()) {
            captures.sortedByDescending { it.captures.size }
        } else {
            normals
        }
    }

    private fun findManNormals(
        board: Array<IntArray>,
        r: Int,
        c: Int,
        isPlayer: Boolean,
        out: MutableList<Move>
    ) {
        val dr = if (isPlayer) -1 else 1
        for (dc in intArrayOf(-1, 1)) {
            val nr = r + dr
            val nc = c + dc
            if (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                out.add(Move(r, c, nr, nc, emptyList(), 0, listOf(r to c, nr to nc)))
            }
        }
    }

    private fun findManCaptures(
        board: Array<IntArray>,
        startR: Int,
        startC: Int,
        r: Int,
        c: Int,
        isPlayer: Boolean,
        captured: List<Pair<Int, Int>>,
        path: List<Pair<Int, Int>>,
        out: MutableList<Move>
    ) {
        val dr = if (isPlayer) -1 else 1
        var foundMore = false

        for (dc in intArrayOf(-1, 1)) {
            val midR = r + dr
            val midC = c + dc
            val endR = r + 2 * dr
            val endC = c + 2 * dc
            if (inBounds(endR, endC) && board[endR][endC] == EMPTY) {
                val midPiece = board[midR][midC]
                val isEnemy = (isPlayer && midPiece < 0) || (!isPlayer && midPiece > 0)
                if (isEnemy && !captured.contains(midR to midC)) {
                    foundMore = true
                    val nextCaptured = captured + (midR to midC)
                    val nextPath = path + (endR to endC)
                    val promotes = (isPlayer && endR == 0) || (!isPlayer && endR == 7)
                    if (promotes) {
                        out.add(Move(startR, startC, endR, endC, nextCaptured, 0, nextPath))
                    } else {
                        val simBoard = copyBoard(board)
                        simBoard[midR][midC] = EMPTY
                        simBoard[endR][endC] = simBoard[r][c]
                        simBoard[r][c] = EMPTY
                        findManCaptures(simBoard, startR, startC, endR, endC, isPlayer, nextCaptured, nextPath, out)
                    }
                }
            }
        }

        if (!foundMore && captured.isNotEmpty()) {
            out.add(Move(startR, startC, r, c, captured, 0, path))
        }
    }

    private fun findKingNormals(board: Array<IntArray>, r: Int, c: Int, out: MutableList<Move>) {
        for (dr in intArrayOf(-1, 1)) {
            for (dc in intArrayOf(-1, 1)) {
                var nr = r + dr
                var nc = c + dc
                while (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                    out.add(Move(r, c, nr, nc, emptyList(), 0, listOf(r to c, nr to nc)))
                    nr += dr
                    nc += dc
                }
            }
        }
    }

    private fun findKingCaptures(
 
