package com.example.makhoshelper.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * เอนจินหมากฮอสไทย (Thai Checkers / Makhos) v2.2
 * - ใช้ Iterative Deepening + Alpha-Beta + Move Ordering + Quiescence (เช็กจังหวะกินต่อเนื่อง)
 * - คุมเวลาไม่เกิน 1.5 วินาทีต่อการสแกน เพื่อให้คิดลึกและไม่ค้างบนมือถือ
 */
object MakhosEngine {

    const val EMPTY = 0
    const val P_MAN = 1    // ผู้เล่น (ล่าง -> ขึ้นบน)
    const val P_KING = 2
    const val O_MAN = -1   // คู่แข่ง (บน -> ลงล่าง)
    const val O_KING = -2

    private const val INF = 1_000_000
    private const val WIN_SCORE = 100_000
    private const val TIME_LIMIT_MS = 1500L
    private const val MAX_DEPTH = 12

    @Volatile
    private var deadlineMs = 0L

    @Volatile
    private var timeUp = false

    data class Move(
        val fromRow: Int,
        val fromCol: Int,
        val toRow: Int,
        val toCol: Int,
        val captures: List<Pair<Int, Int>> = emptyList(),
        val score: Int = 0
    ) {
        fun toSquareNotation(): String =
            "${toSquareNum(fromRow, fromCol)} -> ${toSquareNum(toRow, toCol)}"
    }

    /** แปลง (row, col) เป็นเลขช่อง 1–32 ตามกระดาน GameIndy (บนซ้าย=1, ล่างขวา=32) */
    fun toSquareNum(row: Int, col: Int): Int {
        return row * 4 + (col / 2) + 1
    }

    /** หาตาเดินที่ดีที่สุดให้ผู้เล่น (isPlayerTurn = true) */
    fun findBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        depth: Int = MAX_DEPTH
    ): Move? {
        val rootMoves = getLegalMoves(board, isPlayerTurn)
        if (rootMoves.isEmpty()) return null
        if (rootMoves.size == 1) return rootMoves[0].copy(score = evaluate(board))

        deadlineMs = System.currentTimeMillis() + TIME_LIMIT_MS
        timeUp = false

        var bestMove = rootMoves[0]
        var bestScore = if (isPlayerTurn) -INF else INF
        var orderedMoves = rootMoves

        val maxD = depth.coerceIn(2, MAX_DEPTH)
        for (curDepth in 2..maxD) {
            if (System.currentTimeMillis() >= deadlineMs) break

            val scored = mutableListOf<Pair<Move, Int>>()
            var alpha = -INF
            var beta = INF
            var curBestMove = orderedMoves[0]
            var curBestScore = if (isPlayerTurn) -INF else INF
            var aborted = false

            for (move in orderedMoves) {
                val nextBoard = applyMove(board, move)
                val score = alphaBeta(nextBoard, curDepth - 1, alpha, beta, !isPlayerTurn)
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
                    alpha = max(alpha, curBestScore)
                } else {
                    if (score < curBestScore) {
                        curBestScore = score
                        curBestMove = move.copy(score = score)
                    }
                    beta = min(beta, curBestScore)
                }
            }

            if (!aborted) {
                bestMove = curBestMove
                bestScore = curBestScore
                // เรียงตาที่ดีที่สุดขึ้นก่อนในรอบถัดไป เพื่อตัดกิ่ง Alpha-Beta ได้เร็วขึ้นมาก
                orderedMoves = if (isPlayerTurn) {
                    scored.sortedByDescending { it.second }.map { it.first }
                } else {
                    scored.sortedBy { it.second }.map { it.first }
                }
                if (abs(bestScore) >= WIN_SCORE - 50) break
            }
        }

        return bestMove.copy(score = bestScore)
    }

    private fun alphaBeta(
        board: Array<IntArray>,
        depth: Int,
        alphaInit: Int,
        betaInit: Int,
        maximizing: Boolean
    ): Int {
        if (System.currentTimeMillis() >= deadlineMs) {
            timeUp = true
            return 0
        }

        val moves = getLegalMoves(board, maximizing)
        if (moves.isEmpty()) {
            return if (maximizing) -WIN_SCORE - depth else WIN_SCORE + depth
        }

        if (depth <= 0) {
            return quiescence(board, alphaInit, betaInit, maximizing, 4)
        }

        var alpha = alphaInit
        var beta = betaInit

        if (maximizing) {
            var maxEval = -INF
            for (move in moves) {
                val eval = alphaBeta(applyMove(board, move), depth - 1, alpha, beta, false)
                if (timeUp) return 0
                if (eval > maxEval) maxEval = eval
                if (eval > alpha) alpha = eval
                if (beta <= alpha) break
            }
            return maxEval
        } else {
            var minEval = INF
            for (move in moves) {
                val eval = alphaBeta(applyMove(board, move), depth - 1, alpha, beta, true)
                if (timeUp) return 0
                if (eval < minEval) minEval = eval
                if (eval < beta) beta = eval
                if (beta <= alpha) break
            }
            return minEval
        }
    }

    /** Quiescence Search: ถ้ายังมีจังหวะกินบังคับค้างอยู่ ให้ค้นต่อจนหมดจังหวะกิน จะได้ไม่ตกหลุมพราง */
    private fun quiescence(
        board: Array<IntArray>,
        alphaInit: Int,
        betaInit: Int,
        maximizing: Boolean,
        qDepth: Int
    ): Int {
        if (System.currentTimeMillis() >= deadlineMs) {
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

    /** ประเมินคะแนนกระดาน (+ ดีสำหรับเรา, - ดีสำหรับคู่แข่ง) */
    private fun evaluate(board: Array<IntArray>): Int {
        var score = 0
        var pTotal = 0
        var oTotal = 0

        for (r in 0..7) {
            for (c in 0..7) {
                when (board[r][c]) {
                    P_MAN -> {
                        pTotal++
                        score += 100
                        score += (7 - r) * 6              // ยิ่งดันสูงใกล้เข้าฮอสยิ่งดี
                        if (r == 7) score += 14           // กันบ้านแถวหลัง
                        if (c in 2..5) score += 5         // คุมพื้นที่กลางกระดาน
                        if (c == 0 || c == 7) score += 2  // ริมกระดานไม่โดนกินง่าย
                    }
                    P_KING -> {
                        pTotal++
                        score += 340
                        if (r in 2..5 && c in 2..5) score += 12
                    }
                    O_MAN -> {
                        oTotal++
                        score -= 100
                        score -= r * 6
                        if (r == 0) score -= 14
                        if (c in 2..5) score -= 5
                        if (c == 0 || c == 7) score -= 2
                    }
                    O_KING -> {
                        oTotal++
                        score -= 340
                        if (r in 2..5 && c in 2..5) score -= 12
                    }
                }
            }
        }

        // โบนัสเล็กน้อยถ้าเป็นฝ่ายได้เปรียบจำนวนตัวในท้ายเกม
        if (pTotal + oTotal <= 6) {
            score += (pTotal - oTotal) * 35
        }
        return score
    }

    /** คืนค่าเฉพาะตากิน (ถ้ามี) ใช้ใน Quiescence Search */
    private fun getCaptureMovesOnly(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val captures = mutableListOf<Move>()
        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if ((isPlayer && p > 0) || (!isPlayer && p < 0)) {
                    if (abs(p) == 2) {
                        findKingCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                    } else {
                        findManCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                    }
                }
            }
        }
        return captures.sortedByDescending { it.captures.size }
    }

    /** หาตาเดินที่ถูกกติกาทั้งหมด (ถ้ามีจังหวะกินบังคับคืนเฉพาะตากิน) */
    fun getLegalMoves(board: Array<IntArray>, isPlayer: Boolean): List<Move> {
        val captures = mutableListOf<Move>()
        val normals = mutableListOf<Move>()

        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if ((isPlayer && p > 0) || (!isPlayer && p < 0)) {
                    val isKing = abs(p) == 2
                    if (isKing) {
                        findKingCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                        if (captures.isEmpty()) findKingNormals(board, r, c, normals)
                    } else {
                        findManCaptures(board, r, c, r, c, isPlayer, emptyList(), captures)
                        if (captures.isEmpty()) findManNormals(board, r, c, isPlayer, normals)
                    }
                }
            }
        }
        return if (captures.isNotEmpty()) {
            captures.sortedByDescending { it.captures.size }
        } else {
            // เรียงตาเดินที่ดันหน้า / คุมกลางขึ้นก่อนเพื่อให้ Alpha-Beta ตัดกิ่งได้ดีขึ้น
            if (isPlayer) {
                normals.sortedBy { it.toRow * 2 + abs(it.toCol - 3) }
            } else {
                normals.sortedBy { (7 - it.toRow) * 2 + abs(it.toCol - 3) }
            }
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
                        findKingCaptures(
                            simBoard,
                            startR,
                            startC,
                            landR,
                            landC,
                            isPlayer,
                            captured + (nr to nc),
                            out
                        )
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
