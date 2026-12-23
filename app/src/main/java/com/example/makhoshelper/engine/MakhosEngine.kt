package com.example.makhoshelper.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

object MakhosEngine {

    const val EMPTY = 0
    const val P_MAN = 1
    const val P_KING = 2
    const val O_MAN = -1
    const val O_KING = -2

    private const val INF = 1_000_000
    private const val MATE_SCORE = 100_000

    private val zobrist = Array(64) {
        LongArray(5) { Random(20261223L + it * 9973L).nextLong() }
    }
    private val zobristTurn = Random(987654321L).nextLong()

    private const val FLAG_EXACT = 0
    private const val FLAG_LOWER = 1
    private const val FLAG_UPPER = 2

    private class TTEntry(val depth: Int, val score: Int, val flag: Int, val bestHash: Int)
    private val transTable = HashMap<Long, TTEntry>(1 shl 18)

    private var deadlineMs = 0L
    private var timeUp = false

    data class Move(
        val fromRow: Int,
        val fromCol: Int,
        val toRow: Int,
        val toCol: Int,
        val captures: List<Pair<Int, Int>> = emptyList(),
        val score: Int = 0
    ) {
        fun toSquareNotation(): String = "${toSquareNum(fromRow, fromCol)} → ${toSquareNum(toRow, toCol)}"
        fun compactKey(): Int = (fromRow shl 9) or (fromCol shl 6) or (toRow shl 3) or toCol
    }

    fun toSquareNum(row: Int, col: Int): Int {
        val rowFromBottom = 7 - row
        val darkIdxFromLeft = col / 2
        val darkIdxFromRight = 3 - darkIdxFromLeft
        return rowFromBottom * 4 + darkIdxFromRight + 1
    }

    fun findBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        maxDepth: Int = 14,
        timeLimitMs: Long = 1500L
    ): Move? {
        val rootMoves = getLegalMoves(board, isPlayerTurn)
        if (rootMoves.isEmpty()) return null
        if (rootMoves.size == 1) return rootMoves[0]

        if (transTable.size > 400_000) transTable.clear()
        deadlineMs = System.currentTimeMillis() + timeLimitMs
        timeUp = false

        var bestMoveSoFar = rootMoves[0]
        var bestScoreSoFar = 0
        val orderedMoves = rootMoves.toMutableList()

        for (depth in 1..maxDepth) {
            if (System.currentTimeMillis() >= deadlineMs) break

            var curBestMove = orderedMoves[0]
            var curBestScore = if (isPlayerTurn) -INF else INF
            var alpha = -INF
            var beta = INF

            for (move in orderedMoves) {
                val next = applyMove(board, move)
                val sc = alphaBeta(next, depth - 1, alpha, beta, !isPlayerTurn, 1)
                if (timeUp) break

                if (isPlayerTurn) {
                    if (sc > curBestScore) {
                        curBestScore = sc
                        curBestMove = move.copy(score = sc)
                    }
                    alpha = max(alpha, curBestScore)
                } else {
                    if (sc < curBestScore) {
                        curBestScore = sc
                        curBestMove = move.copy(score = sc)
                    }
                    beta = min(beta, curBestScore)
                }
            }

            if (!timeUp) {
                bestMoveSoFar = curBestMove
                bestScoreSoFar = curBestScore
                orderedMoves.sortByDescending { it.compactKey() == bestMoveSoFar.compactKey() }
                if (abs(bestScoreSoFar) > MATE_SCORE - 100) break
            }
        }
        return bestMoveSoFar.copy(score = bestScoreSoFar)
    }

    private fun alphaBeta(
        board: Array<IntArray>,
        depth: Int,
        alphaInit: Int,
        betaInit: Int,
        maximizing: Boolean,
        ply: Int
    ): Int {
        if ((ply and 1) == 0 && System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        val hash = computeHash(board, maximizing)
        val tt = transTable[hash]
        if (tt != null && tt.depth >= depth) {
            when (tt.flag) {
                FLAG_EXACT -> return tt.score
                FLAG_LOWER -> if (tt.score >= betaInit) return tt.score
                FLAG_UPPER -> if (tt.score <= alphaInit) return tt.score
            }
        }

        val moves = getLegalMoves(board, maximizing)
        if (moves.isEmpty()) {
            return if (maximizing) -MATE_SCORE + ply else MATE_SCORE - ply
        }

        if (depth <= 0 && !(moves[0].captures.isNotEmpty() && ply < 22)) {
            return evaluate(board)
        }

        val ttBestKey = tt?.bestHash ?: -1
        val sorted = moves.sortedByDescending { m ->
            var k = 0
            if (m.compactKey() == ttBestKey) k += 10000
            k += m.captures.size * 500
            val piece = board[m.fromRow][m.fromCol]
            if (piece == P_MAN && m.toRow == 0) k += 400
            if (piece == O_MAN && m.toRow == 7) k += 400
            if (m.toCol in 2..5) k += 15
            k
        }

        var alpha = alphaInit
        var beta = betaInit
        var bestVal = if (maximizing) -INF else INF
        var bestKey = -1

        for (move in sorted) {
            val next = applyMove(board, move)
            val valScore = alphaBeta(next, depth - 1, alpha, beta, !maximizing, ply + 1)
            if (timeUp) return 0

            if (maximizing) {
                if (valScore > bestVal) {
                    bestVal = valScore
                    bestKey = move.compactKey()
                }
                alpha = max(alpha, bestVal)
            } else {
                if (valScore < bestVal) {
                    bestVal = valScore
                    bestKey = move.compactKey()
                }
                beta = min(beta, bestVal)
            }
            if (beta <= alpha) break
        }

        val flag = when {
            bestVal <= alphaInit -> FLAG_UPPER
            bestVal >= betaInit -> FLAG_LOWER
            else -> FLAG_EXACT
        }
        transTable[hash] = TTEntry(depth, bestVal, flag, bestKey)
        return bestVal
    }

    private fun evaluate(board: Array<IntArray>): Int {
        var score = 0
        var pCount = 0
        var oCount = 0

        for (r in 0..7) {
            for (c in 0..7) {
                when (board[r][c]) {
                    P_MAN -> {
                        pCount++
                        score += 100 + (7 - r) * 8
                        if (r == 7) score += 20
                        if (c in 2..5 && r in 2..5) score += 12
                        if (c == 0 || c == 7) score -= 4
                    }
                    P_KING -> {
                        pCount++
                        score += 360
                        if (c in 2..5 && r in 2..5) score += 20
                    }
                    O_MAN -> {
                        oCount++
                        score -= 100 + r * 8
                        if (r == 0) score -= 20
                        if (c in 2..5 && r in 2..5) score -= 12
                        if (c == 0 || c == 7) score += 4
                    }
                    O_KING -> {
                        oCount++
                        score -= 360
                        if (c in 2..5 && r in 2..5) score -= 20
                    }
                }
            }
        }

        val pMob = getLegalMoves(board, true).size
        val oMob = getLegalMoves(board, false).size
        score += (pMob - oMob) * 3

        if (pCount + oCount <= 6) {
            score += (pCount - oCount) * 40
        }
        return score
    }

    private fun computeHash(board: Array<IntArray>, maximizing: Boolean): Long {
        var h = 0L
        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if (p != EMPTY) {
                    h = h xor zobrist[r * 8 + c][p + 2]
                }
            }
        }
        if (maximizing) h = h xor zobristTurn
        return h
    }

    fun getLegalMoves(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val captures = mutableListOf<Move>()
        val normals = mutableListOf<Move>()

        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if ((isPlayer && p > 0) || (!isPlayer && p < 0)) {
                    if (abs(p) == 2) {
                        findKingCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                        if (captures.isEmpty()) findKingNormals(board, r, c, normals)
                    } else {
                        findManCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                        if (captures.isEmpty()) findManNormals(board, r, c, isPlayer, normals)
                    }
                }
            }
        }
        return if (captures.isNotEmpty()) captures else normals
    }

    private fun findManNormals(board: Array<IntArray>, r: Int, c: Int, isPlayer: Boolean, out: MutableList<Move>) {
        val dr = if (isPlayer) -1 else 1
        for (dc in listOf(-1, 1)) {
            val nr = r + dr
            val nc = c + dc
            if (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                out.add(Move(r, c, nr, nc))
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
        out: MutableList<Move>
    ) {
        val dr = if (isPlayer) -1 else 1
        var foundMore = false

        for (dc in listOf(-1, 1)) {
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
                    val promotes = (isPlayer && endR == 0) || (!isPlayer && endR == 7)
                    if (promotes) {
                        out.add(Move(startR, startC, endR, endC, nextCaptured))
                    } else {
                        val simBoard = copyBoard(board)
                        simBoard[midR][midC] = EMPTY
                        simBoard[endR][endC] = simBoard[r][c]
                        simBoard[r][c] = EMPTY
                        findManCaptures(simBoard, startR, startC, endR, endC, isPlayer, nextCaptured, out)
                    }
                }
            }
        }
        if (!foundMore && captured.isNotEmpty()) {
            out.add(Move(startR, startC, r, c, captured))
        }
    }

    private fun findKingNormals(board: Array<IntArray>, r: Int, c: Int, out: MutableList<Move>) {
        val dirs = listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
        for ((dr, dc) in dirs) {
            var nr = r + dr
            var nc = c + dc
            while (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                out.add(Move(r, c, nr, nc))
                nr += dr
                nc += dc
            }
        }
    }

    private fun findKingCaptures(
        board: Array<IntArray>,
        startR: Int,
        startC: Int,
        r: Int,
        c: Int,
        isPlayer: Boolean,
        captured: List<Pair<Int, Int>>,
        out: MutableList<Move>
    ) {
        val dirs = listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
        var foundMore = false

        for ((dr, dc) in dirs) {
            var nr = r + dr
            var nc = c + dc
            while (inBounds(nr, nc) && board[nr][nc] == EMPTY) {
                nr += dr
                nc += dc
            }
            if (inBounds(nr, nc)) {
                val p = board[nr][nc]
                val isEnemy = (isPlayer && p < 0) || (!isPlayer && p > 0)
                if (isEnemy && !captured.contains(nr to nc)) {
                    var landR = nr + dr
                    var landC = nc + dc
                    while (inBounds(landR, landC) && board[landR][landC] == EMPTY) {
                        foundMore = true
                        val simBoard = copyBoard(board)
                        simBoard[nr][nc] = EMPTY
                        simBoard[landR][landC] = simBoard[r][c]
                        simBoard[r][c] = EMPTY
                        findKingCaptures(simBoard, startR, startC, landR, landC, isPlayer, captured + (nr to nc), out)
                        landR += dr
                        landC += dc
                    }
                }
            }
        }
        if (!foundMore && captured.isNotEmpty()) {
            out.add(Move(startR, startC, r, c, captured))
        }
    }

    fun applyMove(board: Array<IntArray>, move: Move): Array<IntArray> {
        val next = copyBoard(board)
        var piece = next[move.fromRow][move.fromCol]
        next[move.fromRow][move.fromCol] = EMPTY
        for ((cr, cc) in move.captures) {
            next[cr][cc] = EMPTY
        }
        if (piece == P_MAN && move.toRow == 0) piece = P_KING
        if (piece == O_MAN && move.toRow == 7) piece = O_KING
        next[move.toRow][move.toCol] = piece
        return next
    }

    private fun copyBoard(board: Array<IntArray>): Array<IntArray> =
        Array(8) { r -> board[r].clone() }

    private fun inBounds(r: Int, c: Int): Boolean = r in 0..7 && c in 0..7
}
