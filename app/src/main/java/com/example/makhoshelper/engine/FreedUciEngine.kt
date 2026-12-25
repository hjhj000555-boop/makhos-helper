package com.example.makhoshelper.engine

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

object FreedUciEngine {
    private const val TAG = "FreedUci"

    data class SearchResult(
        val move: MakhosEngine.Move,
        val hasScore: Boolean,
        val isForcedWin: Boolean
    )

    @Volatile private var appContext: Context? = null
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var initialized = false
    private val options = HashSet<String>()
    @Volatile private var currentBookMode = "sharp"
    @Volatile private var lastStatusSummary = "กำลังเตรียม Freed V2..."
    private val stopWatchdog = Executors.newSingleThreadScheduledExecutor()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getStatusSummary(): String = lastStatusSummary

    @Synchronized
    fun isReady(): Boolean = initialized && process?.isAlive == true

    @Synchronized
    fun warmup(): Boolean {
        return ensureStarted()
    }

    @Synchronized
    fun newGame() {
        val w = writer ?: return
        val r = reader ?: return
        if (!initialized || process?.isAlive != true) return
        try {
            while (r.ready()) {
                r.readLine() ?: break
            }
            send(w, "ucinewgame")
            send(w, "isready")
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 2000L) {
                val line = r.readLine() ?: break
                if (line.trim() == "readyok") break
            }
        } catch (_: Exception) {
            shutdown()
        }
    }

    @Synchronized
    fun setBookMode(mode: String) {
        val clean = when (mode) {
            "safe", "sharp", "sharp-varied" -> mode
            else -> "sharp"
        }
        if (clean == currentBookMode) return
        currentBookMode = clean
        val w = writer ?: return
        if (initialized && process?.isAlive == true) {
            try {
                setOpt(w, "BookMode", clean)
            } catch (_: Exception) { }
        }
    }

    @Synchronized
    fun shutdown() {
        try {
            writer?.write("quit\n")
            writer?.flush()
        } catch (_: Exception) {}
        try {
            process?.destroy()
        } catch (_: Exception) {}
        process = null
        writer = null
        reader = null
        initialized = false
        options.clear()
    }

    private fun copyAssetIfPresent(ctx: Context, assetName: String, outName: String = assetName): File? {
        val out = File(ctx.filesDir, outName)
        if (out.exists() && out.length() > 0L) return out
        return try {
            ctx.assets.open(assetName).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            if (out.length() > 0L) out else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractZipTb(
        ctx: Context,
        assetName: String,
        dirName: String,
        markerName: String,
        minFiles: Int
    ): File? {
        val dir = File(ctx.filesDir, dirName)
        val marker = File(dir, markerName)
        if (marker.exists() && dir.listFiles()?.any { it.name.startsWith("tbc_") && it.name.endsWith(".bin") } == true) {
            return dir
        }
        return try {
            ctx.assets.open(assetName).use { raw ->
                if (!dir.exists()) dir.mkdirs()
                ZipInputStream(raw.buffered()).use { zis ->
                    val buf = ByteArray(131072)
                    var count = 0
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = File(entry.name).name
                        if (!entry.isDirectory && name.startsWith("tbc_") && name.endsWith(".bin")) {
                            val outFile = File(dir, name)
                            outFile.outputStream().buffered().use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                            count++
                        }
                        zis.closeEntry()
                    }
                    if (count >= minFiles) {
                        marker.writeText("ok:$count")
                        dir
                    } else {
                        null
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "$assetName not available or extract failed", e)
            null
        }
    }

    private fun extractTbDirIfPresent(ctx: Context): Pair<File, String>? {
        val tb5 = extractZipTb(ctx, "freed_tb5.dat", "tb5", ".tb5_v1_ready", 35)
        if (tb5 != null) {
            try { File(ctx.filesDir, "tb4").deleteRecursively() } catch (_: Exception) { }
            return tb5 to "TB5"
        }
        val tb4 = extractZipTb(ctx, "freed_tb4.dat", "tb4", ".tb4_v1_ready", 10)
        if (tb4 != null) {
            return tb4 to "TB4"
        }
        return null
    }

    private fun ensureStarted(): Boolean {
        if (initialized && process?.isAlive == true) return true
        shutdown()
        val ctx = appContext ?: run {
            lastStatusSummary = "Freed ยังไม่ถูก init"
            return false
        }
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libfreed.so")
        if (!bin.exists()) {
            lastStatusSummary = "ไม่พบ libfreed.so (ใช้เอนจินสำรอง)"
            Log.w(TAG, "libfreed.so not found at ${bin.absolutePath}")
            return false
        }
        return try {
            val bookFile = copyAssetIfPresent(ctx, "freed_book.dat", "freed_book.mkbook.gz")
                ?: copyAssetIfPresent(ctx, "freed_book.mkbook.gz")
            val nnueFile = copyAssetIfPresent(ctx, "freed.nnue")
            val tbInfo = extractTbDirIfPresent(ctx)

            // Tables are pre-verified with FNV-1a during build; --skip-tb-verify enables instant mmap startup
            val pb = ProcessBuilder(bin.absolutePath, "uci", "--skip-tb-verify")
            pb.directory(ctx.filesDir)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val w = BufferedWriter(OutputStreamWriter(p.outputStream))
            val r = BufferedReader(InputStreamReader(p.inputStream))

            process = p
            writer = w
            reader = r
            options.clear()

            send(w, "uci")
            var gotUciOk = false
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 5000L) {
                val line = r.readLine() ?: break
                if (line.startsWith("option name ")) {
                    val rest = line.removePrefix("option name ")
                    val idx = rest.indexOf(" type ")
                    val name = if (idx > 0) rest.substring(0, idx).trim() else rest.trim()
                    options.add(name)
                } else if (line.trim() == "uciok") {
                    gotUciOk = true
                    break
                }
            }
            if (!gotUciOk) {
                lastStatusSummary = "Freed V2 ไม่ตอบ uciok (ใช้เอนจินสำรอง)"
                shutdown()
                return false
            }

            // Optimal mobile big.LITTLE threading: 2 big-core threads prevents little-core tail-latency
            // stalls in Lazy SMP pool_done_cv & thermal throttling, while 64 MB Hash avoids Android LMK.
            val cores = Runtime.getRuntime().availableProcessors()
            val threads = cores.coerceIn(1, 2)
            setOpt(w, "Threads", threads.toString())
            setOpt(w, "Hash", "64")
            if (bookFile != null) {
                setOpt(w, "BookFile", bookFile.absolutePath)
                setOpt(w, "BookMode", currentBookMode)
                setOpt(w, "OwnBook", "true")
            }
            if (nnueFile != null) {
                for (opt in listOf("NnueFile", "EvalFile", "NNUEFile", "UseNNUE")) {
                    if (options.contains(opt)) {
                        setOpt(w, opt, if (opt == "UseNNUE") "true" else nnueFile.absolutePath)
                    }
                }
            }
            if (tbInfo != null && options.contains("ClocklessTbDir")) {
                setOpt(w, "Rules", "invincible2")
                setOpt(w, "ClocklessTbDir", tbInfo.first.absolutePath)
            }
                        send(w, "isready")
            var gotReady = false
            var tbVerifiedReady = false
            val t1 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t1 < 25000L) {
                val line = r.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.contains("clockless TB") && trimmed.contains("ready")) {
                    tbVerifiedReady = true
                }
                if (trimmed == "readyok") {
                    gotReady = true
                    break
                }
            }
            if (!gotReady) {
                lastStatusSummary = "Freed V2 ไม่ตอบ readyok (ใช้เอนจินสำรอง)"
                shutdown()
                return false
            }
            initialized = true
            val tags = ArrayList<String>(4)
            tags.add("${threads}T")
            // NNUE weights are compiled directly into libfreed.so (arm64-neon / arm64-dotprod)
            tags.add("NNUE")
            if (bookFile != null) tags.add("Book")
            if (tbVerifiedReady && tbInfo != null) tags.add(tbInfo.second)
            lastStatusSummary = "Freed V2 พร้อม (${tags.joinToString(" · ")})"
            Log.i(TAG, lastStatusSummary)
            true
        } catch (e: Exception) {
            lastStatusSummary = "Freed V2 เริ่มไม่สำเร็จ (ใช้เอนจินสำรอง)"
            Log.e(TAG, "Failed to start Freed UCI", e)
            shutdown()
            false
        }
    }

    private fun send(w: BufferedWriter, cmd: String) {
        synchronized(w) {
            w.write(cmd)
            w.write("\n")
            w.flush()
        }
    }

    private fun setOpt(w: BufferedWriter, name: String, value: String) {
        if (options.isEmpty() || options.contains(name)) {
            send(w, "setoption name $name value $value")
        }
    }

    private fun buildFen(board: Array<IntArray>, isPlayerTurn: Boolean): String {
        val bm = ArrayList<Int>(8)
        val bk = ArrayList<Int>(8)
        val rm = ArrayList<Int>(8)
        val rk = ArrayList<Int>(8)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 0) continue
                val sq = r * 4 + c / 2 + 1
                when (board[r][c]) {
                    MakhosEngine.P_MAN -> bm.add(sq)
                    MakhosEngine.P_KING -> bk.add(sq)
                    MakhosEngine.O_MAN -> rm.add(sq)
                    MakhosEngine.O_KING -> rk.add(sq)
                }
            }
        }
        val sb = StringBuilder()
        sb.append(if (isPlayerTurn) "B" else "R")
        if (bm.isNotEmpty()) sb.append(":BM").append(bm.joinToString(","))
        if (bk.isNotEmpty()) sb.append(":BK").append(bk.joinToString(","))
        if (rm.isNotEmpty()) sb.append(":RM").append(rm.joinToString(","))
        if (rk.isNotEmpty()) sb.append(":RK").append(rk.joinToString(","))
        return sb.toString()
    }

    private fun sqToRC(sq: Int): Pair<Int, Int> {
        val idx = sq - 1
        val r = idx / 4
        val c = (idx % 4) * 2 + if (r % 2 == 0) 1 else 0
        return r to c
    }

    @Synchronized
    fun findBestMove(board: Array<IntArray>, isPlayerTurn: Boolean = true, moveTimeMs: Long = 1200L): MakhosEngine.Move? {
        return searchBestMove(board, isPlayerTurn, moveTimeMs)?.move
    }

    @Synchronized
    fun searchBestMove(board: Array<IntArray>, isPlayerTurn: Boolean = true, moveTimeMs: Long = 1200L): SearchResult? {
        val first = runSearchOnce(board, isPlayerTurn, moveTimeMs)
        if (first != null) return first
        // If subprocess died mid-game, restart once cleanly instead of dropping to weak fallback
        if (process?.isAlive != true) {
            shutdown()
            return runSearchOnce(board, isPlayerTurn, moveTimeMs)
        }
        return null
    }

    private fun runSearchOnce(board: Array<IntArray>, isPlayerTurn: Boolean, moveTimeMs: Long): SearchResult? {
        if (!ensureStarted()) return null
        val w = writer ?: return null
        val r = reader ?: return null
        return try {
            // Drain any stale buffered lines so we never read a previous search's bestmove
            while (r.ready()) {
                r.readLine() ?: break
            }

            val fen = buildFen(board, isPlayerTurn)
            send(w, "position fen $fen")
            send(w, "go movetime $moveTimeMs")

            // Hard watchdogs: send UCI 'stop' if search exceeds budget by >180ms, and kill a truly hung
            // subprocess at +1400ms so blocking readLine() can NEVER freeze a turn for 8-12 seconds.
            val finished = AtomicBoolean(false)
            val stopFuture = stopWatchdog.schedule({
                if (!finished.get()) {
                    try {
                        synchronized(w) {
                            w.write("stop\n")
                            w.flush()
                        }
                    } catch (_: Exception) { }
                }
            }, moveTimeMs + 180L, TimeUnit.MILLISECONDS)
            val killFuture = stopWatchdog.schedule({
                if (!finished.get()) {
                    try {
                        process?.destroy()
                    } catch (_: Exception) { }
                }
            }, moveTimeMs + 1400L, TimeUnit.MILLISECONDS)

            var bestMoveToken: String? = null
            var lastScore = 0
            var hasScore = false
            var isForcedWin = false
            val deadline = System.currentTimeMillis() + moveTimeMs + 1500L
            try {
            while (System.currentTimeMillis() < deadline) {
                val line = r.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.startsWith("info ")) {
                    val mateIdx = trimmed.indexOf(" score mate ")
                    if (mateIdx >= 0) {
                        val tok = trimmed.substring(mateIdx + 12).trim().split(' ').firstOrNull()
                        tok?.toIntOrNull()?.let { m ->
                            hasScore = true
                            val isUpper = trimmed.contains(" upperbound")
                            if (m > 0) {
                                lastScore = 30000 - m.coerceAtMost(500)
                                isForcedWin = !isUpper
                            } else if (m < 0) {
                                lastScore = -30000 - m.coerceAtLeast(-500)
                                isForcedWin = false
                            }
                        }
                    } else if (trimmed.startsWith("info string wdl ")) {
                        val wdl = trimmed.removePrefix("info string wdl ").trim()
                        when (wdl) {
                            "WIN" -> {
                                hasScore = true
                                isForcedWin = true
                            }
                            "DRAW", "LOSS", "UNKNOWN" -> {
                                isForcedWin = false
                            }
                        }
                    } else {
                        val cpIdx = trimmed.indexOf(" score cp ")
                        if (cpIdx >= 0) {
                            val tok = trimmed.substring(cpIdx + 10).trim().split(' ').firstOrNull()
                            tok?.toIntOrNull()?.let { cp ->
                                val isUpper = trimmed.contains(" upperbound")
                                lastScore = cp
                                hasScore = true
                                // Freed V2 official proven-win band (freed_uci.c: score >= 400000 == WDL WIN)
                                isForcedWin = (!isUpper && cp >= 400000)
                            }
                        }
                    }
                } else if (trimmed.startsWith("bestmove ")) {
                    val tok = trimmed.removePrefix("bestmove ").trim().split(' ').firstOrNull()
                    if (!tok.isNullOrEmpty() && tok != "(none)" && tok != "none") {
                        bestMoveToken = tok
                    }
                    break
                }
            }

            } finally {
                finished.set(true)
                stopFuture.cancel(false)
                killFuture.cancel(false)
            }

            val tok = bestMoveToken ?: return null
            val isCapture = tok.contains('x') || tok.contains('X')
            val parts = tok.split('-', 'x', 'X').mapNotNull { it.toIntOrNull() }
            if (parts.size < 2 || parts.any { it !in 1..32 }) return null

            val path = parts.map { sqToRC(it) }
            val captures = ArrayList<Pair<Int, Int>>()
            if (isCapture) {
                for (i in 0 until path.size - 1) {
                    val (r1, c1) = path[i]
                    val (r2, c2) = path[i + 1]
                    val dr = Integer.signum(r2 - r1)
                    val dc = Integer.signum(c2 - c1)
                    var cr = r1 + dr
                    var cc = c1 + dc
                    while (cr != r2 && cc != c2) {
                        if (board[cr][cc] != MakhosEngine.EMPTY) {
                            captures.add(cr to cc)
                            break
                        }
                        cr += dr
                        cc += dc
                    }
                }
            }
            val move = MakhosEngine.Move(
                fromRow = path.first().first,
                fromCol = path.first().second,
                toRow = path.last().first,
                toCol = path.last().second,
                captures = captures,
                score = lastScore,
                path = path
            )
            SearchResult(move = move, hasScore = hasScore, isForcedWin = isForcedWin)
        } catch (e: Exception) {
            Log.e(TAG, "Freed UCI search error", e)
            shutdown()
            null
        }
    }
}
