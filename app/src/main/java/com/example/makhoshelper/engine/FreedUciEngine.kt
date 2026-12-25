package com.example.makhoshelper.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

object FreedUciEngine {
    private const val TAG = "FreedUci"
    private const val EOF_SENTINEL = "__FREED_EOF__"

    data class SearchResult(
        val move: MakhosEngine.Move,
        val hasScore: Boolean,
        val isForcedWin: Boolean
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    private var lineQueue: LinkedBlockingQueue<String>? = null
    private var readerThread: Thread? = null
    @Volatile private var initialized = false
    @Volatile private var searching = false
    private val options = HashSet<String>()
    @Volatile private var currentBookMode = "sharp"
    @Volatile private var lastStatusSummary = "กำลังเตรียม Freed V2..."
    @Volatile private var lastStartFailAtMs = 0L
    private val booting = AtomicBoolean(false)
    private val latestReq = AtomicInteger(0)
    private val stopWatchdog = Executors.newSingleThreadScheduledExecutor()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getStatusSummary(): String = lastStatusSummary

    fun isReady(): Boolean = initialized && process?.isAlive == true

    fun stopSearch() {
        if (!searching) return
        val w = writer ?: return
        try {
            send(w, "stop")
        } catch (_: Exception) { }
    }

    @Synchronized
    fun warmup(): Boolean {
        return ensureStarted()
    }

    private fun appLastUpdateTime(ctx: Context): Long {
        return try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
    }

    private fun pollLine(q: LinkedBlockingQueue<String>, deadlineElapsedMs: Long): String? {
        val rem = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (rem <= 0L) return null
        val line = try {
            q.poll(rem, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
        return if (line == null || line == EOF_SENTINEL) null else line
    }

    fun newGame() {
        latestReq.incrementAndGet()
        stopSearch()
        var needsReboot = false
        synchronized(this) {
            val w = writer ?: return
            val q = lineQueue ?: return
            if (!initialized || process?.isAlive != true) return
            try {
                q.clear()
                send(w, "ucinewgame")
                send(w, "isready")
                val deadline = SystemClock.elapsedRealtime() + 2000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val line = pollLine(q, deadline) ?: break
                    if (line.trim() == "readyok") return
                }
                shutdownLocked("Freed V2 กำลังรีสตาร์ต...")
                needsReboot = true
            } catch (_: Exception) {
                shutdownLocked("Freed V2 กำลังรีสตาร์ต...")
                needsReboot = true
            }
        }
        if (needsReboot) rebootInBackground()
    }

    fun setBookMode(mode: String) {
        val clean = when (mode) {
            "safe", "sharp", "sharp-varied" -> mode
            else -> "sharp"
        }
        if (clean == currentBookMode) return
        currentBookMode = clean
        synchronized(this) {
            val w = writer ?: return
            if (initialized && process?.isAlive == true) {
                try {
                    setOpt(w, "BookMode", clean)
                } catch (_: Exception) { }
            }
        }
    }

    fun shutdown() {
        latestReq.incrementAndGet()
        stopSearch()
        synchronized(this) {
            shutdownLocked("Freed V2 หยุดทำงาน")
        }
    }

    private fun shutdownLocked(statusOnShutdown: String? = null) {
        initialized = false
        searching = false
        if (statusOnShutdown != null && lastStatusSummary.startsWith("Freed V2 พร้อม")) {
            lastStatusSummary = statusOnShutdown
        }
        try {
            writer?.let { send(it, "quit") }
        } catch (_: Exception) { }
        try {
            process?.destroyForcibly()
        } catch (_: Exception) { }
        try {
            readerThread?.interrupt()
        } catch (_: Exception) { }
        process = null
        writer = null
        lineQueue = null
        readerThread = null
        options.clear()
    }

    private fun copyAssetIfPresent(ctx: Context, assetName: String, outName: String = assetName): File? {
        val out = File(ctx.filesDir, outName)
        val appUpdated = appLastUpdateTime(ctx)
        if (out.exists() && out.length() > 0L && (appUpdated == 0L || out.lastModified() >= appUpdated)) {
            return out
        }
        val tmp = File(ctx.filesDir, "$outName.tmp")
        return try {
            ctx.assets.open(assetName).use { input ->
                tmp.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            if (tmp.length() > 0L) {
                if (out.exists()) out.delete()
                if (tmp.renameTo(out)) out else {
                    tmp.delete()
                    null
                }
            } else {
                tmp.delete()
                null
            }
        } catch (_: Exception) {
            try { tmp.delete() } catch (_: Exception) { }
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
        val appUpdated = appLastUpdateTime(ctx)
        if (marker.exists() && (appUpdated == 0L || marker.lastModified() >= appUpdated)) {
            val cachedCount = dir.listFiles()?.count {
                it.name.startsWith("tbc_") && it.name.endsWith(".bin")
            } ?: 0
            val markerText = try { marker.readText().trim() } catch (_: Exception) { "" }
            if (cachedCount >= minFiles && markerText == "ok:$cachedCount") {
                return dir
            }
        }
        return try {
            ctx.assets.open(assetName).use { raw ->
                dir.deleteRecursively()
                dir.mkdirs()
                ZipInputStream(raw.buffered()).use { zis ->
                    val buf = ByteArray(131072)
                    var count = 0
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = File(entry.name).name
                        if (!entry.isDirectory && name.startsWith("tbc_") && name.endsWith(".bin")) {
                            val outFile = File(dir, name)
                            val tmpFile = File(dir, "$name.tmp")
                            tmpFile.outputStream().buffered().use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                            if (outFile.exists()) outFile.delete()
                            check(tmpFile.renameTo(outFile)) { "rename $name failed" }
                            count++
                        }
                        zis.closeEntry()
                    }
                    if (count >= minFiles) {
                        marker.writeText("ok:$count")
                        dir
                    } else {
                        dir.deleteRecursively()
                        null
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "$assetName not available or extract failed", e)
            try { dir.deleteRecursively() } catch (_: Exception) { }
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
        val now = SystemClock.elapsedRealtime()
        if (lastStartFailAtMs > 0L && now - lastStartFailAtMs < 10_000L) {
            return false
        }
        shutdownLocked()
        val ctx = appContext ?: run {
            lastStatusSummary = "Freed ยังไม่ถูก init"
            return false
        }
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libfreed.so")
        if (!bin.exists()) {
            lastStartFailAtMs = now
            lastStatusSummary = "ไม่พบ libfreed.so (ใช้เอนจินสำรอง)"
            Log.w(TAG, "libfreed.so not found at ${bin.absolutePath}")
            return false
        }
        return try {
            val bookFile = copyAssetIfPresent(ctx, "freed_book.dat", "freed_book_v2.mkbook.gz")
                ?: copyAssetIfPresent(ctx, "freed_book.mkbook.gz", "freed_book_v2.mkbook.gz")
            val tbInfo = extractTbDirIfPresent(ctx)

            // Tables are pre-verified with FNV-1a during build; --skip-tb-verify enables instant mmap startup
            val pb = ProcessBuilder(bin.absolutePath, "uci", "--skip-tb-verify")
            pb.directory(ctx.filesDir)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val w = BufferedWriter(OutputStreamWriter(p.outputStream))
            val r = BufferedReader(InputStreamReader(p.inputStream))
            val q = LinkedBlockingQueue<String>()
            val rt = Thread({
                try {
                    while (true) {
                        val line = r.readLine() ?: break
                        q.offer(line)
                    }
                } catch (_: Exception) {
                } finally {
                    q.offer(EOF_SENTINEL)
                }
            }, "FreedUciReader").apply {
                isDaemon = true
                start()
            }

            process = p
            writer = w
            lineQueue = q
            readerThread = rt
            options.clear()

            send(w, "uci")
            var gotUciOk = false
            val uciDeadline = SystemClock.elapsedRealtime() + 5000L
            while (SystemClock.elapsedRealtime() < uciDeadline) {
                val line = pollLine(q, uciDeadline) ?: break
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
                lastStartFailAtMs = SystemClock.elapsedRealtime()
                lastStatusSummary = "Freed V2 ไม่ตอบ uciok (ใช้เอนจินสำรอง)"
                shutdownLocked()
                return false
            }

            // 2 threads avoids tail-latency stalls across Android big.LITTLE cores, and 64 MB Hash avoids LMK.
            val cores = Runtime.getRuntime().availableProcessors()
            val threads = cores.coerceIn(1, 2)
            setOpt(w, "Threads", threads.toString())
            setOpt(w, "Hash", "64")
            if (options.contains("Rules")) {
                setOpt(w, "Rules", "invincible2")
            }
            val bookEnabled = bookFile != null && (options.isEmpty() || options.contains("BookFile"))
            if (bookEnabled && bookFile != null) {
                setOpt(w, "BookFile", bookFile.absolutePath)
                setOpt(w, "BookMode", currentBookMode)
                setOpt(w, "OwnBook", "true")
            }
            if (tbInfo != null && options.contains("ClocklessTbDir")) {
                setOpt(w, "ClocklessTbDir", tbInfo.first.absolutePath)
            }

            send(w, "isready")
            var gotReady = false
            var tbVerifiedReady = false
            val readyDeadline = SystemClock.elapsedRealtime() + 25000L
            while (SystemClock.elapsedRealtime() < readyDeadline) {
                val line = pollLine(q, readyDeadline) ?: break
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
                lastStartFailAtMs = SystemClock.elapsedRealtime()
                lastStatusSummary = "Freed V2 ไม่ตอบ readyok (ใช้เอนจินสำรอง)"
                shutdownLocked()
                return false
            }
            lastStartFailAtMs = 0L
            initialized = true
            val tags = ArrayList<String>(4)
            tags.add("${threads}T")
            // NNUE weights are compiled directly into libfreed.so (arm64-neon / arm64-dotprod)
            tags.add("NNUE")
            if (bookEnabled) tags.add("Book")
            if (tbVerifiedReady && tbInfo != null) tags.add(tbInfo.second)
            lastStatusSummary = "Freed V2 พร้อม (${tags.joinToString(" · ")})"
            Log.i(TAG, lastStatusSummary)
            true
        } catch (e: Exception) {
            lastStartFailAtMs = SystemClock.elapsedRealtime()
            lastStatusSummary = "Freed V2 เริ่มไม่สำเร็จ (ใช้เอนจินสำรอง)"
            Log.e(TAG, "Failed to start Freed UCI", e)
            shutdownLocked()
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

    private fun rebootInBackground() {
        if (!booting.compareAndSet(false, true)) return
        Thread({
            try {
                warmup()
            } finally {
                booting.set(false)
            }
        }, "FreedUciReboot").apply {
            isDaemon = true
            start()
        }
    }

    fun findBestMove(board: Array<IntArray>, isPlayerTurn: Boolean = true, moveTimeMs: Long = 1200L): MakhosEngine.Move? {
        return searchBestMove(board, isPlayerTurn, moveTimeMs)?.move
    }

    fun searchBestMove(board: Array<IntArray>, isPlayerTurn: Boolean = true, moveTimeMs: Long = 1200L): SearchResult? {
        val snap = Array(8) { board[it].copyOf() }
        if (!isReady()) {
            rebootInBackground()
            return null
        }
        val id = latestReq.incrementAndGet()
        stopSearch()
        return synchronized(this) {
            val result =
                if (id == latestReq.get() && isReady()) {
                    runSearchOnce(snap, isPlayerTurn, moveTimeMs, id)
                } else {
                    null
                }
            if (id == latestReq.get() && !isReady()) rebootInBackground()
            result?.takeIf { id == latestReq.get() }
        }
    }

    private fun runSearchOnce(
        board: Array<IntArray>,
        isPlayerTurn: Boolean,
        moveTimeMs: Long,
        reqId: Int
    ): SearchResult? {
        if (!isReady()) return null
        val w = writer ?: return null
        val q = lineQueue ?: return null
        return try {
            // Drain any stale buffered lines so we never read a previous search's bestmove
            q.clear()

            val fen = buildFen(board, isPlayerTurn)
            send(w, "position fen $fen")
            searching = true
            send(w, "go movetime $moveTimeMs")
            if (reqId != latestReq.get()) {
                send(w, "stop")
            }

            // Hard watchdog: send UCI 'stop' if search exceeds budget by >180ms; guard with synchronized(w)
            // so a late watchdog can never send 'stop' into a subsequent search.
            val finished = AtomicBoolean(false)
            val stopFuture = stopWatchdog.schedule({
                try {
                    synchronized(w) {
                        if (!finished.get()) {
                            w.write("stop\n")
                            w.flush()
                        }
                    }
                } catch (_: Exception) { }
            }, moveTimeMs + 180L, TimeUnit.MILLISECONDS)

            var gotReply = false
            var bestMoveToken: String? = null
            var lastScore = 0
            var hasScore = false
            var cpForcedWin = false
            var wdlForcedWin: Boolean? = null
            val deadline = SystemClock.elapsedRealtime() + moveTimeMs + 1400L
            try {
                while (SystemClock.elapsedRealtime() < deadline) {
                    val line = pollLine(q, deadline) ?: break
                    val trimmed = line.trim()
                    if (trimmed.startsWith("info ")) {
                        val isBound = trimmed.contains(" upperbound") || trimmed.contains(" lowerbound")
                        val mateIdx = trimmed.indexOf(" score mate ")
                        if (mateIdx >= 0) {
                            if (!isBound) {
                                val tok = trimmed.substring(mateIdx + 12).trim().split(' ').firstOrNull()
                                tok?.toIntOrNull()?.let { m ->
                                    hasScore = true
                                    if (m > 0) {
                                        lastScore = 500000 - m.coerceAtMost(500)
                                        cpForcedWin = true
                                    } else if (m < 0) {
                                        lastScore = -500000 - m.coerceAtLeast(-500)
                                        cpForcedWin = false
                                    }
                                }
                            }
                        } else if (trimmed.startsWith("info string wdl ")) {
                            val wdl = trimmed.removePrefix("info string wdl ").trim()
                            when (wdl) {
                                "WIN" -> {
                                    hasScore = true
                                    wdlForcedWin = true
                                }
                                "DRAW", "LOSS" -> {
                                    wdlForcedWin = false
                                }
                            }
                        } else if (!isBound) {
                            val cpIdx = trimmed.indexOf(" score cp ")
                            if (cpIdx >= 0) {
                                val tok = trimmed.substring(cpIdx + 10).trim().split(' ').firstOrNull()
                                tok?.toIntOrNull()?.let { cp ->
                                    lastScore = cp
                                    hasScore = true
                                    // Freed V2 official proven-win band (freed_uci.c: score >= 400000 == WDL WIN)
                                    cpForcedWin = (cp >= 400000)
                                }
                            }
                        }
                    } else if (trimmed.startsWith("bestmove ")) {
                        gotReply = true
                        val tok = trimmed.removePrefix("bestmove ").trim().split(' ').firstOrNull()
                        if (!tok.isNullOrEmpty() && tok != "(none)" && tok != "none") {
                            bestMoveToken = tok
                        }
                        break
                    }
                }
            } finally {
                searching = false
                synchronized(w) {
                    finished.set(true)
                }
                stopFuture.cancel(false)
            }

            if (!gotReply) {
                // Timed out or desynced: kill process cleanly so next turn starts fresh
                shutdownLocked("Freed V2 กำลังรีสตาร์ต...")
                return null
            }
            if (reqId != latestReq.get()) return null
            val tok = bestMoveToken ?: return null
            val isForcedWin = wdlForcedWin ?: cpForcedWin
            val finalScore = if (wdlForcedWin == true) maxOf(lastScore, 400000) else lastScore

            val isCapture = tok.contains('x') || tok.contains('X')
            val rawParts = tok.split('-', 'x', 'X')
            val parts = rawParts.mapNotNull { it.toIntOrNull() }
            if (parts.size != rawParts.size || parts.size < 2 || parts.any { it !in 1..32 }) {
                Log.w(TAG, "Freed malformed bestmove '$tok' for fen=$fen")
                return null
            }

            val path = parts.map { sqToRC(it) }
            val fromSq = path.first()
            val toSq = path.last()
            val parsedCaptures = ArrayList<Pair<Int, Int>>()
            val capturedSet = HashSet<Pair<Int, Int>>()
            if (isCapture) {
                for (i in 0 until path.size - 1) {
                    val (r1, c1) = path[i]
                    val (r2, c2) = path[i + 1]
                    val dr = Integer.signum(r2 - r1)
                    val dc = Integer.signum(c2 - c1)
                    var cr = r1 + dr
                    var cc = c1 + dc
                    while (cr != r2 && cc != c2) {
                        val cur = cr to cc
                        if (cur != fromSq && !capturedSet.contains(cur) && board[cr][cc] != MakhosEngine.EMPTY) {
                            parsedCaptures.add(cur)
                            capturedSet.add(cur)
                            break
                        }
                        cr += dr
                        cc += dc
                    }
                }
            }

            // Cross-check against legal moves so short multi-capture tokens or desynced moves never slip through
            val legalMoves = generateLegalMoves(board, isPlayerTurn)
            val candidates = legalMoves.filter {
                it.fromRow == fromSq.first && it.fromCol == fromSq.second &&
                    it.toRow == toSq.first && it.toCol == toSq.second
            }
            val matched = when {
                candidates.isEmpty() -> {
                    Log.w(TAG, "Freed illegal bestmove '$tok' for fen=$fen")
                    return null
                }
                candidates.size == 1 -> candidates[0]
                else -> {
                    val parsedSet = parsedCaptures.toSet()
                    candidates.firstOrNull { it.captures.toSet() == parsedSet }
                        ?: run {
                            Log.w(TAG, "Freed ambiguous bestmove '$tok' for fen=$fen")
                            return null
                        }
                }
            }

            val fullPath = matched.captures.isEmpty() || path.size == matched.captures.size + 1
            val move = MakhosEngine.Move(
                fromRow = matched.fromRow,
                fromCol = matched.fromCol,
                toRow = matched.toRow,
                toCol = matched.toCol,
                captures = matched.captures,
                score = finalScore,
                path = if (fullPath) path else matched.path
            )
            SearchResult(move = move, hasScore = hasScore, isForcedWin = isForcedWin)
        } catch (e: Exception) {
            Log.e(TAG, "Freed UCI search error", e)
            shutdownLocked("Freed V2 กำลังรีสตาร์ต...")
            null
        }
    }

    private fun generateLegalMoves(board: Array<IntArray>, isPlayer: Boolean): List<MakhosEngine.Move> {
        val captures = ArrayList<MakhosEngine.Move>()
        val dirs = if (isPlayer) {
            arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
        } else {
            arrayOf(1 to -1, 1 to 1, -1 to -1, -1 to 1)
        }
        val promoRow = if (isPlayer) 0 else 7
        fun isOwn(p: Int) = if (isPlayer) (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) else (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING)
        fun isEnemy(p: Int) = if (isPlayer) (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) else (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING)
        fun isKingPiece(p: Int) = (p == MakhosEngine.P_KING || p == MakhosEngine.O_KING)

        fun dfsJumps(
            fromR: Int,
            fromC: Int,
            r: Int,
            c: Int,
            king: Boolean,
            path: MutableList<Pair<Int, Int>>,
            caps: MutableList<Pair<Int, Int>>,
            capSet: MutableSet<Int>
        ) {
            var extended = false
            val dEnd = if (king) 3 else 1
            for (d in 0..dEnd) {
                val dr = dirs[d].first
                val dc = dirs[d].second
                var nr = r + dr
                var nc = c + dc
                if (king) {
                    while (nr in 0..7 && nc in 0..7 && (board[nr][nc] == MakhosEngine.EMPTY || (nr == fromR && nc == fromC))) {
                        nr += dr
                        nc += dc
                    }
                }
                if (nr !in 0..7 || nc !in 0..7) continue
                if (!isEnemy(board[nr][nc])) continue
                val capKey = nr * 8 + nc
                if (capSet.contains(capKey)) continue
                val lr = nr + dr
                val lc = nc + dc
                if (lr !in 0..7 || lc !in 0..7) continue
                val land = board[lr][lc]
                if (land != MakhosEngine.EMPTY && !(lr == fromR && lc == fromC)) continue

                extended = true
                path.add(lr to lc)
                caps.add(nr to nc)
                capSet.add(capKey)
                val promoted = !king && lr == promoRow
                if (promoted) {
                    captures.add(
                        MakhosEngine.Move(fromR, fromC, lr, lc, ArrayList(caps), 0, ArrayList(path))
                    )
                } else {
                    dfsJumps(fromR, fromC, lr, lc, king, path, caps, capSet)
                }
                capSet.remove(capKey)
                caps.removeAt(caps.size - 1)
                path.removeAt(path.size - 1)
            }
            if (!extended && caps.isNotEmpty()) {
                captures.add(
                    MakhosEngine.Move(fromR, fromC, r, c, ArrayList(caps), 0, ArrayList(path))
                )
            }
        }

        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if (isOwn(p)) {
                    dfsJumps(r, c, r, c, isKingPiece(p), mutableListOf(r to c), mutableListOf(), HashSet())
                }
            }
        }
        if (captures.isNotEmpty()) return captures

        val quiets = ArrayList<MakhosEngine.Move>()
        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c]
                if (!isOwn(p)) continue
                val king = isKingPiece(p)
                val dEnd = if (king) 3 else 1
                for (d in 0..dEnd) {
                    val dr = dirs[d].first
                    val dc = dirs[d].second
                    var nr = r + dr
                    var nc = c + dc
                    while (nr in 0..7 && nc in 0..7 && board[nr][nc] == MakhosEngine.EMPTY) {
                        quiets.add(
                            MakhosEngine.Move(r, c, nr, nc, emptyList(), 0, listOf(r to c, nr to nc))
                        )
                        if (!king) break
                        nr += dr
                        nc += dc
                    }
                }
            }
        }
        return quiets
    }
}
