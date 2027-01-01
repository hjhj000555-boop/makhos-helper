package com.example.makhoshelper.engine

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

object FreedUciEngine {
    private const val TAG = "FreedUci"
    private const val EOF_SENTINEL = "__FREED_EOF__"
    private const val INTERRUPTED_SENTINEL = "__FREED_INTERRUPTED__"
    private const val SEARCH_CACHE_MAX = 64
    private const val PONDER_CACHE_MAX = 48
    private const val NNUE_FILE_NAME = "freed_v3_0d8f04a8.mknnue"

    private data class PonderEntry(
        val result: SearchResult,
        val budgetMs: Long
    )

    data class SearchResult(
        val move: MakhosEngine.Move,
        val hasScore: Boolean,
        val isForcedWin: Boolean,
        val evalCp: Int = 0,
        val isBookHit: Boolean = false,
        val isTbHit: Boolean = false,
        val wdlOutcome: String? = null,
        val depth: Int = 0,
        val dtmPlies: Int = 0,
        val isPonderHit: Boolean = false,
        val isForcedSingle: Boolean = false,
        val pvOppMove: String? = null,
        val rootCandidates: List<String> = emptyList()
    )

    data class RootComplexity(
        val legalCount: Int,
        val isCapture: Boolean,
        val maxCaptures: Int,
        val hasPromoMove: Boolean,
        val oppHasThreat: Boolean
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    private var lineQueue: LinkedBlockingQueue<String>? = null
    private var readerThread: Thread? = null
    @Volatile private var initialized = false
    @Volatile private var searching = false
    @Volatile private var activeSearchReq = 0
    @Volatile private var activeIsPlayerTurn = false
    @Volatile private var pendingNewGame = false
    @Volatile private var ttDirty = false
    private val playerSearchCount = AtomicInteger(0)

    // Legal-move history tracker for repetition & 80-ply draw-clock awareness
    private val historyLock = Any()
    private var histBaseFen: String? = null
    private var histLastBoard: Array<IntArray>? = null
    private var histLastTurn: Boolean? = null
    private val histMoves = ArrayList<String>()
    private val histFenCounts = HashMap<String, Int>()
    private val reqLock = Any()
    private var latestKey: String? = null
    private var doneKey: String? = null
    private var doneResult: SearchResult? = null
    private var doneAtMs = 0L
    private val options = HashSet<String>()
    @Volatile private var currentBookMode = "safe"
    private var appliedBookMode = ""
    @Volatile private var currentPlayStyle = "fast"
    private var appliedPlayStyle = ""
    @Volatile private var lastPvAfterOurBoard: Array<IntArray>? = null
    @Volatile private var lastPvOppToken: String? = null
    @Volatile private var lastStatusSummary = "กำลังเตรียม Freed V3..."
    @Volatile private var lastStartFailAtMs = 0L
    private val booting = AtomicBoolean(false)
    private val latestReq = AtomicInteger(0)
    private val stopWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "FreedUciWatchdog").apply { isDaemon = true }
    }
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FreedUciControl").apply { isDaemon = true }
    }
    private val searchCache = object : LinkedHashMap<String, SearchResult>(SEARCH_CACHE_MAX + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SearchResult>?): Boolean =
            size > SEARCH_CACHE_MAX
    }
    private val ponderCache = object : LinkedHashMap<String, PonderEntry>(PONDER_CACHE_MAX + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PonderEntry>?): Boolean =
            size > PONDER_CACHE_MAX
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getStatusSummary(): String = lastStatusSummary

    fun isReady(): Boolean = initialized && process?.isAlive == true

    private fun getCachedResult(key: String): SearchResult? = synchronized(searchCache) {
        searchCache[key]
    }

    private fun putCachedResult(key: String, value: SearchResult) = synchronized(searchCache) {
        searchCache[key] = value
    }

    private fun ponderCacheKey(fen: String, mode: String, playStyle: String, historyTag: String): String =
        if (historyTag.isEmpty()) "$fen|$mode|$playStyle" else "$fen|$mode|$playStyle|$historyTag"

    private fun getPonderCachedResult(
        fen: String,
        mode: String,
        playStyle: String,
        historyTag: String,
        minBudgetMs: Long
    ): SearchResult? =
        synchronized(searchCache) {
            val entry = ponderCache[ponderCacheKey(fen, mode, playStyle, historyTag)]
            if (entry == null) {
                null
            } else {
                val ok = entry.result.isForcedWin ||
                    entry.result.isTbHit ||
                    entry.result.isBookHit ||
                    entry.budgetMs >= (minBudgetMs * 7L) / 10L
                if (ok) entry.result.copy(isPonderHit = true) else null
            }
        }

    private fun getPonderCachedBudgetMs(
        fen: String,
        mode: String,
        playStyle: String,
        historyTag: String
    ): Long = synchronized(searchCache) {
        ponderCache[ponderCacheKey(fen, mode, playStyle, historyTag)]?.budgetMs ?: 0L
    }

    private fun putPonderCachedResult(
        fen: String,
        mode: String,
        playStyle: String,
        historyTag: String,
        entry: PonderEntry
    ) =
        synchronized(searchCache) {
            val key = ponderCacheKey(fen, mode, playStyle, historyTag)
            val existing = ponderCache[key]
            if (existing == null || entry.budgetMs >= existing.budgetMs || entry.result.isForcedWin || entry.result.isTbHit) {
                ponderCache[key] = entry
            }
        }

    private fun clearSearchCache() = synchronized(searchCache) {
        searchCache.clear()
        ponderCache.clear()
    }

    fun stopSearch() {
        synchronized(reqLock) {
            latestKey = null
            latestReq.incrementAndGet()
            stopSearchInternal()
        }
    }

    /**
     * Non-blocking abort for background opponent-turn pondering: sends UCI 'stop' outside synchronized(this)
     * as soon as our turn begins so the worker never stalls waiting for a ponder search to expire.
     */
    fun abortPonderAsync() {
        synchronized(reqLock) {
            if (playerSearchCount.get() > 0) return
            val isPonderKey = latestKey?.startsWith("PONDER|") == true
            if (!isPonderKey && !(searching && !activeIsPlayerTurn)) return
            latestKey = null
            latestReq.incrementAndGet()
            stopSearchInternal(onlyIfPonder = true)
        }
    }

    private fun stopSearchInternal(expectedReq: Int = 0, onlyIfPonder: Boolean = false) {
        val w = writer ?: return
        try {
            synchronized(w) {
                if (searching &&
                    (!onlyIfPonder || !activeIsPlayerTurn) &&
                    (expectedReq == 0 || activeSearchReq == expectedReq)
                ) {
                    w.write("stop\n")
                    w.flush()
                }
            }
        } catch (_: Exception) { }
    }

    @Volatile private var bootStartedAtMs = 0L
    @Volatile private var skipExternalTb = false
    @Volatile private var activeTbTag = "TB5"
    @Volatile private var lastTb6Diag = ""

    fun isBooting(): Boolean {
        val t = bootStartedAtMs
        return t > 0L && SystemClock.elapsedRealtime() - t < 65_000L
    }

    fun getActiveTbTag(): String = activeTbTag

    @Synchronized
    fun warmup(): Boolean {
        if (isReady()) return true
        bootStartedAtMs = SystemClock.elapsedRealtime()
        return try {
            ensureStarted()
        } finally {
            bootStartedAtMs = 0L
        }
    }

    private fun appLastUpdateTime(ctx: Context): Long {
        return try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
    }

    private fun pollLineRaw(q: LinkedBlockingQueue<String>, deadlineElapsedMs: Long): String? {
        val rem = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (rem <= 0L) return null
        return try {
            q.poll(rem, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            INTERRUPTED_SENTINEL
        }
    }

    private fun pollLine(q: LinkedBlockingQueue<String>, deadlineElapsedMs: Long): String? {
        val line = pollLineRaw(q, deadlineElapsedMs)
        return if (line == null || line == EOF_SENTINEL || line == INTERRUPTED_SENTINEL) null else line
    }

    fun newGame() {
        resetHistory()
        synchronized(reqLock) {
            latestKey = null
            latestReq.incrementAndGet()
            stopSearchInternal()
        }
        clearSearchCache()
        if (ttDirty && initialized && process?.isAlive == true) {
            pendingNewGame = true
            controlExecutor.execute { newGameBlocking() }
        } else {
            pendingNewGame = false
        }
    }

    fun resetHistory() {
        synchronized(historyLock) {
            histBaseFen = null
            histLastBoard = null
            histLastTurn = null
            histMoves.clear()
            histFenCounts.clear()
        }
        lastPvAfterOurBoard = null
        lastPvOppToken = null
    }

    private fun flushNewGameLocked(w: BufferedWriter, q: LinkedBlockingQueue<String>): Boolean {
        if (!pendingNewGame) return true
        q.clear()
        send(w, "ucinewgame")
        if (options.contains("BookSeed")) {
            setOpt(w, "BookSeed", nextBookSeed().toString())
        }
        send(w, "isready")
        val deadline = SystemClock.elapsedRealtime() + 4000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val line = pollLine(q, deadline) ?: break
            if (line.trim() == "readyok") {
                pendingNewGame = false
                ttDirty = false
                return true
            }
        }
        return false
    }

    private fun newGameBlocking() {
        var needsReboot = false
        synchronized(this) {
            if (!pendingNewGame) return
            doneKey = null
            doneResult = null
            doneAtMs = 0L
            val w = writer ?: return
            val q = lineQueue ?: return
            if (!initialized || process?.isAlive != true) return
            try {
                if (flushNewGameLocked(w, q)) return
                shutdownLocked("Freed V3 กำลังรีสตาร์ต...")
                needsReboot = true
            } catch (_: Exception) {
                shutdownLocked("Freed V3 กำลังรีสตาร์ต...")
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
        if (clean != currentBookMode) {
            currentBookMode = clean
            abortPonderAsync()
            synchronized(searchCache) {
                ponderCache.clear()
            }
        }
    }

    fun setPlayStyle(style: String) {
        val clean = when (style) {
            "fast", "trap", "balanced" -> style
            else -> "fast"
        }
        if (clean != currentPlayStyle) {
            currentPlayStyle = clean
            abortPonderAsync()
            synchronized(searchCache) {
                ponderCache.clear()
            }
        }
    }

    fun shutdown() {
        synchronized(reqLock) {
            latestKey = null
            latestReq.incrementAndGet()
            stopSearchInternal()
        }
        clearSearchCache()
        controlExecutor.execute {
            synchronized(this) {
                shutdownLocked("Freed V3 หยุดทำงาน")
            }
        }
    }

    private fun shutdownLocked(statusOnShutdown: String? = null) {
        initialized = false
        searching = false
        activeSearchReq = 0
        pendingNewGame = false
        ttDirty = false
        appliedBookMode = ""
        appliedPlayStyle = ""
        lastPvAfterOurBoard = null
        lastPvOppToken = null
        doneKey = null
        doneResult = null
        doneAtMs = 0L
        clearSearchCache()
        if (statusOnShutdown != null && lastStatusSummary.startsWith("Freed ")) {
            lastStatusSummary = statusOnShutdown
        }
        try {
            writer?.let { send(it, "quit") }
        } catch (_: Exception) { }
        try { writer?.close() } catch (_: Exception) { }
        try { process?.inputStream?.close() } catch (_: Exception) { }
        try { process?.errorStream?.close() } catch (_: Exception) { }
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

    private fun nextBookSeed(): Int {
        val mixed = System.nanoTime() xor (SystemClock.elapsedRealtime() shl 17)
        val seed = (mixed xor (mixed ushr 32)).toInt() and 0x7FFFFFFF
        return if (seed == 0) 1 else seed
    }

    private fun extractTbDirIfPresent(ctx: Context): Pair<File, String>? {
        // Optional external Clockless TB2-TB6 directory (no APK bloat if absent)
        try {
            if (!skipExternalTb) {
                val roots = ArrayList<File>(2)
                ctx.getExternalFilesDir(null)?.let { roots.add(it) }
                val directExt = File("/storage/emulated/0/Android/data/${ctx.packageName}/files")
                if (roots.none { it.absolutePath == directExt.absolutePath }) {
                    roots.add(directExt)
                }
                var bestDiag = "NO6:noDir"
                for (root in roots) {
                    val extTb6 = File(root, "tb6")
                    val listed = extTb6.listFiles { f -> f.isFile && f.name.startsWith("tbc_") && f.name.endsWith(".bin") }
                    val cnt6 = listed?.size ?: -1
                    if (cnt6 >= 80) {
                        lastTb6Diag = ""
                        return extTb6 to "TB6"
                    }
                    if (extTb6.exists()) {
                        bestDiag = "NO6:cnt=$cnt6,r=${extTb6.canRead()}"
                    }
                }
                lastTb6Diag = bestDiag
            }
        } catch (e: Exception) {
            lastTb6Diag = "NO6:ex=${e.javaClass.simpleName}"
        }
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
            // Freed V3 ships NNUE weights as an external SHA-256 pinned .mknnue; without it every search ends in "bestmove (none)"
            val nnueFile = copyAssetIfPresent(ctx, "freed_nnue.dat", NNUE_FILE_NAME)
                ?: copyAssetIfPresent(ctx, "model.mknnue", NNUE_FILE_NAME)

            // Tables are pre-verified with FNV-1a during build; --skip-tb-verify MUST precede 'uci' for instant mmap startup
            val pb = ProcessBuilder(bin.absolutePath, "--skip-tb-verify", "uci")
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
                lastStartFailAtMs = if (Thread.currentThread().isInterrupted) 0L else SystemClock.elapsedRealtime()
                lastStatusSummary = "Freed V3 ไม่ตอบ uciok (ใช้เอนจินสำรอง)"
                shutdownLocked()
                return false
            }

            // 2..4 Lazy SMP threads; 256 MB Hash on 8 GB RAM, 128 MB on 4-6 GB, 64 MB below.
            val threads = searchThreads()
            val hashMb = optimalHashMb(ctx)
            setOpt(w, "Threads", threads.toString())
            setOpt(w, "Hash", hashMb.toString())
            if (options.contains("Rules")) {
                setOpt(w, "Rules", "invincible2")
            }
            if (options.contains("PlayStyle")) {
                val initStyle = currentPlayStyle
                setOpt(w, "PlayStyle", initStyle)
                appliedPlayStyle = initStyle
            } else {
                appliedPlayStyle = ""
            }
            val nnueRequired = options.contains("NnueFile")
            if (nnueRequired && nnueFile == null) {
                lastStartFailAtMs = SystemClock.elapsedRealtime()
                lastStatusSummary = "ไม่พบโมเดล NNUE (ใช้เอนจินสำรอง)"
                shutdownLocked()
                return false
            }
            if (nnueFile != null && nnueRequired) {
                setOpt(w, "NnueFile", nnueFile.absolutePath)
            }
            val bookEnabled = bookFile != null && (options.isEmpty() || options.contains("BookFile"))
            if (bookEnabled && bookFile != null) {
                val initMode = currentBookMode
                setOpt(w, "BookFile", bookFile.absolutePath)
                setOpt(w, "BookMode", initMode)
                if (options.contains("BookSeed")) {
                    setOpt(w, "BookSeed", nextBookSeed().toString())
                }
                setOpt(w, "OwnBook", "true")
                appliedBookMode = initMode
            } else {
                appliedBookMode = ""
            }
            if (tbInfo != null && options.contains("ClocklessTbDir")) {
                setOpt(w, "ClocklessTbDir", tbInfo.first.absolutePath)
            }

            send(w, "isready")
            var gotReady = false
            var tbVerifiedReady = false
            var verifiedTbMax = 0
            var nnueVerified = !nnueRequired
            var nnueFailed = false
            val readyStartMs = SystemClock.elapsedRealtime()
            val readyDeadline = readyStartMs + if (tbInfo?.second == "TB6") 60_000L else 25_000L
            while (SystemClock.elapsedRealtime() < readyDeadline) {
                val line = pollLine(q, readyDeadline) ?: break
                val trimmed = line.trim()
                if (tbInfo?.second == "TB6") {
                    if (trimmed.contains("tb6 fallback")) {
                        val detail = trimmed.substringAfter("tb6 fallback").trim().ifEmpty { "fb" }
                        lastTb6Diag = "TB6:$detail"
                    } else if (trimmed.contains("clockless TB") && trimmed.contains("failed")) {
                        lastTb6Diag = "TB6:" + trimmed.substringAfter("clockless TB").trim().take(32)
                    }
                }
                if (trimmed.contains("clockless TB") && trimmed.contains("ready")) {
                    tbVerifiedReady = true
                    verifiedTbMax = when {
                        trimmed.contains("TB2-6") -> 6
                        trimmed.contains("TB2-5") -> 5
                        else -> 0
                    }
                }
                if (trimmed.contains("nnue loaded")) {
                    nnueVerified = true
                } else if (trimmed.contains("NNUE load failed") || trimmed.contains("NNUE build requires")) {
                    nnueFailed = true
                }
                if (trimmed == "readyok") {
                    gotReady = true
                    break
                }
            }
            if (tbInfo?.second == "TB6" && (!gotReady || !tbVerifiedReady) && !Thread.currentThread().isInterrupted) {
                if (lastTb6Diag.isEmpty()) {
                    val elapsedS = (SystemClock.elapsedRealtime() - readyStartMs) / 1000L
                    val exCode = try { p.exitValue() } catch (_: Exception) { -1 }
                    lastTb6Diag = "TB6:r=$gotReady,v=$tbVerifiedReady,ex=$exCode,${elapsedS}s"
                }
                Log.w(TAG, "External TB6 failed to load ($lastTb6Diag); falling back to bundled TB5")
                skipExternalTb = true
                shutdownLocked()
                return ensureStarted()
            }
            if (!gotReady) {
                lastStartFailAtMs = if (Thread.currentThread().isInterrupted) 0L else SystemClock.elapsedRealtime()
                lastStatusSummary = "Freed V3 ไม่ตอบ readyok (ใช้เอนจินสำรอง)"
                shutdownLocked()
                return false
            }
            if (nnueFailed || !nnueVerified) {
                lastStartFailAtMs = SystemClock.elapsedRealtime()
                lastStatusSummary = "Freed V3 โหลด NNUE ไม่สำเร็จ (ใช้เอนจินสำรอง)"
                Log.w(TAG, "NNUE not verified (failed=$nnueFailed)")
                shutdownLocked()
                return false
            }
            lastStartFailAtMs = 0L
            ttDirty = false
            initialized = true
            val tags = ArrayList<String>(5)
            tags.add("${threads}T")
            tags.add("${hashMb}MB")
            // MKNNUE9 weights are loaded from the bundled, SHA-256 pinned freed_nnue.dat
            tags.add("NNUE")
            if (bookEnabled) tags.add("Book")
            if (tbVerifiedReady && tbInfo != null) {
                val realTbTag = when (verifiedTbMax) {
                    6 -> "TB6"
                    5 -> "TB5"
                    else -> tbInfo.second
                }
                activeTbTag = realTbTag
                tags.add(realTbTag)
            } else {
                activeTbTag = "TB"
                if (tbInfo != null && options.contains("ClocklessTbDir")) {
                    Log.w(TAG, "Clockless TB not verified ready: ${tbInfo.first.absolutePath}")
                }
            }
            lastStatusSummary = if (activeTbTag != "TB6" && lastTb6Diag.isNotEmpty()) {
                "[$lastTb6Diag] (${tags.joinToString("·")})"
            } else {
                "Freed V3 พร้อม (${tags.joinToString(" · ")})"
            }
            Log.i(TAG, lastStatusSummary)
            true
        } catch (e: Exception) {
            lastStartFailAtMs = if (Thread.currentThread().isInterrupted) 0L else SystemClock.elapsedRealtime()
            lastStatusSummary = "Freed V3 เริ่มไม่สำเร็จ (ใช้เอนจินสำรอง)"
            Log.e(TAG, "Failed to start Freed UCI", e)
            shutdownLocked()
            false
        }
    }

    private fun optimalHashMb(ctx: Context): Int {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            // 256 MB on 8 GB+ RAM (doubles TT retention for deep Ponder + 6-8 piece endgames), 128 MB on 4-6 GB RAM, 64 MB below
            when {
                mi.totalMem >= 6_500_000_000L -> 256
                mi.totalMem >= 3_200_000_000L -> 128
                else -> 64
            }
        } catch (_: Exception) {
            64
        }
    }

    private fun searchThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        val maxFreqs = (0 until cores).mapNotNull { i ->
            try {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            } catch (_: Exception) {
                null
            }
        }
        val slowest = maxFreqs.minOrNull() ?: 0L
        val fast = maxFreqs.count { it > slowest }
        // On 1+3+4 CPUs use the 4 fast cores; on 2+6 octa-core CPUs Lazy SMP benefits from 4 threads
        val usable = if (fast >= 3) fast else cores
        return usable.coerceIn(2, 4).coerceAtMost(cores)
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

    private fun rcToSq(r: Int, c: Int): Int = r * 4 + c / 2 + 1

    private fun boardsEqual(a: Array<IntArray>, b: Array<IntArray>): Boolean {
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1 && a[r][c] != b[r][c]) return false
            }
        }
        return true
    }

    private fun applyMove(board: Array<IntArray>, m: MakhosEngine.Move, isPlayerTurn: Boolean): Array<IntArray> {
        val next = Array(8) { board[it].copyOf() }
        val moving = next[m.fromRow][m.fromCol]
        next[m.fromRow][m.fromCol] = MakhosEngine.EMPTY
        for ((cr, cc) in m.captures) {
            next[cr][cc] = MakhosEngine.EMPTY
        }
        val promoRow = if (isPlayerTurn) 0 else 7
        val placed = when {
            isPlayerTurn && moving == MakhosEngine.P_MAN && m.toRow == promoRow -> MakhosEngine.P_KING
            !isPlayerTurn && moving == MakhosEngine.O_MAN && m.toRow == promoRow -> MakhosEngine.O_KING
            else -> moving
        }
        next[m.toRow][m.toCol] = placed
        return next
    }

    private fun formatUciMove(m: MakhosEngine.Move): String {
        val sep = if (m.captures.isNotEmpty()) "x" else "-"
        return if (m.path.size >= 2) {
            m.path.joinToString(sep) { rcToSq(it.first, it.second).toString() }
        } else {
            "${rcToSq(m.fromRow, m.fromCol)}$sep${rcToSq(m.toRow, m.toCol)}"
        }
    }

    private data class PositionState(
        val positionCmd: String,
        val historySensitive: Boolean,
        val historyTag: String
    )

    private fun countPieces(board: Array<IntArray>): Int {
        var n = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1 && board[r][c] != MakhosEngine.EMPTY) n++
            }
        }
        return n
    }

    private fun isQuietKingMove(board: Array<IntArray>, m: MakhosEngine.Move): Boolean {
        if (m.captures.isNotEmpty()) return false
        val p = board[m.fromRow][m.fromCol]
        return p == MakhosEngine.P_KING || p == MakhosEngine.O_KING
    }

    private fun occupancyMasksLong(board: Array<IntArray>): Long {
        var mine = 0
        var opp = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val bit = 1 shl (r * 4 + c / 2)
                when (board[r][c]) {
                    MakhosEngine.P_MAN, MakhosEngine.P_KING -> mine = mine or bit
                    MakhosEngine.O_MAN, MakhosEngine.O_KING -> opp = opp or bit
                }
            }
        }
        return (mine.toLong() and 0xFFFFFFFFL) or ((opp.toLong() and 0xFFFFFFFFL) shl 32)
    }

    /**
     * Exact rule-driven King propagator: finds whether occupancy masks ([mineMask], [oppMask]) are
     * reachable from [prev] by 0, 1, or up to [maxPlies] legal moves and all matching continuations
     * agree on the exact resulting 8x8 piece/King grid. Immediately purges captured Kings and tracks
     * promotions without visual delay or dead-King ghosting.
     */
    fun reconcileBoardFromBaseline(
        prev: Array<IntArray>,
        prevIsPlayerTurn: Boolean,
        mineMask: Int,
        oppMask: Int,
        maxPlies: Int = 2
    ): Array<IntArray>? {
        val targetMasks = (mineMask.toLong() and 0xFFFFFFFFL) or ((oppMask.toLong() and 0xFFFFFFFFL) shl 32)
        if (occupancyMasksLong(prev) == targetMasks) {
            return Array(8) { prev[it].copyOf() }
        }
        var matched: Array<IntArray>? = null
        val firstMoves = generateLegalMoves(prev, prevIsPlayerTurn)
        for (m1 in firstMoves) {
            val after1 = applyMove(prev, m1, prevIsPlayerTurn)
            if (occupancyMasksLong(after1) == targetMasks) {
                val cur = matched
                if (cur == null) {
                    matched = after1
                } else if (!boardsEqual(cur, after1)) {
                    return null
                }
            }
        }
        if (matched != null) return matched
        if (maxPlies < 2) return null
        for (m1 in firstMoves) {
            val mid = applyMove(prev, m1, prevIsPlayerTurn)
            val secondMoves = generateLegalMoves(mid, !prevIsPlayerTurn)
            for (m2 in secondMoves) {
                val after2 = applyMove(mid, m2, !prevIsPlayerTurn)
                if (occupancyMasksLong(after2) == targetMasks) {
                    val cur = matched
                    if (cur == null) {
                        matched = after2
                    } else if (!boardsEqual(cur, after2)) {
                        return null
                    }
                }
            }
        }
        return matched
    }

    fun matchesLegalOccupancy(
        prev: Array<IntArray>,
        prevIsPlayerTurn: Boolean,
        mineMask: Int,
        oppMask: Int,
        maxPlies: Int = 2
    ): Boolean = reconcileBoardFromBaseline(prev, prevIsPlayerTurn, mineMask, oppMask, maxPlies) != null

    fun inspectRootComplexity(board: Array<IntArray>, isPlayerTurn: Boolean = true): RootComplexity {
        val legal = generateLegalMoves(board, isPlayerTurn)
        if (legal.isEmpty()) {
            return RootComplexity(
                legalCount = 0,
                isCapture = false,
                maxCaptures = 0,
                hasPromoMove = false,
                oppHasThreat = false
            )
        }
        val promoRow = if (isPlayerTurn) 0 else 7
        val manCode = if (isPlayerTurn) MakhosEngine.P_MAN else MakhosEngine.O_MAN
        var maxCap = 0
        var hasPromo = false
        for (m in legal) {
            if (m.captures.size > maxCap) maxCap = m.captures.size
            if (!hasPromo && board[m.fromRow][m.fromCol] == manCode && m.toRow == promoRow) {
                hasPromo = true
            }
        }
        val oppMoves = generateLegalMoves(board, !isPlayerTurn)
        val oppPromoRow = if (isPlayerTurn) 7 else 0
        val oppManCode = if (isPlayerTurn) MakhosEngine.O_MAN else MakhosEngine.P_MAN
        val oppThreat = oppMoves.any { m ->
            m.captures.isNotEmpty() || (board[m.fromRow][m.fromCol] == oppManCode && m.toRow == oppPromoRow)
        }
        return RootComplexity(
            legalCount = legal.size,
            isCapture = maxCap > 0,
            maxCaptures = maxCap,
            hasPromoMove = hasPromo,
            oppHasThreat = oppThreat
        )
    }

    /**
     * Finds a two-ply continuation (side-to-move move, then the opposite side's reply) that turns
     * [prev] into [target]; used when the ponder frame between our move and the reply was missed.
     */
    private fun findTwoPlyBridge(
        prev: Array<IntArray>,
        prevTurn: Boolean,
        target: Array<IntArray>
    ): Pair<MakhosEngine.Move, MakhosEngine.Move>? {
        for (m1 in generateLegalMoves(prev, prevTurn)) {
            val mid = applyMove(prev, m1, prevTurn)
            for (m2 in generateLegalMoves(mid, !prevTurn)) {
                if (boardsEqual(applyMove(mid, m2, !prevTurn), target)) return m1 to m2
            }
        }
        return null
    }

    /**
     * True when [next] is reachable from [prev] by exactly one legal move of the side to move
     * ([maxPlies] = 1) or by an alternating sequence of up to [maxPlies] legal moves (1..2),
     * or when nothing changed at all. Used by the overlay as a legal-transition sanity filter so a
     * mid-animation frame is never searched.
     */
    fun isLegalTransition(
        prev: Array<IntArray>,
        prevIsPlayerTurn: Boolean,
        next: Array<IntArray>,
        maxPlies: Int = 1
    ): Boolean {
        if (boardsEqual(prev, next)) return true
        val first = generateLegalMoves(prev, prevIsPlayerTurn)
        for (m in first) {
            val after = applyMove(prev, m, prevIsPlayerTurn)
            if (boardsEqual(after, next)) return true
        }
        if (maxPlies >= 2) return findTwoPlyBridge(prev, prevIsPlayerTurn, next) != null
        return false
    }

    /**
     * Tracks legal move history for repetition and 80-ply draw avoidance.
     * Appends a move ONLY when the new board matches an exact legal move from the previous board;
     * otherwise resets cleanly to a fresh FEN so a missed frame never corrupts history.
     */
    private fun syncAndBuildPosition(board: Array<IntArray>, isPlayerTurn: Boolean, currentFen: String): PositionState {
        synchronized(historyLock) {
            val prevBoard = histLastBoard
            val prevTurn = histLastTurn
            val baseFen = histBaseFen
            if (prevBoard != null && prevTurn != null && baseFen != null) {
                if (prevTurn == isPlayerTurn && boardsEqual(board, prevBoard)) {
                    val cmd = if (histMoves.isEmpty()) "position fen $baseFen" else "position fen $baseFen moves ${histMoves.joinToString(" ")}"
                    val repCount = histFenCounts[currentFen] ?: 1
                    val tag = if (histMoves.isEmpty()) "" else "H:$cmd"
                    return PositionState(cmd, repCount > 1 || histMoves.size >= 50, tag)
                }
                if (prevTurn == isPlayerTurn && histMoves.size < 78) {
                    // Missed the in-between ply (e.g. no ponder frame): bridge two plies so quiet King shuffles
                    // still feed the repetition / 80-ply draw clock instead of silently resetting it.
                    val bridge = findTwoPlyBridge(prevBoard, prevTurn, board)
                    if (bridge != null) {
                        val (m1, m2) = bridge
                        val mid = applyMove(prevBoard, m1, prevTurn)
                        if (isQuietKingMove(prevBoard, m1) && isQuietKingMove(mid, m2)) {
                            val midFen = buildFen(mid, !prevTurn)
                            histMoves.add(formatUciMove(m1))
                            histMoves.add(formatUciMove(m2))
                            histFenCounts[midFen] = (histFenCounts[midFen] ?: 0) + 1
                            val newCount = (histFenCounts[currentFen] ?: 0) + 1
                            histFenCounts[currentFen] = newCount
                            histLastBoard = Array(8) { board[it].copyOf() }
                            histLastTurn = isPlayerTurn
                            val cmd = "position fen $baseFen moves ${histMoves.joinToString(" ")}"
                            return PositionState(cmd, newCount > 1 || histMoves.size >= 40, "H:$cmd")
                        }
                        histBaseFen = currentFen
                        histLastBoard = Array(8) { board[it].copyOf() }
                        histLastTurn = isPlayerTurn
                        histMoves.clear()
                        histFenCounts.clear()
                        histFenCounts[currentFen] = 1
                        return PositionState("position fen $currentFen", false, "")
                    }
                }
                if (prevTurn != isPlayerTurn && histMoves.size < 80) {
                    val legalFromPrev = generateLegalMoves(prevBoard, prevTurn)
                    var matchedMove: MakhosEngine.Move? = null
                    for (m in legalFromPrev) {
                        val after = applyMove(prevBoard, m, prevTurn)
                        if (boardsEqual(after, board)) {
                            matchedMove = m
                            break
                        }
                    }
                    if (matchedMove != null) {
                        val movingPiece = prevBoard[matchedMove.fromRow][matchedMove.fromCol]
                        val isQuietKingMove = matchedMove.captures.isEmpty() &&
                            (movingPiece == MakhosEngine.P_KING || movingPiece == MakhosEngine.O_KING)
                        if (isQuietKingMove) {
                            // Only quiet King moves affect 3-fold repetition & 80-ply draw clock;
                            // keeps UCI 'position fen ... moves ...' short and free of multi-jump tokens.
                            histMoves.add(formatUciMove(matchedMove))
                            histLastBoard = Array(8) { board[it].copyOf() }
                            histLastTurn = isPlayerTurn
                            val newCount = (histFenCounts[currentFen] ?: 0) + 1
                            histFenCounts[currentFen] = newCount
                            val cmd = "position fen $baseFen moves ${histMoves.joinToString(" ")}"
                            return PositionState(cmd, newCount > 1 || histMoves.size >= 40, "H:$cmd")
                        }
                        // Verified legal Man move or capture: irreversible move resets draw clock cleanly
                        histBaseFen = currentFen
                        histLastBoard = Array(8) { board[it].copyOf() }
                        histLastTurn = isPlayerTurn
                        histMoves.clear()
                        histFenCounts.clear()
                        histFenCounts[currentFen] = 1
                        return PositionState("position fen $currentFen", false, "")
                    }
                }
            }
            if (!isPlayerTurn && baseFen != null) {
                return PositionState("position fen $currentFen", false, "")
            }
            // Fresh match or skipped ply: reset cleanly to current FEN
            histBaseFen = currentFen
            histLastBoard = Array(8) { board[it].copyOf() }
            histLastTurn = isPlayerTurn
            histMoves.clear()
            histFenCounts.clear()
            histFenCounts[currentFen] = 1
            return PositionState("position fen $currentFen", false, "")
        }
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

    /**
     * Multi-Candidate background PV-Ponder + Wave-2 Deepening during the opponent's turn:
     * 1) Identifies up to 4 most likely opponent replies (4T Lazy SMP #1 + previous search PV reply
     *    + MKNNUE9 root candidates + tactical fallback).
     * 2) Pre-computes our counter-moves across those candidates in Wave 1 and stores them in [ponderCache]
     *    keyed with exact move history, then deepens the top 2 replies in Wave 2 while opponent thinks.
     * Yields in <5ms via [abortPonderAsync] the instant our turn begins.
     */
    fun ponderPosition(board: Array<IntArray>, moveTimeMs: Long = 2500L) {
        if (!isReady()) return
        if (searching && activeIsPlayerTurn) return
        val snap = Array(8) { board[it].copyOf() }
        val fen = buildFen(snap, isPlayerTurn = false)
        val posState = syncAndBuildPosition(snap, isPlayerTurn = false, currentFen = fen)
        val legalMoves = generateLegalMoves(snap, isPlayer = false)
        if (legalMoves.isEmpty()) return
        val mode = currentBookMode
        val playStyle = currentPlayStyle

        val ponderKey = "PONDER|$fen|$mode|$playStyle|$moveTimeMs|${posState.historyTag}"
        val id = synchronized(reqLock) {
            if (playerSearchCount.get() > 0 || (searching && activeIsPlayerTurn)) return
            if (ponderKey == latestKey) return
            latestKey = ponderKey
            latestReq.incrementAndGet().also { stopSearchInternal() }
        }

        var needsReboot = false
        synchronized(this) {
            if (id != latestReq.get() || !isReady()) return@synchronized
            val candidates = ArrayList<MakhosEngine.Move>(4)
            fun addUnique(m: MakhosEngine.Move?) {
                if (m == null || candidates.size >= 4) return
                val dup = candidates.any {
                    it.fromRow == m.fromRow && it.fromCol == m.fromCol &&
                        it.toRow == m.toRow && it.toCol == m.toCol && it.path == m.path
                }
                if (!dup) candidates.add(m)
            }

            val stage1Ms: Long
            if (legalMoves.size == 1) {
                stage1Ms = 0L
                addUnique(legalMoves[0])
            } else {
                stage1Ms = (moveTimeMs / 5L).coerceIn(240L, 480L).coerceAtMost(moveTimeMs)
                val oppRes = runSearchOnce(
                    board = snap,
                    isPlayerTurn = false,
                    moveTimeMs = stage1Ms,
                    reqId = id,
                    fen = fen,
                    positionCmd = posState.positionCmd,
                    mode = mode,
                    legalMoves = legalMoves,
                    isPonderSearch = true,
                    softTimeMs = 0L,
                    playStyle = playStyle
                )
                if (!isReady()) {
                    if (id == latestReq.get()) needsReboot = true
                    return@synchronized
                }
                if (id != latestReq.get() || playerSearchCount.get() > 0) return@synchronized

                addUnique(oppRes?.move)
                val pvBoard = lastPvAfterOurBoard
                val pvTok = lastPvOppToken
                if (pvBoard != null && !pvTok.isNullOrEmpty() && boardsEqual(pvBoard, snap)) {
                    addUnique(matchUciTokenToLegalMove(pvTok, snap, legalMoves))
                }
                oppRes?.rootCandidates?.forEach { tok ->
                    addUnique(matchUciTokenToLegalMove(tok, snap, legalMoves))
                }
                if (candidates.size < 4 && legalMoves.size > candidates.size) {
                    val rankedFallback = legalMoves.sortedByDescending { m ->
                        val promo = if (snap[m.fromRow][m.fromCol] == MakhosEngine.O_MAN && m.toRow == 7) 500 else 0
                        val center = if (m.toCol in 2..5) 20 else 0
                        m.captures.size * 1000 + promo + center + m.toRow * 5
                    }
                    for (m in rankedFallback) {
                        addUnique(m)
                        if (candidates.size >= 4) break
                    }
                }
            }

            val remMs = (moveTimeMs - stage1Ms).coerceAtLeast(0L)
            if (candidates.isEmpty() || remMs < 220L || id != latestReq.get() || !isReady()) return@synchronized
            if (playerSearchCount.get() > 0) return@synchronized

            fun ponderOneCandidate(oppMove: MakhosEngine.Move, budgetMs: Long, onlyIfDeeper: Boolean): Boolean {
                if (budgetMs < 200L || id != latestReq.get() || playerSearchCount.get() > 0 || !isReady()) {
                    return false
                }
                val predBoard = applyMove(snap, oppMove, isPlayerTurn = false)
                val predFen = buildFen(predBoard, isPlayerTurn = true)
                val predLegalMoves = generateLegalMoves(predBoard, isPlayer = true)
                if (predLegalMoves.size <= 1) return true

                val predPositionCmd: String
                val predHistoryTag: String
                if (isQuietKingMove(snap, oppMove)) {
                    val uciOpp = formatUciMove(oppMove)
                    predPositionCmd = if (posState.positionCmd.contains(" moves ")) {
                        "${posState.positionCmd} $uciOpp"
                    } else {
                        "${posState.positionCmd} moves $uciOpp"
                    }
                    predHistoryTag = "H:$predPositionCmd"
                } else {
                    predPositionCmd = "position fen $predFen"
                    predHistoryTag = ""
                }

                if (onlyIfDeeper) {
                    if (getPonderCachedBudgetMs(predFen, mode, playStyle, predHistoryTag) >= budgetMs) {
                        return true
                    }
                } else if (getPonderCachedResult(predFen, mode, playStyle, predHistoryTag, budgetMs) != null) {
                    return true
                }

                val softMs = if (budgetMs >= 500L) (budgetMs * 72L) / 100L else 0L
                val predRes = runSearchOnce(
                    board = predBoard,
                    isPlayerTurn = true,
                    moveTimeMs = budgetMs,
                    reqId = id,
                    fen = predFen,
                    positionCmd = predPositionCmd,
                    mode = mode,
                    legalMoves = predLegalMoves,
                    isPonderSearch = true,
                    softTimeMs = softMs,
                    playStyle = playStyle
                )
                if (!isReady()) {
                    if (id == latestReq.get()) needsReboot = true
                    return false
                }
                if (predRes != null && id == latestReq.get() && (mode != "sharp-varied" || !predRes.isBookHit)) {
                    putPonderCachedResult(
                        predFen,
                        mode,
                        playStyle,
                        predHistoryTag,
                        PonderEntry(result = predRes, budgetMs = budgetMs)
                    )
                }
                return id == latestReq.get() && playerSearchCount.get() == 0 && isReady()
            }

            // Wave 1: Cover top 1..4 opponent replies so almost any move gives an Instant Ponder Hit
            val wave1Budgets: LongArray = when {
                candidates.size == 1 -> longArrayOf(remMs)
                candidates.size == 2 -> longArrayOf((remMs * 64L) / 100L, (remMs * 36L) / 100L)
                candidates.size >= 4 && moveTimeMs >= 3200L -> longArrayOf(
                    (remMs * 46L) / 100L,
                    (remMs * 25L) / 100L,
                    (remMs * 17L) / 100L,
                    ((remMs * 12L) / 100L).coerceAtLeast(240L)
                )
                else -> longArrayOf((remMs * 50L) / 100L, (remMs * 28L) / 100L, (remMs * 22L) / 100L)
            }
            for (i in wave1Budgets.indices) {
                if (i >= candidates.size) break
                if (!ponderOneCandidate(candidates[i], wave1Budgets[i], onlyIfDeeper = false)) {
                    return@synchronized
                }
            }

            // Wave 2: While opponent keeps thinking, deepen the top 2 replies to 26-34+ ply
            if (candidates.size > 1 && id == latestReq.get() &&
                playerSearchCount.get() == 0 && isReady()
            ) {
                val deep1 = ((moveTimeMs * 2L) / 3L).coerceIn(900L, 2400L)
                if (!ponderOneCandidate(candidates[0], deep1, onlyIfDeeper = true)) return@synchronized
                val deep2 = ((moveTimeMs * 2L) / 5L).coerceIn(600L, 1400L)
                ponderOneCandidate(candidates[1], deep2, onlyIfDeeper = true)
            }
        }
        if (needsReboot) rebootInBackground()
    }

    fun searchBestMove(
        board: Array<IntArray>,
        isPlayerTurn: Boolean = true,
        moveTimeMs: Long = 1200L,
        softTimeMs: Long = 0L
    ): SearchResult? {
        val arrivedAtMs = SystemClock.elapsedRealtime()
        val snap = Array(8) { board[it].copyOf() }
        val fen = buildFen(snap, isPlayerTurn)
        val posState = syncAndBuildPosition(snap, isPlayerTurn, fen)
        val mode = currentBookMode
        val playStyle = currentPlayStyle
        val cacheKey = if (posState.historyTag.isNotEmpty()) {
            "$fen|$mode|$playStyle|$moveTimeMs|${posState.historyTag}"
        } else {
            "$fen|$mode|$playStyle|$moveTimeMs"
        }

        // Issue or deduplicate request ID up front so cache hits and forced moves also cancel stale searches
        val id = synchronized(reqLock) {
            playerSearchCount.incrementAndGet()
            if (cacheKey == latestKey) {
                latestReq.get()
            } else {
                latestKey = cacheKey
                latestReq.incrementAndGet().also { stopSearchInternal() }
            }
        }

        try {
            val legalMoves = generateLegalMoves(snap, isPlayerTurn)
            if (legalMoves.isEmpty()) return null
            if (legalMoves.size == 1) {
                // Forced single legal move: return immediately without UCI pipe overhead
                return SearchResult(
                    move = legalMoves[0],
                    hasScore = false,
                    isForcedWin = false,
                    isForcedSingle = true
                )
            }

            getCachedResult(cacheKey)?.let { return it }
            if (isPlayerTurn) {
                getPonderCachedResult(fen, mode, playStyle, posState.historyTag, moveTimeMs)?.let { hit ->
                    if (mode != "sharp-varied" || !hit.isBookHit) {
                        putCachedResult(cacheKey, hit)
                    }
                    lastPvAfterOurBoard = applyMove(snap, hit.move, isPlayerTurn = true)
                    lastPvOppToken = hit.pvOppMove
                    return hit
                }
            }

            if (!isReady()) {
                rebootInBackground()
                return null
            }

            return synchronized(this) {
                if (id != latestReq.get()) return@synchronized null
                if (cacheKey == doneKey && doneAtMs >= arrivedAtMs) return@synchronized doneResult
                getCachedResult(cacheKey)?.let { return@synchronized it }
                if (isPlayerTurn) {
                    getPonderCachedResult(fen, mode, playStyle, posState.historyTag, moveTimeMs)?.let { hit ->
                        doneKey = cacheKey
                        doneResult = hit
                        doneAtMs = SystemClock.elapsedRealtime()
                        if (mode != "sharp-varied" || !hit.isBookHit) {
                            putCachedResult(cacheKey, hit)
                        }
                        lastPvAfterOurBoard = applyMove(snap, hit.move, isPlayerTurn = true)
                        lastPvOppToken = hit.pvOppMove
                        return@synchronized hit
                    }
                }
                var result =
                    if (isReady()) {
                        runSearchOnce(
                            board = snap,
                            isPlayerTurn = isPlayerTurn,
                            moveTimeMs = moveTimeMs,
                            reqId = id,
                            fen = fen,
                            positionCmd = posState.positionCmd,
                            mode = mode,
                            legalMoves = legalMoves,
                            isPonderSearch = false,
                            softTimeMs = softTimeMs,
                            playStyle = playStyle
                        )
                    } else {
                        null
                    }
                if (result == null && posState.positionCmd.contains(" moves ") && id == latestReq.get() && isReady()) {
                    Log.w(TAG, "Freed moves-position failed; resetting history and retrying pure FEN")
                    resetHistory()
                    synchronized(historyLock) {
                        histBaseFen = fen
                        histLastBoard = Array(8) { snap[it].copyOf() }
                        histLastTurn = isPlayerTurn
                        histFenCounts[fen] = 1
                    }
                    result = runSearchOnce(
                        board = snap,
                        isPlayerTurn = isPlayerTurn,
                        moveTimeMs = moveTimeMs,
                        reqId = id,
                        fen = fen,
                        positionCmd = "position fen $fen",
                        mode = mode,
                        legalMoves = legalMoves,
                        isPonderSearch = false,
                        softTimeMs = softTimeMs,
                        playStyle = playStyle
                    )
                }
                if (id == latestReq.get() && !isReady()) rebootInBackground()
                val valid = result?.takeIf { id == latestReq.get() }
                if (valid != null) {
                    doneKey = cacheKey
                    doneResult = valid
                    doneAtMs = SystemClock.elapsedRealtime()
                    if (mode != "sharp-varied" || !valid.isBookHit) putCachedResult(cacheKey, valid)
                    if (isPlayerTurn) {
                        lastPvAfterOurBoard = applyMove(snap, valid.move, isPlayerTurn = true)
                        lastPvOppToken = valid.pvOppMove
                    }
                }
                valid
            }
        } finally {
            playerSearchCount.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
        }
    }

    private fun matchUciTokenToLegalMove(
        tok: String,
        board: Array<IntArray>,
        legalMoves: List<MakhosEngine.Move>
    ): MakhosEngine.Move? {
        val isCapture = tok.contains('x') || tok.contains('X')
        val rawParts = tok.split('-', 'x', 'X')
        val parts = rawParts.mapNotNull { it.toIntOrNull() }
        if (parts.size != rawParts.size || parts.size < 2 || parts.any { it !in 1..32 }) {
            return null
        }
        val path = parts.map { sqToRC(it) }
        val fromSq = path.firstOrNull() ?: return null
        val toSq = path.lastOrNull() ?: return null
        val parsedCaptures = ArrayList<Pair<Int, Int>>()
        val capturedSet = HashSet<Pair<Int, Int>>()
        if (isCapture) {
            for (i in 0 until path.size - 1) {
                val (r1, c1) = path[i]
                val (r2, c2) = path[i + 1]
                if (kotlin.math.abs(r2 - r1) != kotlin.math.abs(c2 - c1)) continue
                val dr = Integer.signum(r2 - r1)
                val dc = Integer.signum(c2 - c1)
                var cr = r1 + dr
                var cc = c1 + dc
                while (cr in 0..7 && cc in 0..7 && (cr != r2 || cc != c2)) {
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
        val candidates = legalMoves.filter {
            it.fromRow == fromSq.first && it.fromCol == fromSq.second &&
                it.toRow == toSq.first && it.toCol == toSq.second
        }
        val parsedSet = parsedCaptures.toSet()
        return candidates.firstOrNull { it.path == path }
            ?: candidates.firstOrNull { it.captures.toSet() == parsedSet }
            ?: (if (candidates.size == 1 && isCapture == candidates[0].captures.isNotEmpty()) candidates[0] else null)
    }

    private fun runSearchOnce(
        board: Array<IntArray>,
        isPlayerTurn: Boolean,
        moveTimeMs: Long,
        reqId: Int,
        fen: String,
        positionCmd: String,
        mode: String,
        legalMoves: List<MakhosEngine.Move>,
        isPonderSearch: Boolean = false,
        softTimeMs: Long = 0L,
        playStyle: String = currentPlayStyle
    ): SearchResult? {
        if (!isReady()) return null
        val w = writer ?: return null
        val q = lineQueue ?: return null
        return try {
            // Drain any stale buffered lines so we never read a previous search's bestmove
            q.clear()

            // On Game 2 Move 1 (16-piece opening), Opening Book does not read TT; answer in <1ms first,
            // then flush ucinewgame cleanly in background right after this search finishes.
            val deferNewGameForBook = pendingNewGame && isPlayerTurn && !isPonderSearch &&
                countPieces(board) == 16 && options.contains("OwnBook")
            if (pendingNewGame && !deferNewGameForBook && !flushNewGameLocked(w, q)) {
                shutdownLocked("Freed V3 กำลังรีสตาร์ต...")
                return null
            }

            if (mode != appliedBookMode) {
                setOpt(w, "BookMode", mode)
                appliedBookMode = mode
            }
            if (options.contains("PlayStyle") && playStyle != appliedPlayStyle) {
                setOpt(w, "PlayStyle", playStyle)
                appliedPlayStyle = playStyle
            }

            synchronized(w) {
                activeSearchReq = reqId
                activeIsPlayerTurn = isPlayerTurn && !isPonderSearch
                searching = true
                w.write(positionCmd)
                w.write("\ngo movetime ")
                w.write(moveTimeMs.toString())
                if (softTimeMs in 1L until moveTimeMs && options.contains("PlayStyle")) {
                    w.write(" softtime ")
                    w.write(softTimeMs.toString())
                }
                w.write("\n")
                if (reqId != latestReq.get()) {
                    w.write("stop\n")
                }
                w.flush()
            }

            // Hard watchdog: send UCI 'stop' if search exceeds budget by >80ms; guard with synchronized(w)
            // and activeSearchReq so a late watchdog can never send 'stop' into a subsequent search.
            val finished = AtomicBoolean(false)
            val stopFuture = stopWatchdog.schedule({
                try {
                    synchronized(w) {
                        if (!finished.get() && activeSearchReq == reqId) {
                            w.write("stop\n")
                            w.flush()
                        }
                    }
                } catch (_: Exception) { }
            }, moveTimeMs + 80L, TimeUnit.MILLISECONDS)

            var gotReply = false
            var gotEof = false
            var wasInterrupted = false
            var bestMoveToken: String? = null
            var lastScore = 0
            var hasScore = false
            var cpForcedWin = false
            var wdlOutcome: String? = null
            var positionError = false
            var bookHit = false
            var tbDecisive = 0L
            var maxDepthSeen = 0
            var lastPvOpp: String? = null
            var candsList: List<String> = emptyList()
            val deadline = SystemClock.elapsedRealtime() + moveTimeMs + 900L
            try {
                while (SystemClock.elapsedRealtime() < deadline) {
                    val line = pollLineRaw(q, deadline)
                    if (line == null) break
                    if (line == EOF_SENTINEL) {
                        gotEof = true
                        break
                    }
                    if (line == INTERRUPTED_SENTINEL) {
                        wasInterrupted = true
                        break
                    }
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
                        } else if (trimmed.startsWith("info string ")) {
                            val msg = trimmed.removePrefix("info string ").trim()
                            if (msg.startsWith("wdl ")) {
                                val wdl = msg.removePrefix("wdl ").trim()
                                if (wdl == "WIN" || wdl == "DRAW" || wdl == "LOSS") {
                                    wdlOutcome = wdl
                                    hasScore = true
                                }
                            } else if (msg.startsWith("book hit")) {
                                bookHit = true
                            } else if (msg.startsWith("cands ")) {
                                val toks = msg.removePrefix("cands ").trim().split(' ').filter { it.isNotEmpty() }
                                if (toks.isNotEmpty()) {
                                    candsList = toks
                                }
                            } else if (msg.startsWith("tablebase ")) {
                                // "tablebase probes N draws N decisive N errors N" is a statistics line, not a failure
                                val toks = msg.split(' ')
                                val di = toks.indexOf("decisive")
                                if (di >= 0 && di + 1 < toks.size) {
                                    tbDecisive = toks[di + 1].toLongOrNull() ?: 0L
                                }
                            } else {
                                val low = msg.lowercase()
                                if (low.startsWith("error") || low.contains("invalid") || low.contains("illegal")) {
                                    Log.w(TAG, "Freed engine error: $msg (cmd=$positionCmd)")
                                    positionError = true
                                }
                            }
                        } else if (!isBound) {
                            if (trimmed.startsWith("info depth ")) {
                                val dTok = trimmed.removePrefix("info depth ").trim().split(' ').firstOrNull()
                                dTok?.toIntOrNull()?.let { d -> if (d > maxDepthSeen) maxDepthSeen = d }
                            }
                            val cpIdx = trimmed.indexOf(" score cp ")
                            if (cpIdx >= 0) {
                                val tok = trimmed.substring(cpIdx + 10).trim().split(' ').firstOrNull()
                                tok?.toIntOrNull()?.let { cp ->
                                    lastScore = cp
                                    hasScore = true
                                    // Freed V3 official proven-win band (freed_uci.c: score >= 400000 == WDL WIN)
                                    cpForcedWin = (cp >= 400000)
                                }
                            }
                            val pvIdx = trimmed.indexOf(" pv ")
                            if (pvIdx >= 0) {
                                val pvToks = trimmed.substring(pvIdx + 4).trim().split(' ')
                                if (pvToks.size >= 2 && pvToks[1].isNotEmpty()) {
                                    lastPvOpp = pvToks[1]
                                }
                            }
                        }
                    } else if (trimmed.startsWith("error", ignoreCase = true) ||
                        trimmed.startsWith("invalid", ignoreCase = true) ||
                        trimmed.startsWith("illegal", ignoreCase = true)
                    ) {
                        Log.w(TAG, "Freed raw engine error: $trimmed (cmd=$positionCmd)")
                        positionError = true
                    } else if (trimmed.startsWith("bestmove ")) {
                        gotReply = true
                        val tok = trimmed.removePrefix("bestmove ").trim().split(' ').firstOrNull()
                        if (!tok.isNullOrEmpty() && tok != "(none)" && tok != "none") {
                            bestMoveToken = tok
                        }
                        break
                    }
                }

                // Graceful stop + 1s drain before killing process (avoids costly reboot on brief stalls or interrupts)
                if (!gotReply && !gotEof && process?.isAlive == true) {
                    try {
                        synchronized(w) {
                            if (activeSearchReq == reqId) {
                                w.write("stop\n")
                                w.flush()
                            }
                        }
                    } catch (_: Exception) { }
                    val prevInterrupt = Thread.interrupted()
                    try {
                        val graceDeadline = SystemClock.elapsedRealtime() + 1000L
                        while (SystemClock.elapsedRealtime() < graceDeadline) {
                            val rem = graceDeadline - SystemClock.elapsedRealtime()
                            if (rem <= 0L) break
                            val line = try {
                                q.poll(rem, TimeUnit.MILLISECONDS)
                            } catch (_: InterruptedException) {
                                wasInterrupted = true
                                break
                            } ?: break
                            if (line == EOF_SENTINEL) {
                                gotEof = true
                                break
                            }
                            val trimmed = line.trim()
                            if (trimmed.startsWith("bestmove ")) {
                                gotReply = true
                                val tok = trimmed.removePrefix("bestmove ").trim().split(' ').firstOrNull()
                                if (!tok.isNullOrEmpty() && tok != "(none)" && tok != "none") {
                                    bestMoveToken = tok
                                }
                                break
                            }
                        }
                    } finally {
                        if (prevInterrupt || wasInterrupted) {
                            Thread.currentThread().interrupt()
                        }
                    }
                }
            } finally {
                synchronized(w) {
                    finished.set(true)
                    searching = false
                    activeIsPlayerTurn = false
                    if (activeSearchReq == reqId) {
                        activeSearchReq = 0
                    }
                }
                stopFuture.cancel(false)
                if (!bookHit && maxDepthSeen > 1) {
                    ttDirty = true
                }
                if (deferNewGameForBook && pendingNewGame) {
                    controlExecutor.execute { newGameBlocking() }
                }
            }

            if (!gotReply) {
                // Still unresponsive or EOF: kill process cleanly so next turn starts fresh
                shutdownLocked("Freed V3 กำลังรีสตาร์ต...")
                return null
            }
            if (wasInterrupted || reqId != latestReq.get() || positionError) return null
            val tok = bestMoveToken ?: return null
            val isForcedWin = when (wdlOutcome) {
                "WIN" -> true
                "DRAW", "LOSS" -> false
                else -> cpForcedWin
            }
            val finalScore = when (wdlOutcome) {
                "WIN" -> maxOf(lastScore, 400000)
                "DRAW" -> 0
                "LOSS" -> minOf(lastScore, -400000)
                else -> lastScore
            }

            val matched = matchUciTokenToLegalMove(tok, board, legalMoves) ?: run {
                Log.w(TAG, "Freed illegal/malformed bestmove '$tok' for fen=$fen")
                return null
            }

            val move = MakhosEngine.Move(
                fromRow = matched.fromRow,
                fromCol = matched.fromCol,
                toRow = matched.toRow,
                toCol = matched.toCol,
                captures = matched.captures,
                score = finalScore,
                path = matched.path
            )
            val pieceCount = countPieces(board)
            val hasExactWdl = wdlOutcome == "WIN" || wdlOutcome == "DRAW" || wdlOutcome == "LOSS" || isForcedWin
            val rootTbMax = if (activeTbTag == "TB6") 6 else 5
            val tbHit = !bookHit && (
                (pieceCount <= rootTbMax && (hasExactWdl || tbDecisive > 0L || maxDepthSeen <= 1)) ||
                (pieceCount == rootTbMax + 1 && maxDepthSeen <= 1 && (wdlOutcome == "WIN" || wdlOutcome == "DRAW" || wdlOutcome == "LOSS")) ||
                (pieceCount <= rootTbMax + 2 && hasExactWdl && tbDecisive > 0L)
            )
            val absScore = kotlin.math.abs(finalScore)
            val dtmPlies = when {
                absScore >= 900_000 -> (1_000_000 - absScore).coerceAtLeast(1)
                absScore in 400_000..500_000 -> (500_000 - absScore).coerceAtLeast(1)
                else -> 0
            }
            SearchResult(
                move = move,
                hasScore = hasScore,
                isForcedWin = isForcedWin,
                evalCp = finalScore,
                isBookHit = bookHit,
                isTbHit = tbHit,
                wdlOutcome = wdlOutcome,
                depth = maxDepthSeen,
                dtmPlies = dtmPlies,
                pvOppMove = lastPvOpp,
                rootCandidates = candsList
            )
        } catch (e: Exception) {
            Log.e(TAG, "Freed UCI search error", e)
            shutdownLocked("Freed V3 กำลังรีสตาร์ต...")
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

        // Thai Checkers rule: captured pieces are removed immediately during a multi-jump
        // (matches Freed V3 movegen_ref.c), so a king may pass through or land on vacated squares.
        fun dfsJumps(
            b: Array<IntArray>,
            fromR: Int,
            fromC: Int,
            r: Int,
            c: Int,
            king: Boolean,
            path: MutableList<Pair<Int, Int>>,
            caps: MutableList<Pair<Int, Int>>
        ) {
            var extended = false
            val dEnd = if (king) 3 else 1
            for (d in 0..dEnd) {
                val dr = dirs[d].first
                val dc = dirs[d].second
                var nr = r + dr
                var nc = c + dc
                if (king) {
                    while (nr in 0..7 && nc in 0..7 && b[nr][nc] == MakhosEngine.EMPTY) {
                        nr += dr
                        nc += dc
                    }
                }
                if (nr !in 0..7 || nc !in 0..7) continue
                if (!isEnemy(b[nr][nc])) continue
                val lr = nr + dr
                val lc = nc + dc
                if (lr !in 0..7 || lc !in 0..7) continue
                if (b[lr][lc] != MakhosEngine.EMPTY) continue

                extended = true
                val taken = b[nr][nc]
                b[nr][nc] = MakhosEngine.EMPTY
                path.add(lr to lc)
                caps.add(nr to nc)
                val promoted = !king && lr == promoRow
                if (promoted) {
                    captures.add(
                        MakhosEngine.Move(fromR, fromC, lr, lc, ArrayList(caps), 0, ArrayList(path))
                    )
                } else {
                    dfsJumps(b, fromR, fromC, lr, lc, king, path, caps)
                }
                caps.removeAt(caps.size - 1)
                path.removeAt(path.size - 1)
                b[nr][nc] = taken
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
                    val b = Array(8) { board[it].copyOf() }
                    b[r][c] = MakhosEngine.EMPTY
                    dfsJumps(b, r, c, r, c, isKingPiece(p), mutableListOf(r to c), mutableListOf())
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