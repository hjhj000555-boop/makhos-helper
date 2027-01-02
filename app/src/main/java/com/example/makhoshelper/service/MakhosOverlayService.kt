package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.example.makhoshelper.MainActivity
import com.example.makhoshelper.engine.FreedUciEngine
import com.example.makhoshelper.engine.MakhosEngine
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class MakhosOverlayService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }
    private val worker = Executors.newSingleThreadExecutor()
    private val ponderExecutor = Executors.newSingleThreadExecutor()
    private val warmupExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FreedWarmup").apply { isDaemon = true }
    }

    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var pendingSpeakRunnable: Runnable? = null
    private var pendingReleaseRunnable: Runnable? = null
    private var pendingClearReadyPillRunnable: Runnable? = null
    private var activeUtteranceId: String? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsThai = true
    @Volatile private var announcedStart = false

    @Volatile private var autoRunning = false
    @Volatile private var pollInFlight = false
    private var announcedCaptureFps = 0
    private var warmupSummaryReady = false
    private var lastShotAtMs = 0L

    private var prevThumb: IntArray? = null
    private var prevBotClockThumb: IntArray? = null
    private var prevTopClockThumb: IntArray? = null
    private var prevTopClockFlippedThumb: IntArray? = null
    private var lastKnownOrange: Boolean? = null

    @Volatile private var lastSpokenKey: String? = null
    private var lastSpokenText: String? = null
    private var lastSpokenAtMs = 0L
    private var lastMyCount = 0
    private var lastOppCount = 0
    private var lastCmdFrom: Pair<Int, Int>? = null
    private var lastCmdTo: Pair<Int, Int>? = null
    private var waitingOppBoardSig: String? = null
    private var waitingOppSinceMs = 0L
    private var lastOppSig: String? = null
    private var lastSpokenMySig: String? = null
    private var lastPonderKey: String? = null
    private val boardGen = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var isSpeaking = false
    private var oppTurnStreak = 0
    private var oppBracketStreak = 0
    private var oppRingStreak = 0
    private var moveConfirmPending = false
    private var topClockTickStreak = 0
    private var leftBoardAtMs = 0L
    @Volatile private var lastClockCheckAtMs = 0L
    private var cachedBotClockTicked = false
    private var cachedTopClockTicked = false
    private var lastBotClockTickAtMs = 0L
    private var lastTopClockTickAtMs = 0L
    private var oppMovedTriggerAtMs = 0L

    private var windowManager: WindowManager? = null
    private var arrowOverlayView: MoveArrowOverlayView? = null
    private var lastShownMove: MakhosEngine.Move? = null
    private var lastShownHighlight = false
    private var lastShownStatusText: String = ""
    private var lastShownStatusAlert = false
    private var lastShownStatusWarn = false
    @Volatile private var lastDrawnKey: String? = null
    @Volatile private var arrowGhostUntilMs = 0L
    @Volatile private var activeArrowRoles: Map<Int, Int> = emptyMap()
    @Volatile private var activeArrowMask: ArrowMaskGeometry? = null
    @Volatile private var ghostArrowMask: ArrowMaskGeometry? = null
    private var lastSpokenOppCoords: Set<Int>? = null
    private var botClockLockTicks = 0
    private var lastBotLockTickMs = 0L
    // Non-zero once our pieces left the suggested position while our turn ring is still lit
    private var ourMoveSeenAtMs = 0L
    // First frame where a side showed MORE pieces than at the last suggestion (0 = none)
    private var countRoseSinceMs = 0L
    // Non-zero while our-turn frames keep failing to produce a valid board
    private var invalidSinceMs = 0L
    private var lastLabelReadAtMs = 0L
    private val myKingMissingStreak = HashMap<Int, Long>()
    private val oppKingMissingStreak = HashMap<Int, Long>()

    // Anti-Jitter Board Lock & Single-Arrow Turn Memo state
    @Volatile private var lockedGridKey: String? = null
    @Volatile private var lockedOccSig: String? = null
    @Volatile private var lockedBaselineBoard: Array<IntArray>? = null
    @Volatile private var lockedMyCount: Int = 0
    @Volatile private var lockedOppCount: Int = 0
    @Volatile private var lockedChangeOccSig: String? = null
    @Volatile private var lockedChangeFrames: Int = 0
    @Volatile private var lockedChangeSinceMs: Long = 0L
    @Volatile private var memoGridKey: String? = null
    @Volatile private var memoPlayMode: String? = null
    @Volatile private var memoPick: PickResult? = null

    // Adaptive Time Management memory
    private var lastEvalCp: Int = 0
    private var lastEvalDeltaCp: Int = 0
    private var hasLastEval: Boolean = false

    // Legal-Transition Board Sanity Filter state
    private var lastBaselineBoard: Array<IntArray>? = null
    private var lastBaselineWasPlayerTurn: Boolean = false
    private var illegalTransKey: String? = null
    private var illegalTransSinceUptimeMs: Long = 0L

    // Coupled-square Auto-Snap cache
    private var snapCacheW: Int = 0
    private var snapCacheH: Int = 0
    private var snapCacheAtMs: Long = 0L
    private var snapLeft: Float = 0f
    private var snapTop: Float = 0f
    private var snapSize: Float = 0f

    /**
     * Exact geometric footprint of our drawn overlay arrow (start/end hollow rings, shaft segments,
     * intermediate multi-capture hop dots, and final arrowhead triangle, all inflated by black-halo +
     * anti-aliasing margins) in PixelFrame coordinates so self-captured frames never poison Vision.
     */
    private class ArrowMaskGeometry(pts: FloatArray, cell: Float) {
        private val startX: Float
        private val startY: Float
        private val startInnerRSq: Float
        private val startOuterRSq: Float
        private val endX: Float
        private val endY: Float
        private val endInnerRSq: Float
        private val endOuterRSq: Float
        private val segAx: FloatArray
        private val segAy: FloatArray
        private val segBx: FloatArray
        private val segBy: FloatArray
        private val shaftRadiusSq: Float
        private val hopX: FloatArray
        private val hopY: FloatArray
        private val hopRadiusSq: Float
        private val hasHead: Boolean
        private val headTipX: Float
        private val headTipY: Float
        private val headLeftX: Float
        private val headLeftY: Float
        private val headRightX: Float
        private val headRightY: Float
        private val headMinX: Float
        private val headMaxX: Float
        private val headMinY: Float
        private val headMaxY: Float
        private val headPadSq: Float
        private val boundsMinX: Float
        private val boundsMaxX: Float
        private val boundsMinY: Float
        private val boundsMaxY: Float

        init {
            val count = pts.size / 2
            val strokeW = max(6f, cell * 0.12f)
            val ringStrokeW = max(4f, cell * 0.072f)
            val startRadius = cell * 0.38f
            val endRadius = cell * 0.36f
            val ringPad = max(4.5f, cell * 0.055f)
            val startHalf = 0.5f * (ringStrokeW + 3f) + ringPad
            val endHalf = 0.5f * (ringStrokeW + 2.5f) + ringPad
            val sIn = max(0f, startRadius - startHalf)
            val sOut = startRadius + startHalf
            val eIn = max(0f, endRadius - endHalf)
            val eOut = endRadius + endHalf

            startX = pts[0]
            startY = pts[1]
            startInnerRSq = sIn * sIn
            startOuterRSq = sOut * sOut
            endX = pts[(count - 1) * 2]
            endY = pts[(count - 1) * 2 + 1]
            endInnerRSq = eIn * eIn
            endOuterRSq = eOut * eOut

            val shaftR = 0.5f * (strokeW + 6f) + max(5.5f, cell * 0.07f)
            shaftRadiusSq = shaftR * shaftR

            val hopCount = max(0, count - 2)
            hopX = FloatArray(hopCount)
            hopY = FloatArray(hopCount)
            for (k in 0 until hopCount) {
                hopX[k] = pts[(k + 1) * 2]
                hopY[k] = pts[(k + 1) * 2 + 1]
            }
            val hopR = cell * 0.15f + max(5.5f, cell * 0.07f)
            hopRadiusSq = hopR * hopR

            val segCount = max(0, count - 1)
            segAx = FloatArray(segCount)
            segAy = FloatArray(segCount)
            segBx = FloatArray(segCount)
            segBy = FloatArray(segCount)

            val headLen = max(18f, cell * 0.36f)
            val headHalfAngle = 0.48
            var hOk = false
            var hTx = 0f
            var hTy = 0f
            var hLx = 0f
            var hLy = 0f
            var hRx = 0f
            var hRy = 0f
            val headPad = 2.5f + max(6f, cell * 0.075f)

            var bMinX = min(startX - sOut, endX - eOut)
            var bMaxX = max(startX + sOut, endX + eOut)
            var bMinY = min(startY - sOut, endY - eOut)
            var bMaxY = max(startY + sOut, endY + eOut)

            for (i in 0 until segCount) {
                val ax = pts[i * 2]
                val ay = pts[i * 2 + 1]
                val bx = pts[(i + 1) * 2]
                val by = pts[(i + 1) * 2 + 1]
                bMinX = min(bMinX, min(ax, bx) - shaftR)
                bMaxX = max(bMaxX, max(ax, bx) + shaftR)
                bMinY = min(bMinY, min(ay, by) - shaftR)
                bMaxY = max(bMaxY, max(ay, by) + shaftR)

                val dx = bx - ax
                val dy = by - ay
                val dist = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                if (dist < 4f) {
                    segAx[i] = ax
                    segAy[i] = ay
                    segBx[i] = ax
                    segBy[i] = ay
                    continue
                }
                val ux = dx / dist
                val uy = dy / dist
                val trimStart = if (i == 0) startRadius else cell * 0.14f
                val trimEnd = if (i == segCount - 1) endRadius else cell * 0.14f
                val sxPt = ax + ux * min(trimStart, dist * 0.35f)
                val syPt = ay + uy * min(trimStart, dist * 0.35f)
                val exPt = bx - ux * min(trimEnd, dist * 0.35f)
                val eyPt = by - uy * min(trimEnd, dist * 0.35f)
                val lineEndX = if (i == segCount - 1) exPt - ux * (headLen * 0.55f) else exPt
                val lineEndY = if (i == segCount - 1) eyPt - uy * (headLen * 0.55f) else eyPt
                segAx[i] = sxPt
                segAy[i] = syPt
                segBx[i] = lineEndX
                segBy[i] = lineEndY

                if (i == segCount - 1) {
                    val angle = atan2(dy.toDouble(), dx.toDouble())
                    hTx = exPt
                    hTy = eyPt
                    hLx = exPt - (headLen * cos(angle - headHalfAngle)).toFloat()
                    hLy = eyPt - (headLen * sin(angle - headHalfAngle)).toFloat()
                    hRx = exPt - (headLen * cos(angle + headHalfAngle)).toFloat()
                    hRy = eyPt - (headLen * sin(angle + headHalfAngle)).toFloat()
                    hOk = true
                }
            }

            hasHead = hOk
            headTipX = hTx
            headTipY = hTy
            headLeftX = hLx
            headLeftY = hLy
            headRightX = hRx
            headRightY = hRy
            headPadSq = headPad * headPad
            if (hOk) {
                headMinX = min(hTx, min(hLx, hRx)) - headPad
                headMaxX = max(hTx, max(hLx, hRx)) + headPad
                headMinY = min(hTy, min(hLy, hRy)) - headPad
                headMaxY = max(hTy, max(hLy, hRy)) + headPad
                bMinX = min(bMinX, headMinX)
                bMaxX = max(bMaxX, headMaxX)
                bMinY = min(bMinY, headMinY)
                bMaxY = max(bMaxY, headMaxY)
            } else {
                headMinX = 0f
                headMaxX = -1f
                headMinY = 0f
                headMaxY = -1f
            }
            boundsMinX = bMinX
            boundsMaxX = bMaxX
            boundsMinY = bMinY
            boundsMaxY = bMaxY
        }

        private fun distSqToSeg(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
            val vx = bx - ax
            val vy = by - ay
            val wx = px - ax
            val wy = py - ay
            val lenSq = vx * vx + vy * vy
            if (lenSq <= 1e-3f) return wx * wx + wy * wy
            val t = ((wx * vx + wy * vy) / lenSq).coerceIn(0f, 1f)
            val dx = wx - t * vx
            val dy = wy - t * vy
            return dx * dx + dy * dy
        }

        private fun pointInTriangle(
            px: Float,
            py: Float,
            ax: Float,
            ay: Float,
            bx: Float,
            by: Float,
            cx: Float,
            cy: Float
        ): Boolean {
            val d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by)
            val d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy)
            val d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay)
            val hasNeg = (d1 < 0f) || (d2 < 0f) || (d3 < 0f)
            val hasPos = (d1 > 0f) || (d2 > 0f) || (d3 > 0f)
            return !(hasNeg && hasPos)
        }

        fun containsPixel(px: Float, py: Float): Boolean {
            if (px < boundsMinX || px > boundsMaxX || py < boundsMinY || py > boundsMaxY) return false

            val sdx = px - startX
            val sdy = py - startY
            val sdSq = sdx * sdx + sdy * sdy
            if (sdSq in startInnerRSq..startOuterRSq) return true

            val edx = px - endX
            val edy = py - endY
            val edSq = edx * edx + edy * edy
            if (edSq in endInnerRSq..endOuterRSq) return true

            for (k in hopX.indices) {
                val hdx = px - hopX[k]
                val hdy = py - hopY[k]
                if (hdx * hdx + hdy * hdy <= hopRadiusSq) return true
            }

            if (hasHead && px in headMinX..headMaxX && py in headMinY..headMaxY) {
                if (pointInTriangle(px, py, headTipX, headTipY, headLeftX, headLeftY, headRightX, headRightY)) {
                    return true
                }
                if (distSqToSeg(px, py, headTipX, headTipY, headLeftX, headLeftY) <= headPadSq ||
                    distSqToSeg(px, py, headLeftX, headLeftY, headRightX, headRightY) <= headPadSq ||
                    distSqToSeg(px, py, headRightX, headRightY, headTipX, headTipY) <= headPadSq
                ) {
                    return true
                }
            }

            for (i in segAx.indices) {
                if (distSqToSeg(px, py, segAx[i], segAy[i], segBx[i], segBy[i]) <= shaftRadiusSq) {
                    return true
                }
            }
            return false
        }
    }

    private fun isArrowCurrentlyVisible(): Boolean =
        lastDrawnKey != null || SystemClock.uptimeMillis() < arrowGhostUntilMs

    private fun isOverlayOccludedPixel(x: Int, y: Int, r: Int, g: Int, bl: Int): Boolean {
        val activeShown = lastDrawnKey != null
        val ghostShown = SystemClock.uptimeMillis() < arrowGhostUntilMs
        if (!activeShown && !ghostShown) return false
        val px = x + 0.5f
        val py = y + 0.5f
        if (activeShown && activeArrowMask?.containsPixel(px, py) == true) return true
        if (ghostShown && ghostArrowMask?.containsPixel(px, py) == true) return true
        return isOverlayArrowPixel(r, g, bl)
    }

    private fun clearLockedArrowState(clearMemo: Boolean = true) {
        lockedGridKey = null
        lockedOccSig = null
        lockedBaselineBoard = null
        lockedMyCount = 0
        lockedOppCount = 0
        lockedChangeOccSig = null
        lockedChangeFrames = 0
        lockedChangeSinceMs = 0L
        if (clearMemo) {
            memoGridKey = null
            memoPlayMode = null
            memoPick = null
        }
    }

    private class Hold {
        private var key: String? = null
        private var since = 0L
        fun ready(k: String, ms: Long): Boolean {
            val now = SystemClock.uptimeMillis()
            if (k != key) {
                key = k
                since = now
            }
            return now - since >= ms
        }
        fun reset() {
            key = null
        }
    }
    private val boardHold = Hold()
    private val oppTurnHold = Hold()
    private val oppTrigHold = Hold()
    private val moveConfirmHold = Hold()
    private val ponderHold = Hold()
    private val sides = PieceSideClassifier(
        loadSkin = { prefs.getString("my_skin_hist", null) },
        saveSkin = { prefs.edit().putString("my_skin_hist", it).apply() },
        isArrow = { r, g, b -> isOverlayArrowPixel(r, g, b) },
        isArrowAt = { x, y, r, g, b -> isOverlayOccludedPixel(x, y, r, g, b) }
    )

    private val pixelFrame = PixelFrame()
    private val pendingPonder = java.util.concurrent.atomic.AtomicReference<Runnable?>(null)
    private val ponderScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var seenSeq = -1L
    private var lastProcessAtMs = 0L

    private val pollRunnable = Runnable { pollOnce() }

    private lateinit var prefs: SharedPreferences
    @Volatile private var currentPlayMode: String = MainActivity.MODE_FAST_WIN
    @Volatile private var currentThinkSpeed: String = MainActivity.SPEED_BLITZ
    @Volatile private var showStatusPill: Boolean = true
    private var wasForcedWin = false
    private var prevPieceCount: Int = 0
    private var seenStartOfGame = false
    private val oppKingCoords = HashSet<Int>()
    private val oppProvenKingCoords = HashSet<Int>()
    private val oppKingVotes = HashMap<Int, Long>()
    private val oppKingVoteStreak = HashMap<Int, Int>()
    private val oppKingNonVisualStreak = HashMap<Int, Int>()
    private var prevOppCoords: Set<Int>? = null
    private val myKingCoords = HashSet<Int>()
    private val myProvenKingCoords = HashSet<Int>()
    private val myKingVotes = HashMap<Int, Long>()
    private val myKingVoteStreak = HashMap<Int, Int>()
    private val myKingNonVisualStreak = HashMap<Int, Int>()

    /** ช่องที่เฟรมล่าสุดเห็น "ลายเบี้ยมาตรฐาน" ชัดเจน (หลักฐานว่าไม่ใช่ฮอส) */
    private val manArtCells = HashSet<Int>()
    private var lastCellHasManArt = false
    private var prevMyCoords: Set<Int>? = null

    private data class PickResult(
        val move: MakhosEngine.Move,
        val evalCp: Int,
        val hasScore: Boolean,
        val isForcedWin: Boolean,
        val isBookHit: Boolean = false,
        val isTbHit: Boolean = false,
        val wdlOutcome: String? = null,
        val isFallback: Boolean = false,
        val depth: Int = 0,
        val dtmPlies: Int = 0,
        val isPonderHit: Boolean = false,
        val isForcedSingle: Boolean = false
    )

    private fun syncEnginePlayMode(mode: String) {
        val (bookMode, playStyle) = when (mode) {
            MainActivity.MODE_COMBO_TRAP -> "sharp-varied" to "trap"
            MainActivity.MODE_BALANCED -> "safe" to "balanced"
            else -> "sharp" to "fast"
        }
        FreedUciEngine.setBookMode(bookMode)
        FreedUciEngine.setPlayStyle(playStyle)
    }

    private val framePublishedCallback: () -> Unit = {
        if (autoRunning && isBettingMode() && !pollInFlight) {
            mainHandler.post(pollRunnable)
        }
    }

    private val captureStateListener: (Boolean) -> Unit = { running ->
        onScreenCaptureStateChanged(running)
    }

    private fun onScreenCaptureStateChanged(running: Boolean) {
        if (!autoRunning) return
        if (running) {
            ScreenCaptureService.onFramePublished = framePublishedCallback
            seenSeq = -1L
            if (isBettingMode()) {
                stopSpeakingNow()
                ensureOverlayAttached()
                scheduleNextPoll(0L)
                if (warmupSummaryReady && announcedCaptureFps != 45) {
                    announcedCaptureFps = 45
                    showToast("โหมดมหากษัตริย์ (45 FPS) • ${FreedUciEngine.getStatusSummary()}")
                }
            }
        } else if (!ScreenCaptureService.isStarting && isBettingMode()) {
            scheduleNextPoll(250L)
            if (warmupSummaryReady && announcedCaptureFps == 0) {
                announcedCaptureFps = 1
                showToast("โหมดมหากษัตริย์ (1 FPS) • ${FreedUciEngine.getStatusSummary()}")
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        when (key) {
            MainActivity.KEY_ASSISTANT_ENABLED, MainActivity.KEY_ACTIVE_GAME -> {
                mainHandler.post { syncAssistantState(sp) }
            }
            MainActivity.KEY_MAKHOS_MODE -> {
                currentPlayMode = sp.getString(
                    MainActivity.KEY_MAKHOS_MODE,
                    MainActivity.MODE_FAST_WIN
                ) ?: MainActivity.MODE_FAST_WIN
                syncEnginePlayMode(currentPlayMode)
                clearLockedArrowState(clearMemo = true)
                lastSpokenKey = null
                boardGen.incrementAndGet()
                FreedUciEngine.stopSearch()
                MakhosEngine.cancel()
            }
            MainActivity.KEY_THINK_SPEED -> {
                currentThinkSpeed = sp.getString(
                    MainActivity.KEY_THINK_SPEED,
                    MainActivity.SPEED_BLITZ
                ) ?: MainActivity.SPEED_BLITZ
                clearLockedArrowState(clearMemo = false)
                lastSpokenKey = null
                lastClockCheckAtMs = 0L
                boardGen.incrementAndGet()
                FreedUciEngine.stopSearch()
                MakhosEngine.cancel()
                if (isBettingMode()) {
                    stopSpeakingNow()
                    if (autoRunning) {
                        ScreenCaptureService.onFramePublished = framePublishedCallback
                        seenSeq = -1L
                        ensureOverlayAttached()
                        if (ScreenCaptureService.isRunning) {
                            if (warmupSummaryReady && announcedCaptureFps != 45) {
                                announcedCaptureFps = 45
                                showToast("โหมดมหากษัตริย์ (45 FPS) • ${FreedUciEngine.getStatusSummary()}")
                            }
                            scheduleNextPoll(0L)
                        } else {
                            scheduleNextPoll(250L)
                        }
                    }
                } else {
                    announcedCaptureFps = 0
                    clearOverlayArrow()
                    clearOverlayStatus()
                }
            }
            MainActivity.KEY_SHOW_STATUS_PILL -> {
                showStatusPill = sp.getBoolean(MainActivity.KEY_SHOW_STATUS_PILL, true)
                mainHandler.post {
                    arrowOverlayView?.setShowPill(showStatusPill)
                }
            }
        }
    }

    private fun isBettingMode(): Boolean = (currentThinkSpeed == MainActivity.SPEED_BETTING)

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val speechAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(speechAttrs)
            .setOnAudioFocusChangeListener { }
            .build()
        FreedUciEngine.init(this)
        prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        currentPlayMode = prefs.getString(
            MainActivity.KEY_MAKHOS_MODE,
            MainActivity.MODE_FAST_WIN
        ) ?: MainActivity.MODE_FAST_WIN
        currentThinkSpeed = prefs.getString(
            MainActivity.KEY_THINK_SPEED,
            MainActivity.SPEED_BLITZ
        ) ?: MainActivity.SPEED_BLITZ
        showStatusPill = prefs.getBoolean(MainActivity.KEY_SHOW_STATUS_PILL, true)
        syncEnginePlayMode(currentPlayMode)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        ScreenCaptureService.addStateListener(captureStateListener)
        initTts()
        // Pre-warm Freed V3 off the main worker thread so frame analysis never stalls on cold start
        warmupExecutor.execute { FreedUciEngine.warmup() }
        syncAssistantState(prefs)
    }

    private fun syncAssistantState(sp: SharedPreferences) {
        val enabled = sp.getBoolean(MainActivity.KEY_ASSISTANT_ENABLED, false)
        val game = sp.getString(MainActivity.KEY_ACTIVE_GAME, "makhos") ?: "makhos"
        val shouldRun = enabled && game == "makhos"
        if (shouldRun && !autoRunning) {
            startAutoMode()
        } else if (!shouldRun && autoRunning) {
            stopAutoMode()
        }
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val thRes = engine.setLanguage(Locale("th", "TH"))
                if (thRes == TextToSpeech.LANG_MISSING_DATA || thRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.US)
                    ttsThai = false
                } else {
                    ttsThai = true
                }
                engine.setSpeechRate(1.28f)
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { isSpeaking = true }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking = false
                        scheduleReleaseAudioFocus(utteranceId, 150L)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeaking = false
                        scheduleReleaseAudioFocus(utteranceId, 150L)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        isSpeaking = false
                        scheduleReleaseAudioFocus(utteranceId, 150L)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        isSpeaking = false
                        if (!interrupted) {
                            scheduleReleaseAudioFocus(utteranceId, 150L)
                        }
                    }
                })
                ttsReady = true
                if (autoRunning && !announcedStart && !isBettingMode()) {
                    announcedStart = true
                    speak(if (ttsThai) "เริ่มแล้ว" else "Started")
                }
            }
        }
    }

    private fun speak(text: String) {
        if (isBettingMode() || !ttsReady) return
        isSpeaking = true
        mainHandler.post {
            try {
                pendingSpeakRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
                val uttId = "makhos_${System.currentTimeMillis()}"
                activeUtteranceId = uttId
                audioFocusRequest?.let { audioManager.requestAudioFocus(it) }

                val speakTask = Runnable {
                    try {
                        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId)
                    } catch (_: Exception) {
                        scheduleReleaseAudioFocus(uttId, 150L)
                    }
                }
                pendingSpeakRunnable = speakTask
                // Wait 120ms so music apps (e.g. Pure Tuber) pause cleanly before first syllable
                mainHandler.postDelayed(speakTask, 120L)

                // Safety fallback so music always resumes even if TTS callback is missed
                scheduleReleaseAudioFocus(uttId, 4500L)
            } catch (_: Exception) {
                releaseAudioFocusNow()
            }
        }
    }

    private fun scheduleReleaseAudioFocus(utteranceId: String?, delayMs: Long) {
        mainHandler.post {
            if (utteranceId != null && utteranceId != activeUtteranceId) return@post
            pendingReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            val releaseTask = Runnable {
                if (utteranceId == null || utteranceId == activeUtteranceId) {
                    releaseAudioFocusNow()
                }
            }
            pendingReleaseRunnable = releaseTask
            mainHandler.postDelayed(releaseTask, delayMs)
        }
    }

    private fun releaseAudioFocusNow() {
        try {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } catch (_: Exception) { }
    }

    private fun stopSpeakingNow() {
        val wasSpeaking = isSpeaking
        isSpeaking = false
        mainHandler.post {
            if (!wasSpeaking && pendingSpeakRunnable == null && activeUtteranceId == null) return@post
            pendingSpeakRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSpeakRunnable = null
            pendingReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingReleaseRunnable = null
            activeUtteranceId = null
            try { tts?.stop() } catch (_: Exception) { }
            releaseAudioFocusNow()
        }
    }

    private fun startAutoMode() {
        val captureReadyOrStarting = ScreenCaptureService.isRunning || ScreenCaptureService.isStarting
        if (!captureReadyOrStarting && Build.VERSION.SDK_INT < 30) {
            showToast("ต้องใช้ Android 11+")
            return
        }
        if (!captureReadyOrStarting &&
            ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) == 0
        ) {
            showToast("เปิด canTakeScreenshot ใน config ก่อน")
            return
        }
        autoRunning = true
        announcedStart = isBettingMode()
        announcedCaptureFps = 0
        warmupSummaryReady = false
        syncEnginePlayMode(currentPlayMode)
        ScreenCaptureService.onFramePublished = framePublishedCallback
        if (isBettingMode()) {
            ensureOverlayAttached()
        }
        worker.execute {
            resetAllState()
            if (!FreedUciEngine.isReady()) {
                mainHandler.post {
                    if (autoRunning) {
                        arrowOverlayView?.setStatusOnly("LOADING...", alert = false, pill = showStatusPill)
                    }
                }
            }
            warmupExecutor.execute {
                val ok = FreedUciEngine.warmup()
                val summary = FreedUciEngine.getStatusSummary()
                mainHandler.post {
                    if (!autoRunning) return@post
                    warmupSummaryReady = true
                    val readyLabel = if (ok) {
                        when {
                            summary.contains("TB6") -> "TB6 READY"
                            summary.contains("TB5") -> "TB5 READY"
                            else -> "READY"
                        }
                    } else {
                        "FALLBACK"
                    }
                    arrowOverlayView?.setStatusOnly(readyLabel, alert = !ok, pill = showStatusPill)
                    pendingClearReadyPillRunnable?.let { mainHandler.removeCallbacks(it) }
                    val clearTask = Runnable {
                        arrowOverlayView?.clearStatusIfNoArrow()
                    }
                    pendingClearReadyPillRunnable = clearTask
                    mainHandler.postDelayed(clearTask, 2000L)

                    if (isBettingMode()) {
                        if (ScreenCaptureService.isRunning) {
                            if (announcedCaptureFps != 45) {
                                announcedCaptureFps = 45
                                showToast("โหมดมหากษัตริย์ (45 FPS) • $summary")
                            }
                        } else if (!ScreenCaptureService.isStarting) {
                            if (announcedCaptureFps == 0) {
                                announcedCaptureFps = 1
                                showToast("โหมดมหากษัตริย์ (1 FPS) • $summary")
                            }
                        }
                    } else {
                        showToast(summary)
                    }
                }
            }
        }
        if (!isBettingMode() && ttsReady) {
            announcedStart = true
            speak(if (ttsThai) "เริ่มแล้ว" else "Started")
        }
        scheduleNextPoll(if (isBettingMode() && ScreenCaptureService.isRunning) 0L else 250L)
    }

    private fun stopAutoMode() {
        autoRunning = false
        announcedCaptureFps = 0
        warmupSummaryReady = false
        ScreenCaptureService.onFramePublished = null
        boardGen.incrementAndGet()
        pendingPonder.set(null)
        FreedUciEngine.stopSearch()
        MakhosEngine.cancel()
        mainHandler.removeCallbacks(pollRunnable)
        pendingSpeakRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearReadyPillRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearReadyPillRunnable = null
        try { tts?.stop() } catch (_: Exception) { }
        releaseAudioFocusNow()
        clearOverlayArrow()
        detachOverlay()
        worker.execute { resetAllState() }
    }

    private fun resetAllState() {
        prevThumb = null
        prevBotClockThumb = null
        prevTopClockThumb = null
        prevTopClockFlippedThumb = null
        lastKnownOrange = null
        lastSpokenKey = null
        lastSpokenText = null
        lastSpokenAtMs = 0L
        lastMyCount = 0
        lastOppCount = 0
        lastCmdFrom = null
        lastCmdTo = null
        waitingOppBoardSig = null
        waitingOppSinceMs = 0L
        lastOppSig = null
        wasForcedWin = false
        prevPieceCount = 0
        seenStartOfGame = false
        oppKingCoords.clear()
        oppProvenKingCoords.clear()
        oppKingVotes.clear()
        oppKingVoteStreak.clear()
        oppKingNonVisualStreak.clear()
        prevOppCoords = null
        myKingCoords.clear()
        myProvenKingCoords.clear()
        myKingVotes.clear()
        myKingVoteStreak.clear()
        myKingNonVisualStreak.clear()
        prevMyCoords = null
        lastSpokenMySig = null
        lastPonderKey = null
        isSpeaking = false
        oppTurnStreak = 0
        oppBracketStreak = 0
        oppRingStreak = 0
        moveConfirmPending = false
        moveConfirmHold.reset()
        topClockTickStreak = 0
        leftBoardAtMs = 0L
        lastClockCheckAtMs = 0L
        cachedBotClockTicked = false
        cachedTopClockTicked = false
        lastBotClockTickAtMs = 0L
        lastTopClockTickAtMs = 0L
        oppMovedTriggerAtMs = 0L
        lastShownMove = null
        lastShownHighlight = false
        lastShownStatusText = ""
        lastShownStatusAlert = false
        lastShownStatusWarn = false
        lastDrawnKey = null
        activeArrowRoles = emptyMap()
        activeArrowMask = null
        ghostArrowMask = null
        clearLockedArrowState(clearMemo = true)
        lastSpokenOppCoords = null
        botClockLockTicks = 0
        lastBotLockTickMs = 0L
        ourMoveSeenAtMs = 0L
        countRoseSinceMs = 0L
        invalidSinceMs = 0L
        lastLabelReadAtMs = 0L
        lastEvalCp = 0
        lastEvalDeltaCp = 0
        hasLastEval = false
        lastBaselineBoard = null
        lastBaselineWasPlayerTurn = false
        illegalTransKey = null
        illegalTransSinceUptimeMs = 0L
        snapCacheAtMs = 0L
        boardHold.reset()
        oppTurnHold.reset()
        oppTrigHold.reset()
        seenSeq = -1L
        sides.reset()
        ponderHold.reset()
        lastProcessAtMs = 0L
        myKingMissingStreak.clear()
        oppKingMissingStreak.clear()
        pendingPonder.set(null)
        FreedUciEngine.newGame()
        pixelFrame.clear()
        clearOverlayArrow()
        clearOverlayStatus()
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun boardNum(r: Int, c: Int, playerOrange: Boolean, landscape: Boolean): Int {
        val idx = r * 4 + c / 2 + 1
        // Both landscape & portrait: Orange uses 1..32 (top->bottom), White flips 32..1 (33 - idx).
        return if (playerOrange) idx else 33 - idx
    }

    private fun formatMoveSpeech(move: MakhosEngine.Move, orange: Boolean, landscape: Boolean): String {
        val joiner = if (ttsThai) " ไป " else " to "
        return if (move.path.size > 2) {
            move.path.joinToString(joiner) { boardNum(it.first, it.second, orange, landscape).toString() }
        } else {
            "${boardNum(move.fromRow, move.fromCol, orange, landscape)}$joiner${boardNum(move.toRow, move.toCol, orange, landscape)}"
        }
    }

    private fun scheduleNextPoll(minDelayMs: Long = 60L) {
        if (!autoRunning) return
        mainHandler.removeCallbacks(pollRunnable)
        if (minDelayMs <= 0L && isBettingMode() && ScreenCaptureService.isRunning) {
            mainHandler.post(pollRunnable)
            return
        }
        val elapsed = System.currentTimeMillis() - lastShotAtMs
        val targetInterval = when {
            isBettingMode() && ScreenCaptureService.isRunning -> 22L
            isBettingMode() && ScreenCaptureService.isStarting -> 25L
            else -> 1010L
        }
        val floorDelay = if (isBettingMode() && ScreenCaptureService.isRunning) min(minDelayMs, 4L) else minDelayMs
        val waitMs = max(floorDelay, targetInterval - elapsed)
        mainHandler.postDelayed(pollRunnable, waitMs)
    }

    private fun pollOnce() {
        if (!autoRunning || pollInFlight) return
        pollInFlight = true
        lastShotAtMs = System.currentTimeMillis()

        // MediaProjection path: always for Betting Mode (45 FPS), or fallback when Android < 11 cannot call takeScreenshot
        val canShot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        val useProjection = ScreenCaptureService.isRunning && (isBettingMode() || !canShot)
        if (useProjection) {
            val fastProjection = isBettingMode()
            worker.execute {
                try {
                    val seq = ScreenCaptureService.frameSeq
                    val now = SystemClock.uptimeMillis()
                    if (autoRunning && (seq != seenSeq || now - lastProcessAtMs >= 48L)) {
                        if (seq != seenSeq || pixelFrame.width <= 0 || pixelFrame.height <= 0) {
                            if (!ScreenCaptureService.copyLatestPixelsInto(pixelFrame)) {
                                return@execute
                            }
                            seenSeq = seq
                        }
                        if (pixelFrame.width > 0 && pixelFrame.height > 0) {
                            lastProcessAtMs = now
                            processAutoFrame(pixelFrame)
                        }
                    }
                } catch (e: Exception) {
                    Log.w("MakhosOverlay", "frame failed", e)
                } finally {
                    mainHandler.post {
                        pollInFlight = false
                        if (fastProjection) scheduleNextPoll(4L) else scheduleNextPoll()
                    }
                }
            }
            return
        }

        // Do not lock pollInFlight in a slow 1 FPS takeScreenshot while ScreenCaptureService is starting
        if (isBettingMode() && ScreenCaptureService.isStarting) {
            pollInFlight = false
            scheduleNextPoll(25L)
            return
        }

        if (!canShot) {
            pollInFlight = false
            scheduleNextPoll()
            return
        }

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hardware: Bitmap? = null
                        try {
                            hardware = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                            try { hardware?.recycle() } catch (_: Exception) { }
                            hardware = null
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                            if (bitmap == null || !autoRunning) {
                                bitmap?.recycle()
                                pollInFlight = false
                                scheduleNextPoll()
                                return
                            }
                            worker.execute {
                                try {
                                    processAutoFrame(pixelFrame.loadFrom(bitmap))
                                } catch (_: Exception) {
                                } finally {
                                    bitmap.recycle()
                                    mainHandler.post {
                                        pollInFlight = false
                                        scheduleNextPoll()
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            try { hardware?.recycle() } catch (_: Exception) { }
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                            pollInFlight = false
                            scheduleNextPoll()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        pollInFlight = false
                        scheduleNextPoll(1150L)
                    }
                }
            )
        } catch (_: Exception) {
            pollInFlight = false
            scheduleNextPoll(1150L)
        }
    }

    private fun processAutoFrame(frame: PixelFrame) {
        if (!autoRunning) return
        if (frame.width <= 0 || frame.height <= 0) return
        val w = frame.width.toFloat()
        val h = frame.height.toFloat()
        val landscape = w > h

        val defSize = if (landscape) h * 0.9645f else w
        val defLeft = if (landscape) (w - defSize - h * 0.0200f) else 0f
        val defTop = if (landscape) (h * 0.0170f) else (h * 0.277f)

        // 0) Guard: stay silent when no 8x8 checkerboard is visible (works across all board skins)
        //    Keep match memory (Kings, side color, forced-win, move lock, Freed 128MB Hash) intact for up to 2 minutes
        //    so swiping out briefly mid-game resumes seamlessly without losing tracked Kings or plans.
        val nowGuard = System.currentTimeMillis()
        if (!isCheckerboardVisible(frame, defLeft, defTop, defSize / 8f, defSize / 8f)) {
            prevThumb = null
            prevBotClockThumb = null
            prevTopClockThumb = null
            prevTopClockFlippedThumb = null
            oppTurnStreak = 0
            oppBracketStreak = 0
            oppRingStreak = 0
            topClockTickStreak = 0
            lastClockCheckAtMs = 0L
            cachedBotClockTicked = false
            cachedTopClockTicked = false
            lastBotClockTickAtMs = 0L
            lastTopClockTickAtMs = 0L
            oppMovedTriggerAtMs = 0L
            oppTrigHold.reset()
            ponderHold.reset()
            ourMoveSeenAtMs = 0L
            invalidSinceMs = 0L
            illegalTransKey = null
            illegalTransSinceUptimeMs = 0L
            lockedChangeOccSig = null
            lockedChangeFrames = 0
            lockedChangeSinceMs = 0L
            snapCacheAtMs = 0L
            boardHold.reset()
            oppTurnHold.reset()
            stopSpeakingNow()
            clearOverlayArrow()
            clearOverlayStatus()
            if (leftBoardAtMs == 0L) {
                leftBoardAtMs = nowGuard
            } else {
                val awayMs = nowGuard - leftBoardAtMs
                if (awayMs >= 1200L) {
                    pendingPonder.set(null)
                    FreedUciEngine.abortPonderAsync()
                }
                if (awayMs >= 120_000L) {
                    resetAllState()
                } else if (awayMs >= 1500L) {
                    // Drop the old suggestion, otherwise a new board looks like "our piece already moved"
                    sides.allowReEnroll()
                    clearLockedArrowState(clearMemo = true)
                    lastSpokenKey = null
                    lastSpokenMySig = null
                    lastCmdFrom = null
                    lastCmdTo = null
                }
            }
            return
        }
        leftBoardAtMs = 0L

        val (boardLeft, boardTop, boardSize) = snapBoardBounds(frame, defLeft, defTop, defSize)
        val boardW = boardSize
        val boardH = boardSize
        val cellW = boardW / 8f
        val cellH = boardH / 8f

        val topBg = estimateHalfBg(frame, boardLeft, boardTop, cellW, cellH, 0..3)
        val botBg = estimateHalfBg(frame, boardLeft, boardTop, cellW, cellH, 4..7)

        // 1) Detect our turn using BOTH player timers (avatar yellow ring + clock tick) AND owner-filtered brackets:
        //    - Landscape: top/bottom avatar yellow timer ring (instant) + top/bottom clock tick
        //    - Portrait (1P Bot & 2P Pass-and-Play): green brackets on MINE = our turn; green brackets on OPP = Player 2's turn!
        val rawBracketCells = findGreenBracketCells(frame, boardLeft, boardTop, cellW, cellH, topBg, botBg)
        val goldCells = findGoldBracketCells(frame, boardLeft, boardTop, cellW, cellH, topBg, botBg)

        // Avatar turn ring (landscape): read every frame. Calibrated directly on 1612x720 frames
        // (lit ring measures 15-20%, unlit ring 0%; immune to "+11" bonus animations).
        val botRing = if (landscape) sampleYellowPct(frame, w * 0.052f, h * 0.865f, w * 0.056f, h * 0.118f) else 0f
        val topRing = if (landscape) sampleYellowPct(frame, w * 0.052f, h * 0.020f, w * 0.056f, h * 0.125f) else 0f
        val ourRingLit = botRing >= 8f
        val ourRingOnly = ourRingLit && topRing < 2f
        val oppRingOnly = topRing >= 8f && botRing < 2f
        oppRingStreak = if (oppRingOnly) oppRingStreak + 1 else 0
        val ringOwner = when {
            ourRingOnly -> PieceSideClassifier.MINE
            oppRingOnly -> PieceSideClassifier.OPP
            else -> 0
        }

        val nowClock = System.currentTimeMillis()
        // Sample clock fast (200ms) in Betting mode to catch the exact 1Hz digit flip, and hold
        // active state for 1.65s so we NEVER flicker to opponent-turn between 1-second ticks!
        val clockIntervalMs = if (isBettingMode()) 200L else 950L
        val shouldSampleClock = (lastClockCheckAtMs == 0L || nowClock - lastClockCheckAtMs >= clockIntervalMs)
        val botClockTicked: Boolean
        val topClockTicked: Boolean
        if (shouldSampleClock) {
            lastClockCheckAtMs = nowClock
            val curBotClock = if (landscape) {
                sampleRectThumb(frame, w * 0.148f, h * 0.946f, w * 0.048f, h * 0.034f)
            } else {
                sampleRectThumb(frame, w * 0.52f, h * 0.950f, w * 0.20f, h * 0.034f)
            }
            val curTopClock = if (landscape) {
                sampleRectThumb(frame, w * 0.165f, h * 0.104f, w * 0.058f, h * 0.038f)
            } else {
                sampleRectThumb(frame, w * 0.52f, h * 0.068f, w * 0.20f, h * 0.032f)
            }
            // Portrait 2P (เล่นกับเพื่อน): Player 2 top bar is rotated 180°, so clock sits at top-left (x=0.30..0.50, y=0.020..0.052)
            val curTopClockFlipped = if (landscape) {
                null
            } else {
                sampleRectThumb(frame, w * 0.30f, h * 0.020f, w * 0.20f, h * 0.032f)
            }
            val prevBot = prevBotClockThumb
            val prevTop = prevTopClockThumb
            val prevTopFlip = prevTopClockFlippedThumb
            botClockTicked = prevBot != null && isClockChanged(prevBot, curBotClock)
            val topNormalTicked = prevTop != null && isClockChanged(prevTop, curTopClock)
            val topFlippedTicked = curTopClockFlipped != null && prevTopFlip != null &&
                isClockChanged(prevTopFlip, curTopClockFlipped)
            topClockTicked = topNormalTicked || topFlippedTicked
            prevBotClockThumb = curBotClock
            prevTopClockThumb = curTopClock
            prevTopClockFlippedThumb = curTopClockFlipped
            cachedBotClockTicked = botClockTicked
            cachedTopClockTicked = topClockTicked

            if (botClockTicked) {
                lastBotClockTickAtMs = nowClock
                topClockTickStreak = 0
                if (waitingOppBoardSig != null && !topClockTicked && nowClock - waitingOppSinceMs >= 1200L && nowClock - lastBotLockTickMs >= 750L) {
                    botClockLockTicks++
                    lastBotLockTickMs = nowClock
                }
            }
            if (topClockTicked && !botClockTicked) {
                lastTopClockTickAtMs = nowClock
                topClockTickStreak++
            } else if (!topClockTicked && botClockTicked) {
                topClockTickStreak = 0
            }
        } else {
            botClockTicked = cachedBotClockTicked
            topClockTicked = cachedTopClockTicked
        }

        val botClockActiveRaw = (lastBotClockTickAtMs > 0L && nowClock - lastBotClockTickAtMs <= 1650L)
        val topClockActive = (lastTopClockTickAtMs > 0L && nowClock - lastTopClockTickAtMs <= 1650L)

        // Classify green-bracket ownership (MINE vs OPP) for Portrait 2P before deciding turn
        val (myBracketCells, oppBracketCells) = splitBracketCellsByOwner(
            frame, boardLeft, boardTop, cellW, cellH, topBg, botBg,
            rawBracketCells, landscape, botClockActiveRaw, topClockActive
        )
        val hasMyBrackets = myBracketCells.isNotEmpty() && (landscape || oppBracketCells.isEmpty())
        val hasOppBrackets = !landscape && oppBracketCells.isNotEmpty() && myBracketCells.isEmpty()
        if (hasOppBrackets) {
            oppBracketStreak++
            if (oppBracketStreak >= 2) {
                // Green brackets on Player 2 (OPP) prove Player 1's turn ended: expire bottom clock tail immediately
                oppMovedTriggerAtMs = 0L
                lastBotClockTickAtMs = 0L
                cachedBotClockTicked = false
            }
        } else {
            oppBracketStreak = 0
        }
        val botClockActive = (lastBotClockTickAtMs > 0L && nowClock - lastBotClockTickAtMs <= 1650L)

        // Instant board-change turn trigger for Betting Mode (skipped when avatar ring or green brackets already decide turn)
        val ringDecidesTurn = landscape && (ourRingOnly || oppRingOnly)
        val bracketsDecideTurn = hasMyBrackets || hasOppBrackets
        val refOppSig = waitingOppBoardSig ?: lastOppSig
        if (!ringDecidesTurn && !bracketsDecideTurn && isBettingMode() && sides.ready && refOppSig != null && (!botClockActive || waitingOppBoardSig != null)) {
            val probeBoard = readBoard(
                frame,
                boardLeft,
                boardTop,
                cellW,
                cellH,
                topBg,
                botBg,
                myBracketCells,
                goldCells,
                ringOwner,
                readOnly = true,
                landscape = landscape
            )
            if (probeBoard != null && isValidBoardState(probeBoard)) {
                val probeOppSig = buildOppSig(probeBoard)
                if (didOpponentMoveSince(refOppSig, probeOppSig)) {
                    val base = lastBaselineBoard
                    val trigHoldMs = if (base != null) {
                        val (mMask, oMask) = buildOccupancyMasks(probeBoard)
                        val plies = if (lastBaselineWasPlayerTurn) 2 else 1
                        if (FreedUciEngine.matchesLegalOccupancy(base, lastBaselineWasPlayerTurn, mMask, oMask, plies)) {
                            24L
                        } else {
                            45L
                        }
                    } else {
                        45L
                    }
                    if (oppTrigHold.ready(probeOppSig, trigHoldMs)) {
                        oppMovedTriggerAtMs = nowClock
                    }
                } else {
                    oppTrigHold.reset()
                }
            }
        } else {
            oppTrigHold.reset()
        }
        val oppJustMovedTrigger = !hasOppBrackets && (oppMovedTriggerAtMs > 0L && nowClock - oppMovedTriggerAtMs <= 2200L)

        val isOurTurn = if (landscape) {
            // Prioritize instant triggers (avatar ring, MINE green brackets, opponent-just-moved board change, or active 1Hz bottom clock)
            when {
                oppRingOnly -> false
                ourRingOnly -> true
                topClockTickStreak >= 2 && !botClockActive && !oppJustMovedTrigger -> false
                hasMyBrackets -> true
                oppJustMovedTrigger -> true
                botClockActive && (!topClockActive || lastBotClockTickAtMs >= lastTopClockTickAtMs) -> true
                botClockTicked && !topClockTicked -> true
                else -> false
            }
        } else {
            // Portrait (1P Bot & 2P Pass-and-Play):
            // Green brackets on OPP pieces immediately mark Player 2's turn and clear the arrow;
            // green brackets count as our turn ONLY when they sit on MINE pieces.
            when {
                hasOppBrackets -> false
                hasMyBrackets -> true
                topClockTicked && !botClockTicked -> false
                topClockActive && (!botClockActive || lastTopClockTickAtMs > lastBotClockTickAtMs) -> false
                botClockTicked -> true
                botClockActive && (!topClockActive || lastBotClockTickAtMs >= lastTopClockTickAtMs) -> true
                oppJustMovedTrigger -> true
                else -> false
            }
        }

        // 2) Smart overlay filter:
        //    - Normal moves & small capture smoke/sparks: treat like air, calculate immediately!
        //    - Heavy multi-capture banner / giant cap covering board center: pause 1 frame to clear
        val curThumb = sampleBoardThumb(frame, boardLeft, boardTop, boardW, boardH)
        val prev = prevThumb
        prevThumb = curThumb
        if (!oppRingOnly && !hasOppBrackets && prev != null && hasHeavyCenterOverlay(prev, curThumb)) {
            return
        }

        val now = System.currentTimeMillis()
        if (isOurTurn) {
            // Stop any background opponent-turn ponder immediately outside search lock (zero wait)
            pendingPonder.set(null)
            FreedUciEngine.abortPonderAsync()
            oppTurnStreak = 0
            oppTurnHold.reset()
            ponderHold.reset()
            handleOurTurn(
                frame,
                boardLeft,
                boardTop,
                cellW,
                cellH,
                topBg,
                botBg,
                myBracketCells,
                goldCells,
                ringOwner,
                now,
                landscape,
                ourRingLit
            )
        } else {
            stopSpeakingNow()
            invalidSinceMs = 0L
            illegalTransKey = null
            illegalTransSinceUptimeMs = 0L
            oppTurnStreak++
            val positiveOppTurn = oppRingStreak >= 2 ||
                (oppRingOnly && lockedOccSig == null) ||
                oppBracketStreak >= 2 ||
                (hasOppBrackets && lockedOccSig == null) ||
                (topClockTickStreak >= 2 && !botClockActive)
            val arrowLockedOnScreen = isBettingMode() && lockedOccSig != null && lastDrawnKey != null
            val holdTag = if (arrowLockedOnScreen) "opp_locked" else "opp"
            val holdDelayMs = if (arrowLockedOnScreen) 650L else 120L
            if (positiveOppTurn || oppTurnHold.ready(holdTag, holdDelayMs)) {
                boardHold.reset()
                clearOverlayArrow()
                clearLockedArrowState(clearMemo = positiveOppTurn)
                ourMoveSeenAtMs = 0L
                if (oppRingOnly || hasOppBrackets) {
                    // Explicit opponent turn indicator proves turn handover: no board-signature lock needed
                    waitingOppBoardSig = null
                    waitingOppSinceMs = 0L
                } else if (moveConfirmPending && lastOppSig != null) {
                    waitingOppBoardSig = lastOppSig
                    waitingOppSinceMs = now
                    botClockLockTicks = 0
                    lastBotLockTickMs = 0L
                }
                moveConfirmPending = false
                moveConfirmHold.reset()
                lastSpokenKey = null
                lastSpokenText = null
                lastSpokenMySig = null
                lastCmdFrom = null
                lastCmdTo = null
                lastShownMove = null
                lastSpokenOppCoords = null
            }
            if (oppRingOnly || hasOppBrackets || oppTurnStreak >= 2) {
                ponderOnOpponentTurn(
                    frame, boardLeft, boardTop, cellW, cellH, topBg, botBg,
                    emptyList(), goldCells, ringOwner
                )
            }
        }
    }

    private fun boardLineScoreSqrt(
        bmp: PixelFrame,
        start: Float,
        size: Float,
        otherStart: Float,
        otherSize: Float,
        horiz: Boolean
    ): Float {
        val cell = size / 8f
        val d = max(1.5f, cell * 0.032f)
        val maxW = bmp.width - 1
        val maxH = bmp.height - 1
        var tot = 0f
        for (i in 1..7) {
            val pos = start + i * cell
            var lineSum = 0f
            for (s in 0 until 32) {
                val t = otherStart + otherSize * ((s + 0.5f) / 32f)
                val p1: Int
                val p2: Int
                if (horiz) {
                    val tx = t.toInt().coerceIn(0, maxW)
                    p1 = bmp.getPixel(tx, (pos - d).toInt().coerceIn(0, maxH))
                    p2 = bmp.getPixel(tx, (pos + d).toInt().coerceIn(0, maxH))
                } else {
                    val ty = t.toInt().coerceIn(0, maxH)
                    p1 = bmp.getPixel((pos - d).toInt().coerceIn(0, maxW), ty)
                    p2 = bmp.getPixel((pos + d).toInt().coerceIn(0, maxW), ty)
                }
                val l1 = 0.299f * Color.red(p1) + 0.587f * Color.green(p1) + 0.114f * Color.blue(p1)
                val l2 = 0.299f * Color.red(p2) + 0.587f * Color.green(p2) + 0.114f * Color.blue(p2)
                lineSum += sqrt(abs(l1 - l2))
            }
            tot += lineSum / 32f
        }
        return tot / 7f
    }

    /**
     * Coupled-square 8x8 checkerboard edge auto-snap: locks boardW == boardH == size across both axes
     * so asymmetrical letterboxing or aspect ratios snap within ~1px while already-aligned 1612x720
     * boards never drift onto piece rims. Cached for 30s while board stays visible at same resolution.
     */
    private fun snapBoardBounds(
        bmp: PixelFrame,
        defLeft: Float,
        defTop: Float,
        defSize: Float
    ): Triple<Float, Float, Float> {
        val now = SystemClock.uptimeMillis()
        if (snapCacheAtMs != 0L &&
            snapCacheW == bmp.width &&
            snapCacheH == bmp.height &&
            now - snapCacheAtMs < 30_000L &&
            snapSize > 0f
        ) {
            return Triple(snapLeft, snapTop, snapSize)
        }

        val defX = boardLineScoreSqrt(bmp, defLeft, defSize, defTop, defSize, horiz = false)
        val defY = boardLineScoreSqrt(bmp, defTop, defSize, defLeft, defSize, horiz = true)
        val defJoint = defX + defY

        // 1) Coarse-then-fine translation fit at default scale
        val cell0 = defSize / 8f
        var bx0 = -1f
        var bl0 = defLeft
        for (k in -9..9) {
            val cand = defLeft + cell0 * 0.02f * k
            val v = boardLineScoreSqrt(bmp, cand, defSize, defTop, defSize, horiz = false)
            if (v > bx0) {
                bx0 = v
                bl0 = cand
            }
        }
        for (k in -6..6) {
            val cand = bl0 + cell0 * 0.005f * k
            val v = boardLineScoreSqrt(bmp, cand, defSize, defTop, defSize, horiz = false)
            if (v > bx0) {
                bx0 = v
                bl0 = cand
            }
        }
        var by0 = -1f
        var bt0 = defTop
        for (k in -9..9) {
            val cand = defTop + cell0 * 0.02f * k
            val v = boardLineScoreSqrt(bmp, cand, defSize, bl0, defSize, horiz = true)
            if (v > by0) {
                by0 = v
                bt0 = cand
            }
        }
        for (k in -6..6) {
            val cand = bt0 + cell0 * 0.005f * k
            val v = boardLineScoreSqrt(bmp, cand, defSize, bl0, defSize, horiz = true)
            if (v > by0) {
                by0 = v
                bt0 = cand
            }
        }

        var bestJoint = bx0 + by0
        var bestL = bl0
        var bestT = bt0
        var bestSz = defSize
        var bestX = bx0
        var bestY = by0

        // 2) Local coupled-scale refinement around the anchored center
        for (si in 0..10) {
            val sc = 0.985f + 0.003f * si
            val sz = defSize * sc
            val cell = sz / 8f
            val baseL = bl0 + (defSize - sz) * 0.5f
            val baseT = bt0 + (defSize - sz) * 0.5f

            var bxS = -1f
            var bl = baseL
            for (k in -2..2) {
                val cand = baseL + cell * 0.005f * k
                val v = boardLineScoreSqrt(bmp, cand, sz, baseT, sz, horiz = false)
                if (v > bxS) {
                    bxS = v
                    bl = cand
                }
            }
            var byS = -1f
            var bt = baseT
            for (k in -2..2) {
                val cand = baseT + cell * 0.005f * k
                val v = boardLineScoreSqrt(bmp, cand, sz, bl, sz, horiz = true)
                if (v > byS) {
                    byS = v
                    bt = cand
                }
            }
            if (bxS + byS > bestJoint) {
                bestJoint = bxS + byS
                bestL = bl
                bestT = bt
                bestSz = sz
                bestX = bxS
                bestY = byS
            }
        }

        val nullX = max(0.5f, boardLineScoreSqrt(bmp, bestL + bestSz / 16f, bestSz, bestT, bestSz, horiz = false))
        val nullY = max(0.5f, boardLineScoreSqrt(bmp, bestT + bestSz / 16f, bestSz, bestL, bestSz, horiz = true))
        val snrX = bestX / nullX
        val snrY = bestY / nullY
        val defCell = max(1f, defSize / 8f)
        val withinRange = abs(bestL - defLeft) <= defCell * 0.25f &&
            abs(bestT - defTop) <= defCell * 0.25f
        val accepted = withinRange && snrX >= 1.7f && snrY >= 1.7f && bestJoint >= defJoint * 1.12f

        val outL = if (accepted) bestL else defLeft
        val outT = if (accepted) bestT else defTop
        val outSz = if (accepted) bestSz else defSize
        snapCacheW = bmp.width
        snapCacheH = bmp.height
        snapCacheAtMs = now
        snapLeft = outL
        snapTop = outT
        snapSize = outSz
        return Triple(outL, outT, outSz)
    }

    private fun sampleYellowPct(
        bmp: PixelFrame,
        left: Float,
        top: Float,
        rectW: Float,
        rectH: Float
    ): Float {
        val cols = 20
        val rows = 20
        var hits = 0
        var total = 0
        for (gy in 0 until rows) {
            val y = (top + rectH * (gy + 0.5f) / rows).toInt().coerceIn(0, bmp.height - 1)
            for (gx in 0 until cols) {
                val x = (left + rectW * (gx + 0.5f) / cols).toInt().coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r > 195 && g > 165 && b < 85 && (r - b) > 130 && (g - b) > 105) {
                    hits++
                }
                total++
            }
        }
        return if (total > 0) hits * 100f / total else 0f
    }

    private fun isCheckerboardVisible(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float
    ): Boolean {
        fun sampleCellRgb(r: Int, c: Int): FloatArray {
            val cx = boardLeft + (c + 0.5f) * cellW
            val cy = boardTop + (r + 0.5f) * cellH
            var sr = 0f
            var sg = 0f
            var sb = 0f
            val offs = floatArrayOf(-0.15f, 0f, 0.15f)
            for (dy in offs) {
                val y = (cy + dy * cellH).toInt().coerceIn(0, bmp.height - 1)
                for (dx in offs) {
                    val x = (cx + dx * cellW).toInt().coerceIn(0, bmp.width - 1)
                    val p = bmp.getPixel(x, y)
                    sr += Color.red(p)
                    sg += Color.green(p)
                    sb += Color.blue(p)
                }
            }
            return floatArrayOf(sr / 9f, sg / 9f, sb / 9f)
        }

        fun halfCheckerOk(rows: IntRange): Boolean {
            val grid = Array(4) { ri ->
                val r = rows.first + ri
                Array(8) { c -> sampleCellRgb(r, c) }
            }
            var mr = 0f
            var mg = 0f
            var mb = 0f
            for (ri in 0 until 4) {
                val r = rows.first + ri
                for (c in 0 until 8) {
                    if ((r + c) % 2 == 0) {
                        val rgb = grid[ri][c]
                        mr += rgb[0]
                        mg += rgb[1]
                        mb += rgb[2]
                    }
                }
            }
            mr /= 16f
            mg /= 16f
            mb /= 16f

            var lightInliers = 0
            for (ri in 0 until 4) {
                val r = rows.first + ri
                for (c in 0 until 8) {
                    if ((r + c) % 2 == 0) {
                        val rgb = grid[ri][c]
                        if (abs(rgb[0] - mr) + abs(rgb[1] - mg) + abs(rgb[2] - mb) <= 70f) {
                            lightInliers++
                        }
                    }
                }
            }

            var diffPairs = 0
            for (ri in 0 until 4) {
                for (c in 0 until 7) {
                    val a = grid[ri][c]
                    val b = grid[ri][c + 1]
                    if (abs(a[0] - b[0]) + abs(a[1] - b[1]) + abs(a[2] - b[2]) >= 40f) {
                        diffPairs++
                    }
                }
            }
            return lightInliers >= 12 && diffPairs >= 20
        }

        return halfCheckerOk(0..3) && halfCheckerOk(4..7)
    }

    private fun isOpeningLayout(board: Array<IntArray>): Boolean {
        var topCnt = 0
        var botCnt = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1 || board[r][c] == MakhosEngine.EMPTY) continue
                if (r <= 2) topCnt++
                if (r >= 5) botCnt++
            }
        }
        return topCnt >= 7 && botCnt >= 7
    }

    private fun isNewMatchBoard(board: Array<IntArray>, curPieceCount: Int): Boolean {
        if (prevPieceCount in 1..12 && curPieceCount >= 14) return true
        if (prevPieceCount in 1..14 && curPieceCount >= 15 && curPieceCount > prevPieceCount && isOpeningLayout(board)) {
            return true
        }
        if (isStartPosition(board)) {
            val prevBase = lastBaselineBoard
            if (myKingCoords.isNotEmpty() || oppKingCoords.isNotEmpty() ||
                (prevBase != null && !isStartPosition(prevBase))
            ) {
                return true
            }
        }
        return false
    }

    private fun resetForNewMatch(curPieceCount: Int) {
        lastKnownOrange = null
        lastLabelReadAtMs = 0L
        wasForcedWin = false
        oppKingCoords.clear()
        oppProvenKingCoords.clear()
        oppKingVotes.clear()
        oppKingVoteStreak.clear()
        oppKingNonVisualStreak.clear()
        prevOppCoords = null
        myKingCoords.clear()
        myProvenKingCoords.clear()
        myKingVotes.clear()
        myKingVoteStreak.clear()
        myKingNonVisualStreak.clear()
        prevMyCoords = null
        sides.allowReEnroll()
        waitingOppBoardSig = null
        waitingOppSinceMs = 0L
        lastSpokenKey = null
        lastSpokenText = null
        lastSpokenAtMs = 0L
        lastSpokenMySig = null
        lastCmdFrom = null
        lastCmdTo = null
        lastOppSig = null
        lastMyCount = 0
        lastOppCount = 0
        lastPonderKey = null
        lastBotClockTickAtMs = 0L
        cachedBotClockTicked = false
        prevBotClockThumb = null
        lastTopClockTickAtMs = 0L
        cachedTopClockTicked = false
        prevTopClockThumb = null
        prevTopClockFlippedThumb = null
        topClockTickStreak = 0
        oppBracketStreak = 0
        oppRingStreak = 0
        activeArrowRoles = emptyMap()
        activeArrowMask = null
        ghostArrowMask = null
        clearLockedArrowState(clearMemo = true)
        lastSpokenOppCoords = null
        lastDrawnKey = null
        lastShownMove = null
        lastShownHighlight = false
        moveConfirmPending = false
        moveConfirmHold.reset()
        ponderHold.reset()
        oppMovedTriggerAtMs = 0L
        oppTrigHold.reset()
        boardHold.reset()
        botClockLockTicks = 0
        lastBotLockTickMs = 0L
        ourMoveSeenAtMs = 0L
        countRoseSinceMs = 0L
        myKingMissingStreak.clear()
        oppKingMissingStreak.clear()
        lastEvalCp = 0
        lastEvalDeltaCp = 0
        hasLastEval = false
        lastBaselineBoard = null
        lastBaselineWasPlayerTurn = false
        illegalTransKey = null
        illegalTransSinceUptimeMs = 0L
        lastShownStatusText = ""
        lastShownStatusAlert = false
        lastShownStatusWarn = false
        clearOverlayStatus()
        seenStartOfGame = (curPieceCount >= 14)
        pendingPonder.set(null)
        boardGen.incrementAndGet()
        FreedUciEngine.newGame()
        MakhosEngine.cancel()
    }

    private fun submitPonder(task: Runnable) {
        pendingPonder.set(task)
        if (ponderScheduled.compareAndSet(false, true)) {
            try {
                ponderExecutor.execute {
                    try {
                        while (true) {
                            val next = pendingPonder.getAndSet(null)
                            if (next == null) {
                                ponderScheduled.set(false)
                                if (pendingPonder.get() != null && ponderScheduled.compareAndSet(false, true)) {
                                    continue
                                }
                                break
                            }
                            next.run()
                        }
                    } catch (_: Exception) {
                        ponderScheduled.set(false)
                    }
                }
            } catch (_: Exception) {
                ponderScheduled.set(false)
            }
        }
    }

    /** True while the user is mid-way through tapping a multi-capture path (landed on an intermediate hop, not final square yet). */
    private fun isMidHopOfShownMultiCapture(board: Array<IntArray>, now: Long): Boolean {
        val shown = lastShownMove ?: return false
        val lockBase = lockedBaselineBoard ?: return false
        if (shown.captures.size < 2 || shown.path.size < 3) return false
        if (now - lastSpokenAtMs > 4500L) return false
        val (fr, fc) = shown.path.first()
        val (tr, tc) = shown.path.last()
        if (board[fr][fc] != MakhosEngine.EMPTY) return false
        if ((fr != tr || fc != tc) && board[tr][tc] != MakhosEngine.EMPTY) return false
        if (countMyPieces(board) > lockedMyCount || countOppPieces(board) > lockedOppCount) return false
        for (i in 1 until shown.path.size - 1) {
            val (hr, hc) = shown.path[i]
            val p = board[hr][hc]
            val isMine = p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING
            if (isMine && lockBase[hr][hc] == MakhosEngine.EMPTY) {
                return true
            }
        }
        return false
    }

    private fun handleOurTurn(
        bitmap: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray,
        bracketCells: List<Pair<Int, Int>>,
        goldCells: List<Pair<Int, Int>>,
        ringOwner: Int,
        now: Long,
        landscape: Boolean,
        ourRingLit: Boolean
    ) {
        val board = readBoard(
            bitmap, boardLeft, boardTop, cellW, cellH, topBg, botBg,
            bracketCells, goldCells, ringOwner, readOnly = false, landscape = landscape
        )
        if (board == null || !isValidBoardState(board)) {
            // Watchdog: never stay silent forever on wrong prototypes
            if (invalidSinceMs == 0L) {
                invalidSinceMs = now
            } else if (now - invalidSinceMs >= 3000L) {
                Log.w("MakhosOverlay", "invalid board for 3s, re-learning sides")
                sides.reset()
                invalidSinceMs = 0L
            }
            return
        }
        invalidSinceMs = 0L

        val rawMySig = buildMySig(board)
        val rawOppSig = buildOppSig(board)
        val rawOccSig = rawMySig + rawOppSig
        var confirmedLockedBoardChange = false

        // Anti-Jitter Board Lock:
        // - Once an arrow is drawn for lockedOccSig, NEVER let a 1-3 frame flicker reset or re-trigger search.
        // - Require >= 4 consecutive identical frames (~105ms at 45 FPS) AND a plausible/legal checkers transition
        //   before unlocking or clearing the existing arrow.
        // - When NO arrow is currently locked (first moment after opponent finishes moving), keep fast 24-45ms snap!
        val activeLockedSig = lockedOccSig
        if (isBettingMode() && activeLockedSig != null && lastDrawnKey != null) {
            if (rawOccSig == activeLockedSig) {
                lockedChangeOccSig = null
                lockedChangeFrames = 0
                lockedChangeSinceMs = 0L
                moveConfirmPending = false
                moveConfirmHold.reset()
                return
            }
            if (isMidHopOfShownMultiCapture(board, now)) {
                lockedChangeOccSig = null
                lockedChangeFrames = 0
                lockedChangeSinceMs = 0L
                return
            }
            val upNow = SystemClock.uptimeMillis()
            if (rawOccSig != lockedChangeOccSig) {
                lockedChangeOccSig = rawOccSig
                lockedChangeFrames = 1
                lockedChangeSinceMs = upNow
                return
            }
            lockedChangeFrames++
            val minFrames = if (ScreenCaptureService.isRunning) 4 else 1
            val minHoldMs = if (ScreenCaptureService.isRunning) 105L else 0L
            val heldMs = upNow - lockedChangeSinceMs
            if (lockedChangeFrames < minFrames || heldMs < minHoldMs) {
                return
            }
            val candMy = countMyPieces(board)
            val candOpp = countOppPieces(board)
            val candTotal = candMy + candOpp
            if (isNewMatchBoard(board, candTotal)) {
                if (lockedChangeFrames < 6 || heldMs < 180L) return
            } else {
                if ((candMy > lockedMyCount || candOpp > lockedOppCount) && heldMs < 1500L) {
                    return
                }
                val lockBase = lockedBaselineBoard
                if (lockBase != null) {
                    val (mMask, oMask) = buildOccupancyMasks(board)
                    val legalFromLock = FreedUciEngine.matchesLegalOccupancy(lockBase, true, mMask, oMask, 2)
                    val motionlessEscape = lockedChangeFrames >= 11 && heldMs >= 380L
                    if (!legalFromLock && !motionlessEscape) {
                        return
                    }
                }
            }
            confirmedLockedBoardChange = true
            lockedChangeOccSig = null
            lockedChangeFrames = 0
            lockedChangeSinceMs = 0L
        } else if (isBettingMode() && ScreenCaptureService.isRunning) {
            val base = lastBaselineBoard
            val holdMs = if (base != null) {
                val (mMask, oMask) = buildOccupancyMasks(board)
                val plies = if (lastBaselineWasPlayerTurn) 2 else 1
                if (FreedUciEngine.matchesLegalOccupancy(base, lastBaselineWasPlayerTurn, mMask, oMask, plies)) {
                    24L
                } else {
                    45L
                }
            } else {
                45L
            }
            if (!boardHold.ready(rawOccSig, holdMs)) {
                return
            }
        }

        // Reset ALL match-scoped trackers & Freed TT if a new match/rematch started
        val curPieceCount = countPieces(board)
        val openingLayout = isOpeningLayout(board)
        if (isNewMatchBoard(board, curPieceCount)) {
            resetForNewMatch(curPieceCount)
        }
        if (curPieceCount >= 14 || openingLayout) {
            seenStartOfGame = true
        }
        if (curPieceCount >= 15 && openingLayout) {
            clearKingTrackersForOpening()
        }
        prevPieceCount = curPieceCount

        // orange is only used for spoken square numbers. readBoard already refreshes it from the
        // printed labels (skin-independent) after the rematch reset; never lock a colour-based guess.
        val orange = lastKnownOrange
            ?: detectPlayerOrangeSafe(bitmap, boardLeft, boardTop, cellW, cellH, bracketCells)

        if (sides.consumeChanged()) {
            swapKingTracking()
            clearLockedArrowState(clearMemo = true)
            lastBaselineBoard = null
            illegalTransKey = null
            illegalTransSinceUptimeMs = 0L
        }

        val oppSig = rawOppSig
        val mySig = rawMySig
        val myCount = countMyPieces(board)
        val oppCount = countOppPieces(board)
        val curOppCoords = collectOppCoords(board)
        val prevSpokenOpp = lastSpokenOppCoords
        // Opponent already moved if ANY opponent piece appeared on a square not present before our move
        val oppAddedNewPiece = prevSpokenOpp != null && curOppCoords.any { !prevSpokenOpp.contains(it) }

        // 0) Our ring is still lit but our pieces already left the suggested position: the move is
        //    sliding/jumping (or just finished). Never search a half-finished board, where a flying
        //    piece reads as an opponent piece. Stay silent until the opponent's turn is seen.
        //    A multi-capture arrow stays up meanwhile, so it still guides hop-by-hop input.
        val prevOppForRing = lastOppSig
        val oppMovedAlready = oppAddedNewPiece ||
            (prevOppForRing != null && didOpponentMoveSince(prevOppForRing, oppSig))
        if (oppMovedAlready) {
            // Opponent already replied (even if oppRingOnly frame was skipped in a fast blitz turn)
            ourMoveSeenAtMs = 0L
        } else if (ourRingLit) {
            if (ourMoveSeenAtMs != 0L) {
                val holdSeenMs = if (isBettingMode() && ScreenCaptureService.isRunning) 1800L else 4000L
                if (now - ourMoveSeenAtMs < holdSeenMs) {
                    stopSpeakingNow()
                    return
                }
                // Ring never flipped (misread, or a multi-capture tapped hop by hop): advise again
                ourMoveSeenAtMs = 0L
                clearLockedArrowState(clearMemo = true)
                lastSpokenKey = null
                lastSpokenText = null
                lastSpokenMySig = null
                lastCmdFrom = null
                lastCmdTo = null
            }
            val shownMySig = lastSpokenMySig
            val from = lastCmdFrom
            if (shownMySig != null && from != null) {
                val piece = board[from.first][from.second]
                val leftFrom = piece != MakhosEngine.P_MAN && piece != MakhosEngine.P_KING
                // Only our own move can put one of our pieces on a new square
                val landed = mySig.indices.any { mySig[it] == 'p' && shownMySig[it] == '.' }
                if (leftFrom || landed) {
                    stopSpeakingNow() // cut speech on the first frame; latch only after hold
                    moveConfirmPending = true
                    val confirmMs = if (isBettingMode() && ScreenCaptureService.isRunning) 60L else 900L
                    if (confirmedLockedBoardChange || moveConfirmHold.ready(mySig, confirmMs)) {
                        moveConfirmPending = false
                        moveConfirmHold.reset()
                        ourMoveSeenAtMs = now
                        clearLockedArrowState(clearMemo = true)
                        if ((lastShownMove?.captures?.size ?: 0) < 2) clearOverlayArrow()
                    }
                    return
                }
            }
        }

        // Legal-Transition Board Sanity Filter: a frame that cannot follow the last trusted board by
        // legal moves (flying piece, half-drawn capture, lag) is held back until it stays stable for 250 ms.
        val baseline = lastBaselineBoard
        val ownCutOff = lastSpokenMySig != null && mySig != lastSpokenMySig &&
            !oppAddedNewPiece
        if (!ownCutOff && baseline != null) {
            val plies = if (lastBaselineWasPlayerTurn) 2 else 1
            val (mMask, oMask) = buildOccupancyMasks(board)
            val occLegal = FreedUciEngine.matchesLegalOccupancy(baseline, lastBaselineWasPlayerTurn, mMask, oMask, plies)
            val legalOrDemotable = occLegal || run {
                val preview = previewKingTrackedBoard(board)
                FreedUciEngine.isLegalTransition(baseline, lastBaselineWasPlayerTurn, preview, plies) ||
                    findDemotableFakeKings(baseline, lastBaselineWasPlayerTurn, preview, plies) != null
            }
            if (legalOrDemotable) {
                illegalTransKey = null
                illegalTransSinceUptimeMs = 0L
            } else {
                val key = buildGridKey(previewKingTrackedBoard(board))
                val upNow = SystemClock.uptimeMillis()
                if (key != illegalTransKey) {
                    illegalTransKey = key
                    illegalTransSinceUptimeMs = upNow
                }
                if (upNow - illegalTransSinceUptimeMs < 250L) {
                    return // the poll loop re-reads the next frame on its own
                }
            }
        } else {
            illegalTransKey = null
            illegalTransSinceUptimeMs = 0L
        }

        // Skin-independent King trackers for BOTH sides (prefer exact rule propagation when occupancy changed)
        val prevMyBefore = prevMyCoords?.size
        val prevOppBefore = prevOppCoords?.size
        val reconcilePlies = if (ownCutOff && lastBaselineWasPlayerTurn) 1 else if (lastBaselineWasPlayerTurn) 2 else 1
        val propagated = baseline != null && tryPropagateKingsByRules(
            baseline,
            lastBaselineWasPlayerTurn,
            board,
            reconcilePlies
        )
        if (!propagated) {
            applyOpponentKingTracking(board, prevMyBefore)
            applyMyKingTracking(board, prevOppBefore)
            if (baseline != null) {
                reconcileFakeKingsByRules(baseline, lastBaselineWasPlayerTurn, board, reconcilePlies)
            }
        }
        sides.learnKings(myKingCoords, oppKingCoords)

        // Piece counts never rise mid-game, so a higher count is a misread (arrow shadow, smoke, sparks):
        // keep the current arrow. Accept it after 1.5s in case the earlier frame had missed a real piece.
        if (lastSpokenKey != null && (myCount > lastMyCount || oppCount > lastOppCount)) {
            if (countRoseSinceMs == 0L) countRoseSinceMs = now
            if (now - countRoseSinceMs < 1500L) return
        } else {
            countRoseSinceMs = 0L
        }

        // 1) INSTANT CUT-OFF when WE moved (quiet move OR our capture — checked BEFORE opponent-change reset
        //    so eating an enemy piece before the timer flips is NEVER mistaken for an opponent move,
        //    while NEVER locking if opponent ALREADY moved during a multi-capture banner!)
        val weQuietMoved = lastSpokenMySig != null && mySig != lastSpokenMySig &&
            (lastOppSig == null || oppSig == lastOppSig)
        val weCaptured = lastSpokenMySig != null && mySig != lastSpokenMySig &&
            myCount == lastMyCount && oppCount < lastOppCount && !oppAddedNewPiece
        val cmdFrom = lastCmdFrom
        val cmdTo = lastCmdTo
        val executedSpokenCmd = cmdFrom != null && cmdTo != null && (now - lastSpokenAtMs <= 12000L) &&
            !oppAddedNewPiece &&
            (lastOppSig == null || oppSig == lastOppSig || oppCount < lastOppCount) &&
            board[cmdFrom.first][cmdFrom.second] == MakhosEngine.EMPTY &&
            (board[cmdTo.first][cmdTo.second] == MakhosEngine.P_MAN || board[cmdTo.first][cmdTo.second] == MakhosEngine.P_KING)

        if (weQuietMoved || weCaptured || executedSpokenCmd) {
            moveConfirmPending = true
            val confirmMs = if (isBettingMode() && ScreenCaptureService.isRunning) 60L else 900L
            if (!confirmedLockedBoardChange && !moveConfirmHold.ready(mySig, confirmMs)) {
                stopSpeakingNow()
                return
            }
            moveConfirmPending = false
            moveConfirmHold.reset()
            stopSpeakingNow()
            clearOverlayArrow()
            clearLockedArrowState(clearMemo = true)
            lastDrawnKey = null
            waitingOppBoardSig = oppSig
            waitingOppSinceMs = now
            botClockLockTicks = 0
            lastBotLockTickMs = 0L
            oppMovedTriggerAtMs = 0L
            lastBotClockTickAtMs = 0L
            cachedBotClockTicked = false
            prevBotClockThumb = null
            FreedUciEngine.stopSearch()
            MakhosEngine.cancel()
            lastCmdFrom = null
            lastCmdTo = null
            lastSpokenKey = null
            lastSpokenText = null
            lastSpokenMySig = null
            lastSpokenOppCoords = null
            lastShownMove = null
            lastOppSig = oppSig
            lastMyCount = myCount
            lastOppCount = oppCount
            return
        } else {
            moveConfirmPending = false
            moveConfirmHold.reset()
        }

        // 2) If opponent's pieces genuinely moved to a new square, clear stale move locks immediately
        val prevOppSig = lastOppSig
        if (prevOppSig != null && didOpponentMoveSince(prevOppSig, oppSig)) {
            waitingOppBoardSig = null
            waitingOppSinceMs = 0L
            botClockLockTicks = 0
            lastBotLockTickMs = 0L
            clearLockedArrowState(clearMemo = true)
            lastCmdFrom = null
            lastCmdTo = null
            lastSpokenKey = null
            lastSpokenText = null
            lastSpokenMySig = null
            lastSpokenOppCoords = null
        }
        lastOppSig = oppSig

        // 3) Strict post-move lock: stay silent until opponent ACTUALLY moves,
        //    OR our own clock ticks down 2 full 1Hz seconds (proving it's our turn even if opponent moved
        //    during a multi-capture banner), OR safety timeout — immune to 1-frame flickers & +14 flash!
        val waitOppSig = waitingOppBoardSig
        if (waitOppSig != null) {
            val oppMoved = didOpponentMoveSince(waitOppSig, oppSig) ||
                (myCount < lastMyCount && oppCount == lastOppCount)
            val ourClockProvedTurn = (botClockLockTicks >= 2)
            val lockTimeoutMs = if (isBettingMode()) 15000L else 25000L
            val timedOut = (now - waitingOppSinceMs >= lockTimeoutMs)
            if (oppMoved || ourClockProvedTurn || timedOut) {
                waitingOppBoardSig = null
                waitingOppSinceMs = 0L
                botClockLockTicks = 0
                lastBotLockTickMs = 0L
                clearLockedArrowState(clearMemo = true)
                lastCmdFrom = null
                lastCmdTo = null
                lastSpokenKey = null
                lastSpokenText = null
                lastSpokenMySig = null
                lastSpokenOppCoords = null
            } else {
                stopSpeakingNow()
                clearOverlayArrow()
                return
            }
        }

        // 4) Gold-bracket guard: if OUR piece currently has the gold bracket [ ], we just moved it
        for ((gr, gc) in goldCells) {
            val p = board[gr][gc]
            if (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) {
                stopSpeakingNow()
                clearOverlayArrow()
                clearLockedArrowState(clearMemo = true)
                return
            }
        }

        // Use orange-independent 32-square gridKey so printed-label refreshes never trigger duplicate searches
        val gridKey = buildGridKey(board)

        // 5) Same-board persistence: Betting mode keeps exact same arrow locked on screen (0 re-search, 0 TTS)
        if (gridKey == lastSpokenKey) {
            if (isBettingMode()) {
                val cachedMove = lastShownMove
                if (cachedMove != null && lastDrawnKey != gridKey) {
                    lastDrawnKey = gridKey
                    lockedGridKey = gridKey
                    lockedOccSig = mySig + oppSig
                    lockedBaselineBoard = Array(8) { board[it].copyOf() }
                    lockedMyCount = myCount
                    lockedOppCount = oppCount
                    showOverlayArrow(
                        cachedMove,
                        boardLeft,
                        boardTop,
                        cellW,
                        cellH,
                        bitmap.width,
                        bitmap.height,
                        lastShownHighlight,
                        lastShownStatusText,
                        lastShownStatusAlert,
                        lastShownStatusWarn
                    )
                }
                return
            }
            lastSpokenText?.let { text ->
                if (now - lastSpokenAtMs >= 5000L) {
                    lastSpokenAtMs = now
                    speak(text)
                }
                return
            }
        }

        if (FreedUciEngine.isBooting()) return

        // Single-Arrow Turn Memo: if the exact same board grid + playMode was already solved on this turn,
        // reuse the identical decision instead of re-rolling SMP threads or varied opening book!
        val memoed = if (memoGridKey == gridKey && memoPlayMode == currentPlayMode) memoPick else null
        val pick: PickResult
        if (memoed != null) {
            pick = memoed
        } else {
            val searched = selectMoveByPlayMode(board) ?: return
            if (!autoRunning) return
            if (isBettingMode() && ScreenCaptureService.isRunning) {
                if (ScreenCaptureService.isLatestFrameOppRingOnly() || isLatestFramePortraitOppBrackets(landscape)) {
                    return
                }
            }
            memoGridKey = gridKey
            memoPlayMode = currentPlayMode
            memoPick = searched
            pick = searched
        }

        val move = pick.move
        val justSecuredForcedWin = pick.isForcedWin && !wasForcedWin
        if (pick.hasScore) {
            wasForcedWin = pick.isForcedWin
        }
        lastBaselineBoard = Array(8) { board[it].copyOf() }
        lastBaselineWasPlayerTurn = true
        if (pick.hasScore && !pick.isBookHit) {
            lastEvalDeltaCp = if (hasLastEval && abs(lastEvalCp) < 300_000 && abs(pick.evalCp) < 300_000) {
                pick.evalCp - lastEvalCp
            } else {
                0
            }
            lastEvalCp = pick.evalCp
            hasLastEval = true
        }
        val (statusText, statusAlert, statusWarn) = formatStatusPill(pick, board)
        lastShownStatusText = statusText
        lastShownStatusAlert = statusAlert
        lastShownStatusWarn = statusWarn

        val moveSpeech = formatMoveSpeech(move, orange, landscape)
        val baseSpeech = if (move.captures.size >= 2 && ttsThai) {
            "กิน ${move.captures.size} ต่อ $moveSpeech"
        } else {
            moveSpeech
        }
        // Only say "เขาพลาดแล้ว" when Freed V3 proves 100% forced win (Mate / TB win — 0% draw/loss chance)
        val speech = if (justSecuredForcedWin && ttsThai) {
            "เขาพลาดแล้ว $baseSpeech"
        } else {
            baseSpeech
        }

        lastSpokenKey = gridKey
        lastSpokenText = speech
        lastSpokenAtMs = System.currentTimeMillis()
        lastCmdFrom = move.fromRow to move.fromCol
        lastCmdTo = move.toRow to move.toCol
        lastSpokenMySig = mySig
        lastSpokenOppCoords = curOppCoords
        lastMyCount = myCount
        lastOppCount = oppCount
        lastShownMove = move
        lastShownHighlight = (pick.isForcedWin || move.captures.size >= 2)

        if (isBettingMode()) {
            lastDrawnKey = gridKey
            lockedGridKey = gridKey
            lockedOccSig = mySig + oppSig
            lockedBaselineBoard = Array(8) { board[it].copyOf() }
            lockedMyCount = myCount
            lockedOppCount = oppCount
            lockedChangeOccSig = null
            lockedChangeFrames = 0
            lockedChangeSinceMs = 0L
            showOverlayArrow(
                move,
                boardLeft,
                boardTop,
                cellW,
                cellH,
                bitmap.width,
                bitmap.height,
                lastShownHighlight,
                statusText,
                statusAlert,
                statusWarn
            )
        } else {
            lastDrawnKey = null
            clearLockedArrowState(clearMemo = false)
            clearOverlayArrow()
            speak(speech)
        }
    }

    private fun ponderOnOpponentTurn(
        bitmap: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray,
        bracketCells: List<Pair<Int, Int>>,
        goldCells: List<Pair<Int, Int>>,
        ringOwner: Int
    ) {
        val orange = lastKnownOrange ?: true // only part of the dedupe key here
        val board = readBoard(
            bitmap, boardLeft, boardTop, cellW, cellH, topBg, botBg,
            bracketCells, goldCells, ringOwner, readOnly = false, landscape = bitmap.width > bitmap.height
        ) ?: return
        if (!isValidBoardState(board)) return
        // ห้ามป้อนเฟรมกลางแอนิเมชันเข้าตัวติดตามฮอส
        if (isBettingMode() && ScreenCaptureService.isRunning &&
            !ponderHold.ready(buildMySig(board) + buildOppSig(board), 60L)
        ) return
        // Detect new match / rematch during Opponent's Turn 1 so ucinewgame clears TT in background
        val curPieceCount = countPieces(board)
        val openingLayout = isOpeningLayout(board)
        if (isNewMatchBoard(board, curPieceCount)) {
            resetForNewMatch(curPieceCount)
        }
        if (curPieceCount >= 14 || openingLayout) {
            seenStartOfGame = true
        }
        if (curPieceCount >= 15 && openingLayout) {
            clearKingTrackersForOpening()
        }
        prevPieceCount = curPieceCount
        if (sides.consumeChanged()) {
            swapKingTracking()
            lastBaselineBoard = null
            illegalTransKey = null
            illegalTransSinceUptimeMs = 0L
        }
        val baseline = lastBaselineBoard
        val prevMyBefore = prevMyCoords?.size
        val prevOppBefore = prevOppCoords?.size
        val reconcilePlies = if (lastBaselineWasPlayerTurn) 1 else 2
        val propagated = baseline != null && tryPropagateKingsByRules(
            baseline,
            lastBaselineWasPlayerTurn,
            board,
            reconcilePlies
        )
        if (!propagated) {
            applyOpponentKingTracking(board, prevMyBefore)
            applyMyKingTracking(board, prevOppBefore)
            if (baseline != null) {
                reconcileFakeKingsByRules(baseline, lastBaselineWasPlayerTurn, board, reconcilePlies)
            }
        }
        sides.learnKings(myKingCoords, oppKingCoords)
        // Stable opponent-turn board = trusted baseline for the next legal-transition check
        lastBaselineBoard = Array(8) { board[it].copyOf() }
        lastBaselineWasPlayerTurn = false
        if (!FreedUciEngine.isReady()) return
        // Opening positions are answered in <1ms by DOE Book; do not burn 4 cores pondering them
        if (curPieceCount >= 15 && !hasAnyKingsOnBoard(board)) return
        val key = buildBoardKey(orange, board)
        if (key == lastPonderKey) return
        lastPonderKey = key
        // Runs off the capture thread in ALL modes (coalesced to at most 1 pending task),
        // records our played move into legal-move history, and pre-warms Freed's 256 MB Hash + Multi-Candidate cache.
        val snap = Array(8) { board[it].copyOf() }
        val tbMax = if (FreedUciEngine.getActiveTbTag() == "TB6") 6 else 5
        val ponderMs = when (currentThinkSpeed) {
            MainActivity.SPEED_BETTING -> if (curPieceCount in (tbMax + 1)..(tbMax + 3)) 3800L else 2600L
            MainActivity.SPEED_MAX -> 4800L
            else -> if (curPieceCount in (tbMax + 1)..(tbMax + 3)) 3800L else 3500L
        }
        val gen = boardGen.get()
        FreedUciEngine.abortPonderAsync()
        submitPonder(Runnable {
            if (autoRunning && gen == boardGen.get()) {
                FreedUciEngine.ponderPosition(snap, moveTimeMs = ponderMs)
            }
        })
    }

    private fun buildOccupancyMasks(board: Array<IntArray>): Pair<Int, Int> {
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
        return mine to opp
    }

    private fun hasAnyKingsOnBoard(board: Array<IntArray>): Boolean {
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                if (p == MakhosEngine.P_KING || p == MakhosEngine.O_KING) return true
            }
        }
        return false
    }

    /**
     * Exact rule-driven King propagator: when occupancy transitions legally from [baseline] in 1..[maxPlies]
     * moves, copies the exact piece/King grid and immediately purges captured Kings with zero ghost window.
     * Unchanged 0-ply frames fall through to regular trackers so cold-start visual voting and fake-King demotion run.
     */
    private fun tryPropagateKingsByRules(
        baseline: Array<IntArray>,
        baselineTurn: Boolean,
        board: Array<IntArray>,
        maxPlies: Int
    ): Boolean {
        val (mineMask, oppMask) = buildOccupancyMasks(board)
        val (baseMine, baseOpp) = buildOccupancyMasks(baseline)
        if (mineMask == baseMine && oppMask == baseOpp) return false
        val exact = FreedUciEngine.reconcileBoardFromBaseline(
            baseline,
            baselineTurn,
            mineMask,
            oppMask,
            maxPlies
        ) ?: return false
        val nextMy = HashSet<Int>()
        val nextOpp = HashSet<Int>()
        myKingCoords.clear()
        myProvenKingCoords.clear()
        oppKingCoords.clear()
        oppProvenKingCoords.clear()
        for (r in 0..7) {
            for (c in 0..7) {
                board[r][c] = exact[r][c]
                if ((r + c) % 2 != 1) continue
                val k = r * 8 + c
                when (exact[r][c]) {
                    MakhosEngine.P_MAN -> nextMy.add(k)
                    MakhosEngine.P_KING -> {
                        nextMy.add(k)
                        myKingCoords.add(k)
                        myProvenKingCoords.add(k)
                    }
                    MakhosEngine.O_MAN -> nextOpp.add(k)
                    MakhosEngine.O_KING -> {
                        nextOpp.add(k)
                        oppKingCoords.add(k)
                        oppProvenKingCoords.add(k)
                    }
                }
            }
        }
        prevMyCoords = nextMy
        prevOppCoords = nextOpp
        myKingMissingStreak.clear()
        oppKingMissingStreak.clear()
        myKingNonVisualStreak.clear()
        oppKingNonVisualStreak.clear()
        myKingVotes.clear()
        oppKingVotes.clear()
        myKingVoteStreak.clear()
        oppKingVoteStreak.clear()
        return true
    }

    private fun clearKingTrackersForOpening() {
        oppKingCoords.clear()
        oppProvenKingCoords.clear()
        oppKingVotes.clear()
        oppKingVoteStreak.clear()
        oppKingNonVisualStreak.clear()
        oppKingMissingStreak.clear()
        myKingCoords.clear()
        myProvenKingCoords.clear()
        myKingVotes.clear()
        myKingVoteStreak.clear()
        myKingNonVisualStreak.clear()
        myKingMissingStreak.clear()
    }

    private fun isArrowMaskedCell(key: Int): Boolean {
        val arrowVisible = lastDrawnKey != null || SystemClock.uptimeMillis() < arrowGhostUntilMs
        return arrowVisible && (activeArrowRoles[key] ?: 0) >= 2
    }

    private fun boardsEqualGrid(a: Array<IntArray>, b: Array<IntArray>): Boolean {
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1 && a[r][c] != b[r][c]) return false
            }
        }
        return true
    }

    /**
     * Auto-Demote Fake Kings: if [prev] -> [next] is illegal under Thai Checkers rules (for instance
     * a supposed King stopped mid-board where a real King would have had a mandatory capture or
     * continuation jump), tests whether demoting a tracked King on [prev] (and its matching square on
     * [next]) restores a legal transition.
     */
    private fun findDemotableFakeKings(
        prev: Array<IntArray>,
        prevTurn: Boolean,
        next: Array<IntArray>,
        maxPlies: Int
    ): Pair<Set<Int>, Set<Int>>? {
        if (boardsEqualGrid(prev, next)) return null
        if (FreedUciEngine.isLegalTransition(prev, prevTurn, next, maxPlies)) return null
        val kingCode = if (prevTurn) MakhosEngine.P_KING else MakhosEngine.O_KING
        val manCode = if (prevTurn) MakhosEngine.P_MAN else MakhosEngine.O_MAN
        val promoRow = if (prevTurn) 0 else 7

        val prevKings = ArrayList<Int>(4)
        val newNextKings = ArrayList<Int>(4)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val k = r * 8 + c
                if (prev[r][c] == kingCode) prevKings.add(k)
                if (next[r][c] == kingCode && prev[r][c] != kingCode && r != promoRow) {
                    newNextKings.add(k)
                }
            }
        }
        if (prevKings.isEmpty()) return null

        for (k in prevKings) {
            val prevTry = Array(8) { prev[it].copyOf() }
            prevTry[k / 8][k % 8] = manCode

            if (next[k / 8][k % 8] == kingCode) {
                val nextTry = Array(8) { next[it].copyOf() }
                nextTry[k / 8][k % 8] = manCode
                if (FreedUciEngine.isLegalTransition(prevTry, prevTurn, nextTry, maxPlies)) {
                    return setOf(k) to setOf(k)
                }
            } else {
                for (nk in newNextKings) {
                    val nextTry = Array(8) { next[it].copyOf() }
                    nextTry[nk / 8][nk % 8] = manCode
                    if (FreedUciEngine.isLegalTransition(prevTry, prevTurn, nextTry, maxPlies)) {
                        return setOf(k) to setOf(nk)
                    }
                }
                if (FreedUciEngine.isLegalTransition(prevTry, prevTurn, next, maxPlies)) {
                    return setOf(k) to emptySet()
                }
            }
        }
        return null
    }

    private fun reconcileFakeKingsByRules(
        prev: Array<IntArray>,
        prevTurn: Boolean,
        board: Array<IntArray>,
        maxPlies: Int
    ) {
        val demote = findDemotableFakeKings(prev, prevTurn, board, maxPlies) ?: return
        val (prevDrop, nextDrop) = demote
        val allDrop = HashSet<Int>(prevDrop.size + nextDrop.size)
        allDrop.addAll(prevDrop)
        allDrop.addAll(nextDrop)
        if (prevTurn) {
            myKingCoords.removeAll(allDrop)
            myProvenKingCoords.removeAll(allDrop)
            for (k in allDrop) {
                myKingVotes.remove(k)
                myKingVoteStreak.remove(k)
                myKingNonVisualStreak.remove(k)
            }
            for (k in nextDrop) {
                if (board[k / 8][k % 8] == MakhosEngine.P_KING) {
                    board[k / 8][k % 8] = MakhosEngine.P_MAN
                }
            }
        } else {
            oppKingCoords.removeAll(allDrop)
            oppProvenKingCoords.removeAll(allDrop)
            for (k in allDrop) {
                oppKingVotes.remove(k)
                oppKingVoteStreak.remove(k)
                oppKingNonVisualStreak.remove(k)
            }
            for (k in nextDrop) {
                if (board[k / 8][k % 8] == MakhosEngine.O_KING) {
                    board[k / 8][k % 8] = MakhosEngine.O_MAN
                }
            }
        }
    }

    /**
     * Non-mutating twin of the King trackers: returns the board as it would look after tracking,
     * so the legal-transition filter can judge a frame without polluting tracker state.
     */
    private fun previewKingTrackedBoard(rawBoard: Array<IntArray>): Array<IntArray> {
        val out = Array(8) { rawBoard[it].copyOf() }
        val myNow = countMyPieces(rawBoard)
        val oppNow = countOppPieces(rawBoard)

        val curOpp = HashSet<Int>()
        val visualOpp = HashSet<Int>()
        val curMine = HashSet<Int>()
        val visualMine = HashSet<Int>()
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val key = r * 8 + c
                when (rawBoard[r][c]) {
                    MakhosEngine.O_MAN -> curOpp.add(key)
                    MakhosEngine.O_KING -> {
                        curOpp.add(key)
                        if (!seenStartOfGame) visualOpp.add(key)
                    }
                    MakhosEngine.P_MAN -> curMine.add(key)
                    MakhosEngine.P_KING -> {
                        curMine.add(key)
                        if (!seenStartOfGame) visualMine.add(key)
                    }
                }
            }
        }

        val oppKings = HashSet(oppKingCoords)
        val oppProven = HashSet(oppProvenKingCoords)
        val oppMissing = HashMap(oppKingMissingStreak)
        val prevOppSize = prevOppCoords?.size
        val prevMineSize = prevMyCoords?.size
        updateKings(
            curOpp, prevOppCoords, oppKings, oppProven, oppMissing, 1, 7,
            prevMineSize == null || myNow < prevMineSize,
            allowTrajectoryPromotion = !seenStartOfGame
        )
        if (seenStartOfGame) {
            oppKings.retainAll(oppProven)
        } else {
            for (k in visualOpp) {
                if ((oppKingVoteStreak[k] ?: 0) + 1 >= 3) oppKings.add(k)
            }
        }
        for (k in curOpp) out[k / 8][k % 8] = if (oppKings.contains(k)) MakhosEngine.O_KING else MakhosEngine.O_MAN

        val myKings = HashSet(myKingCoords)
        val myProven = HashSet(myProvenKingCoords)
        val myMissing = HashMap(myKingMissingStreak)
        updateKings(
            curMine, prevMyCoords, myKings, myProven, myMissing, -1, 0,
            prevOppSize == null || oppNow < prevOppSize,
            allowTrajectoryPromotion = !seenStartOfGame
        )
        if (seenStartOfGame) {
            myKings.retainAll(myProven)
        } else {
            for (k in visualMine) {
                if ((myKingVoteStreak[k] ?: 0) + 1 >= 3) myKings.add(k)
            }
        }
        for (k in curMine) out[k / 8][k % 8] = if (myKings.contains(k)) MakhosEngine.P_KING else MakhosEngine.P_MAN
        return out
    }

    private fun updateKings(
        cur: Set<Int>,
        prev: Set<Int>?,
        kings: MutableSet<Int>,
        provenKings: MutableSet<Int>,
        missing: HashMap<Int, Long>,
        forward: Int,
        promoRow: Int,
        enemyCaptured: Boolean,
        allowTrajectoryPromotion: Boolean = !seenStartOfGame
    ): Set<Int> {
        val now = SystemClock.uptimeMillis()
        val missWindow = if (isBettingMode() && ScreenCaptureService.isRunning) 1500L else 5000L
        for (k in cur) missing.remove(k)
        var nextBase: Set<Int> = cur
        if (prev != null) {
            val removed = prev.filter { !cur.contains(it) }
            val added = cur.filter { !prev.contains(it) }
            for (k in removed) if (k !in missing) missing[k] = now
            if (removed.isNotEmpty()) {
                if (added.size == 1) {
                    val to = added[0]
                    val toR = to / 8
                    val toC = to % 8
                    val newest = removed.maxOf { missing[it] ?: now }
                    val movers = removed.filter { (missing[it] ?: now) == newest }
                    var manCanReach = false
                    for (from in movers) {
                        if (kings.contains(from)) continue
                        val rows = (toR - from / 8) * forward
                        val cols = abs(toC - from % 8)
                        val quiet = rows == 1 && cols == 1
                        val jump = rows >= 2 && rows % 2 == 0 && cols <= rows && (rows + cols) % 4 == 0
                        if (quiet || jump) manCanReach = true
                    }
                    val wasProven: Boolean
                    val isKing: Boolean
                    if (movers.size == 1) {
                        val from = movers[0]
                        val dr = toR - from / 8
                        val dc = toC - from % 8
                        val ad = abs(dr)
                        val diag = ad == abs(dc)
                        val movedBackward = dr * forward < 0 && diag
                        // Never promote a Man jumping ad == 2 even when enemyCaptured lags a frame; require ad >= 3
                        val longKingSlide = diag && ((ad >= 3 && ad % 2 == 1) || (!enemyCaptured && ad >= 3))
                        wasProven = provenKings.contains(from)
                        isKing = if (allowTrajectoryPromotion) {
                            kings.contains(from) || movedBackward || longKingSlide
                        } else {
                            wasProven || kings.contains(from)
                        }
                    } else {
                        wasProven = !manCanReach && movers.any {
                            provenKings.contains(it) && (enemyCaptured || abs(toR - it / 8) == abs(toC - it % 8))
                        }
                        isKing = !manCanReach && movers.any {
                            kings.contains(it) && (enemyCaptured || abs(toR - it / 8) == abs(toC - it % 8))
                        }
                    }
                    val removedSet = removed.toSet()
                    kings.remove(to)
                    provenKings.remove(to)
                    if (isKing) kings.add(to)
                    if (wasProven || toR == promoRow) provenKings.add(to)
                    kings.removeAll(removedSet)
                    provenKings.removeAll(removedSet)
                    for (k in removed) missing.remove(k)
                } else if (removed.any { now - (missing[it] ?: now) < missWindow }) {
                    nextBase = prev
                } else {
                    val removedSet = removed.toSet()
                    kings.removeAll(removedSet)
                    provenKings.removeAll(removedSet)
                    for (k in removed) missing.remove(k)
                }
            }
        }
        // Promotion row is strictly screen row (0 for MINE moving up, 7 for OPP moving down),
        // never confused with flipped printed labels (1..4 at bottom when playing Silver).
        for (k in cur) {
            if (k / 8 == promoRow) {
                kings.add(k)
                provenKings.add(k)
            }
        }
        return nextBase
    }

    /** Sides were labelled the wrong way round: move each King set to its real owner. */
    private fun swapKingTracking() {
        val wasMine = HashSet(myKingCoords)
        val wasMineProven = HashSet(myProvenKingCoords)
        // Drop entries the wrong labelling "promoted" merely for standing on their own home row
        myKingCoords.clear()
        myKingCoords.addAll(oppKingCoords.filter { it / 8 != 7 })
        oppKingCoords.clear()
        oppKingCoords.addAll(wasMine.filter { it / 8 != 0 })
        myProvenKingCoords.clear()
        myProvenKingCoords.addAll(oppProvenKingCoords.filter { it / 8 != 7 })
        oppProvenKingCoords.clear()
        oppProvenKingCoords.addAll(wasMineProven.filter { it / 8 != 0 })
        myKingVotes.clear()
        oppKingVotes.clear()
        myKingVoteStreak.clear()
        oppKingVoteStreak.clear()
        myKingNonVisualStreak.clear()
        oppKingNonVisualStreak.clear()
        myKingMissingStreak.clear()
        oppKingMissingStreak.clear()
        prevMyCoords = null
        prevOppCoords = null
    }

    /**
     * ปลดฮอสปลอมกลางกระดาน (สะสมครบ 4 เฟรม):
     *  - เห็นลายเบี้ยมาตรฐานชัด: ปลดได้แม้เป็น proven
     *  - ช่องไม่มีลูกศรทับ, ยังไม่ proven และไม่เห็นลายฮอส: ปลดตามกติกาเดิม
     * ช่องใต้ลูกศรที่อ่านไม่ชัดจะคงสถานะไว้ ฮอสจริงจึงไม่หลุด
     */
    private fun demoteFakeKings(
        board: Array<IntArray>,
        cur: Set<Int>,
        kingCode: Int,
        promoRow: Int,
        kings: MutableSet<Int>,
        proven: MutableSet<Int>,
        streak: HashMap<Int, Int>
    ) {
        streak.keys.retainAll(cur)
        for (k in cur) {
            if (k !in kings || k / 8 == promoRow || board[k / 8][k % 8] == kingCode) {
                streak.remove(k)
                continue
            }
            if (isArrowMaskedCell(k)) continue
            val noArrow = (activeArrowRoles[k] ?: 0) == 0 ||
                (lastDrawnKey == null && SystemClock.uptimeMillis() >= arrowGhostUntilMs)
            if (k !in manArtCells && !(noArrow && k !in proven)) continue
            val miss = (streak[k] ?: 0) + 1
            if (miss >= 4) {
                kings.remove(k)
                proven.remove(k)
                streak.remove(k)
            } else {
                streak[k] = miss
            }
        }
    }

    private fun applyOpponentKingTracking(board: Array<IntArray>, prevMyCount: Int? = prevMyCoords?.size) {
        val cur = HashSet<Int>()
        val visualKings = HashSet<Int>()
        var myNow = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                if (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) myNow++
                if (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) {
                    val key = r * 8 + c
                    cur.add(key)
                    if (!seenStartOfGame && p == MakhosEngine.O_KING) {
                        visualKings.add(key)
                    }
                }
            }
        }
        val myCaptured = prevMyCount == null || myNow < prevMyCount
        prevOppCoords = updateKings(
            cur, prevOppCoords, oppKingCoords, oppProvenKingCoords, oppKingMissingStreak,
            1, 7, myCaptured, allowTrajectoryPromotion = !seenStartOfGame
        )
        if (seenStartOfGame) {
            // Rule-First: never promote mid-board pieces visually when tracked from start of game
            oppKingVotes.clear()
            oppKingVoteStreak.clear()
            oppKingCoords.retainAll(oppProvenKingCoords)
        } else {
            // True cold-start only: require >= 3 consecutive frames before visual promotion (no 1-frame coldSeed)
            val nowVote = SystemClock.uptimeMillis()
            oppKingVotes.keys.retainAll(visualKings)
            oppKingVoteStreak.keys.retainAll(cur)
            for (k in cur) {
                if (k in visualKings) {
                    if (k !in oppKingVotes) oppKingVotes[k] = nowVote
                    val st = (oppKingVoteStreak[k] ?: 0) + 1
                    oppKingVoteStreak[k] = st
                    if (st >= 3) oppKingCoords.add(k)
                } else {
                    oppKingVoteStreak.remove(k)
                }
            }
        }
        demoteFakeKings(
            board, cur, MakhosEngine.O_KING, 7,
            oppKingCoords, oppProvenKingCoords, oppKingNonVisualStreak
        )
        for (k in cur) {
            board[k / 8][k % 8] = if (oppKingCoords.contains(k)) MakhosEngine.O_KING else MakhosEngine.O_MAN
        }
    }

    private fun applyMyKingTracking(board: Array<IntArray>, prevOppCount: Int? = prevOppCoords?.size) {
        val cur = HashSet<Int>()
        val visualKings = HashSet<Int>()
        var oppNow = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                if (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) oppNow++
                if (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) {
                    val key = r * 8 + c
                    cur.add(key)
                    if (!seenStartOfGame && p == MakhosEngine.P_KING) {
                        visualKings.add(key)
                    }
                }
            }
        }
        val oppCaptured = prevOppCount == null || oppNow < prevOppCount
        prevMyCoords = updateKings(
            cur, prevMyCoords, myKingCoords, myProvenKingCoords, myKingMissingStreak,
            -1, 0, oppCaptured, allowTrajectoryPromotion = !seenStartOfGame
        )
        if (seenStartOfGame) {
            // Rule-First: never promote mid-board pieces visually when tracked from start of game
            myKingVotes.clear()
            myKingVoteStreak.clear()
            myKingCoords.retainAll(myProvenKingCoords)
        } else {
            // True cold-start only: require >= 3 consecutive frames before visual promotion (no 1-frame coldSeed)
            val nowVote = SystemClock.uptimeMillis()
            myKingVotes.keys.retainAll(visualKings)
            myKingVoteStreak.keys.retainAll(cur)
            for (k in cur) {
                if (k in visualKings) {
                    if (k !in myKingVotes) myKingVotes[k] = nowVote
                    val st = (myKingVoteStreak[k] ?: 0) + 1
                    myKingVoteStreak[k] = st
                    if (st >= 3) myKingCoords.add(k)
                } else {
                    myKingVoteStreak.remove(k)
                }
            }
        }
        demoteFakeKings(
            board, cur, MakhosEngine.P_KING, 0,
            myKingCoords, myProvenKingCoords, myKingNonVisualStreak
        )
        for (k in cur) {
            board[k / 8][k % 8] = if (myKingCoords.contains(k)) MakhosEngine.P_KING else MakhosEngine.P_MAN
        }
    }

    private fun selectMoveByPlayMode(board: Array<IntArray>): PickResult? {
        val pieceCount = countPieces(board)
        syncEnginePlayMode(currentPlayMode)

        val tbMax = if (FreedUciEngine.getActiveTbTag() == "TB6") 6 else 5
        val hasKings = hasAnyKingsOnBoard(board)
        val cx = FreedUciEngine.inspectRootComplexity(board, isPlayerTurn = true)
        val evalSwing = if (hasLastEval && abs(lastEvalCp) < 300_000) abs(lastEvalDeltaCp) else 0

        // Smart / Dynamic Time Allocation:
        // - Single forced move / Book / TB6 answers near-instantly
        // - Critical / tactical / promotion / eval-swing / pre-TB endgames get deeper soft+hard budgets
        val (softMs, hardMs) = if (cx.legalCount <= 1) {
            25L to 50L
        } else {
            when (currentThinkSpeed) {
                MainActivity.SPEED_BETTING -> when {
                    pieceCount <= tbMax -> 80L to 160L
                    pieceCount >= 15 && !hasKings -> 140L to 260L
                    wasForcedWin || (hasLastEval && lastEvalCp >= 1200 && !cx.isCapture) -> 130L to 230L
                    pieceCount in (tbMax + 1)..(tbMax + 2) -> 540L to 980L
                    cx.isCapture || cx.oppHasThreat || cx.hasPromoMove || evalSwing >= 75 ||
                        (hasLastEval && lastEvalCp in -450..260) -> 440L to 850L
                    else -> 240L to 480L
                }
                MainActivity.SPEED_MAX -> when {
                    pieceCount <= tbMax -> 200L to 400L
                    pieceCount in (tbMax + 1)..(tbMax + 2) -> 1550L to 2700L
                    cx.isCapture || cx.oppHasThreat || (hasLastEval && lastEvalCp in -450..260) -> 1350L to 2350L
                    else -> 950L to 1800L
                }
                else -> when {
                    pieceCount <= tbMax -> 140L to 240L
                    pieceCount in (tbMax + 1)..(tbMax + 2) -> 720L to 1200L
                    cx.isCapture || cx.oppHasThreat || (hasLastEval && lastEvalCp in -450..260) -> 560L to 960L
                    else -> 380L to 720L
                }
            }
        }

        val gen = boardGen.incrementAndGet()
        val freedRes = FreedUciEngine.searchBestMove(
            board,
            isPlayerTurn = true,
            moveTimeMs = hardMs,
            softTimeMs = softMs
        )
        if (gen != boardGen.get()) return null
        if (freedRes != null) {
            return PickResult(
                move = freedRes.move,
                evalCp = freedRes.evalCp,
                hasScore = freedRes.hasScore,
                isForcedWin = freedRes.isForcedWin,
                isBookHit = freedRes.isBookHit,
                isTbHit = freedRes.isTbHit,
                wdlOutcome = freedRes.wdlOutcome,
                depth = freedRes.depth,
                dtmPlies = freedRes.dtmPlies,
                isPonderHit = freedRes.isPonderHit,
                isForcedSingle = freedRes.isForcedSingle
            )
        }
        Log.w("MakhosOverlay", "Freed returned null (ready=${FreedUciEngine.isReady()}); using fallback MakhosEngine")
        val fallback = MakhosEngine.findBestMove(board, isPlayerTurn = true, moveTimeMs = hardMs) ?: return null
        if (gen != boardGen.get()) return null
        return PickResult(
            move = fallback,
            evalCp = fallback.score,
            hasScore = true,
            isForcedWin = false,
            isFallback = true
        )
    }

    /** Text and border tone (text, alertRed, warnAmber) for the compact mini status pill. */
    private fun formatStatusPill(pick: PickResult, board: Array<IntArray>): Triple<String, Boolean, Boolean> {
        var myPieces = 0
        var oppPieces = 0
        var myKings = 0
        var oppKings = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                when (board[r][c]) {
                    MakhosEngine.P_MAN -> myPieces++
                    MakhosEngine.P_KING -> {
                        myPieces++
                        myKings++
                    }
                    MakhosEngine.O_MAN -> oppPieces++
                    MakhosEngine.O_KING -> {
                        oppPieces++
                        oppKings++
                    }
                }
            }
        }
        val mat = "${myPieces}v${oppPieces}" + if (myKings + oppKings > 0) " K$myKings:$oppKings" else ""
        if (pick.isFallback) return Triple("FALLBACK · $mat", true, false)
        if (pick.isForcedSingle) return Triple("FORCED · $mat", false, false)
        if (pick.isBookHit) {
            val txt = if (pick.hasScore) {
                String.format(Locale.US, "BOOK %+.1f · %s", pick.evalCp / 100.0, mat)
            } else {
                "BOOK · $mat"
            }
            return Triple(txt, false, false)
        }
        val wdl = pick.wdlOutcome
        return when {
            pick.isTbHit -> {
                val verdict = wdl ?: if (pick.isForcedWin) "WIN" else "DRAW"
                val dtm = if (pick.dtmPlies in 1..250 && verdict != "DRAW") " #${pick.dtmPlies}" else ""
                Triple("${FreedUciEngine.getActiveTbTag()} $verdict$dtm · $mat", false, verdict == "LOSS")
            }
            wdl == "WIN" || pick.isForcedWin -> {
                val dtm = when {
                    pick.dtmPlies in 1..250 -> " #${pick.dtmPlies}"
                    pick.depth > 0 -> " d${pick.depth}"
                    else -> ""
                }
                Triple("WIN$dtm · $mat", false, false)
            }
            wdl == "LOSS" || (pick.hasScore && pick.evalCp <= -400_000) -> {
                val dtm = when {
                    pick.dtmPlies in 1..250 -> " #${pick.dtmPlies}"
                    pick.depth > 0 -> " d${pick.depth}"
                    else -> ""
                }
                Triple("LOSS$dtm · $mat", false, true)
            }
            pick.hasScore -> {
                val hitMark = if (pick.isPonderHit) "⚡" else ""
                val capMark = if (pick.move.captures.size >= 2) " x${pick.move.captures.size}" else ""
                val dMark = if (pick.depth > 0) " d${pick.depth}" else ""
                Triple(
                    String.format(Locale.US, "%+.1f%s%s%s · %s", pick.evalCp / 100.0, hitMark, capMark, dMark, mat),
                    false,
                    pick.evalCp <= -150
                )
            }
            else -> Triple("V3 · $mat", false, false)
        }
    }

    private fun isValidBoardState(board: Array<IntArray>): Boolean {
        var playerCount = 0
        var oppCount = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                when (board[r][c]) {
                    MakhosEngine.P_MAN, MakhosEngine.P_KING -> playerCount++
                    MakhosEngine.O_MAN, MakhosEngine.O_KING -> oppCount++
                }
            }
        }
        return playerCount in 1..8 && oppCount in 1..8
    }

    private fun countPieces(board: Array<IntArray>): Int {
        var count = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1 && board[r][c] != MakhosEngine.EMPTY) count++
            }
        }
        return count
    }

    private fun countMyPieces(board: Array<IntArray>): Int {
        var count = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1) {
                    val p = board[r][c]
                    if (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) count++
                }
            }
        }
        return count
    }

    private fun countOppPieces(board: Array<IntArray>): Int {
        var count = 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 == 1) {
                    val p = board[r][c]
                    if (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) count++
                }
            }
        }
        return count
    }

    private fun readBoard(
        bitmap: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray,
        bracketCells: List<Pair<Int, Int>> = emptyList(),
        goldCells: List<Pair<Int, Int>> = emptyList(),
        ringOwner: Int = 0,
        readOnly: Boolean = false,
        landscape: Boolean = bitmap.width > bitmap.height
    ): Array<IntArray>? {
        val board = Array(8) { IntArray(8) { MakhosEngine.EMPTY } }
        val occ = ArrayList<Int>(16)
        val feats = arrayOfNulls<FloatArray>(64)
        val masked = HashSet<Int>()
        val visualKings = HashSet<Int>()
        val colorVotes = IntArray(64)
        val arrowVisible = isArrowCurrentlyVisible()
        if (!readOnly) manArtCells.clear()
        for (r in 0..7) {
            val bg = if (r <= 3) topBg else botBg
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val k = r * 8 + c
                val cellX = boardLeft + c * cellW
                val cellY = boardTop + r * cellH
                val role = if (arrowVisible) (activeArrowRoles[k] ?: 0) else 0
                var feat: FloatArray? = null
                fun feature(): FloatArray =
                    feat ?: sides.feature(bitmap, cellX, cellY, cellW, cellH, role != 0 || arrowVisible).also { feat = it }
                val code = classifyCell(bitmap, cellX, cellY, cellW, cellH, bg, role, arrowVisible) { sides.looksKnown(feature()) }
                if (code == MakhosEngine.EMPTY) continue
                board[r][c] = code
                if (!readOnly && lastCellHasManArt) manArtCells.add(k)
                occ.add(k)
                feats[k] = feature()
                if (code == MakhosEngine.O_KING) visualKings.add(k)
                if (role <= 1) colorVotes[k] = detectCellColorVote(bitmap, cellX, cellY, cellW, cellH)
                if (role >= 2) masked.add(k)
            }
        }
        // Numbering orientation (printed labels) tells which colour is ours; refresh ~1 Hz when no arrow is locked
        val nowMs = System.currentTimeMillis()
        if (lastKnownOrange == null || (!readOnly && lockedOccSig == null && nowMs - lastLabelReadAtMs >= 1000L)) {
            if (!readOnly) lastLabelReadAtMs = nowMs
            val arrowOn = isArrowCurrentlyVisible()
            BoardNumberReader.detectOrange(bitmap, boardLeft, boardTop, cellW, cellH) { r, c ->
                board[r][c] == MakhosEngine.EMPTY && !(arrowOn && activeArrowRoles.containsKey(r * 8 + c))
            }?.let { lastKnownOrange = it }
        }
        val brackets = bracketCells.mapTo(HashSet<Int>()) { it.first * 8 + it.second }
        val goldSet = goldCells.mapTo(HashSet<Int>()) { it.first * 8 + it.second }
        val side = sides.resolve(
            occ, feats, brackets, masked, readOnly,
            goldSet, ringOwner, visualKings, lastKnownOrange, colorVotes,
            allowGreenVeto = landscape
        ) ?: return null
        for (k in occ) {
            if (side[k] != PieceSideClassifier.MINE) continue
            val r = k / 8
            val c = k % 8
            board[r][c] = if (board[r][c] == MakhosEngine.O_KING) MakhosEngine.P_KING else MakhosEngine.P_MAN
        }
        val lockBase = if (!readOnly && arrowVisible) lockedBaselineBoard else null
        if (lockBase != null) {
            stabilizeArrowOccludedCells(board, lockBase)
        }
        return board
    }

    /**
     * Prevents our own drawn arrow (rings, diagonal shaft, halo, intermediate hop dots, arrowhead)
     * from flipping a stationary piece's owner in place, spawning a phantom piece on an empty
     * arrow-covered square, or hiding a stationary piece under an arrow shaft while nobody moved.
     */
    private fun stabilizeArrowOccludedCells(board: Array<IntArray>, lockBase: Array<IntArray>) {
        var myVacated = 0
        var oppVacated = 0
        var nonArrowGained = 0
        var startVacated = false
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val role = activeArrowRoles[r * 8 + c] ?: 0
                val prev = lockBase[r][c]
                val cur = board[r][c]
                val prevMine = prev == MakhosEngine.P_MAN || prev == MakhosEngine.P_KING
                val prevOpp = prev == MakhosEngine.O_MAN || prev == MakhosEngine.O_KING
                val curMine = cur == MakhosEngine.P_MAN || cur == MakhosEngine.P_KING
                val curOpp = cur == MakhosEngine.O_MAN || cur == MakhosEngine.O_KING
                if (role == 1 && prev != MakhosEngine.EMPTY && cur == MakhosEngine.EMPTY) {
                    startVacated = true
                }
                if (role !in 2..4) {
                    if (prevMine && !curMine) myVacated++
                    if (prevOpp && !curOpp) oppVacated++
                }
                if (role == 0 && prev == MakhosEngine.EMPTY && cur != MakhosEngine.EMPTY) {
                    nonArrowGained++
                }
            }
        }
        val anyValidGain = nonArrowGained > 0 || startVacated || myVacated > 0 || oppVacated > 0
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val role = activeArrowRoles[r * 8 + c] ?: 0
                if (role == 0) continue
                val prev = lockBase[r][c]
                val cur = board[r][c]
                if (prev != MakhosEngine.EMPTY && cur != MakhosEngine.EMPTY) {
                    // Rule A: A stationary piece under our arrow cannot swap sides (MINE <-> OPP) in place
                    val prevMine = prev == MakhosEngine.P_MAN || prev == MakhosEngine.P_KING
                    val curMine = cur == MakhosEngine.P_MAN || cur == MakhosEngine.P_KING
                    if (prevMine != curMine || role >= 2) {
                        board[r][c] = prev
                    }
                } else if (prev == MakhosEngine.EMPTY && cur != MakhosEngine.EMPTY && role >= 2) {
                    // Rule B: Suppress phantom piece on empty destination/hop/shaft square when nobody vacated
                    val curMine = cur == MakhosEngine.P_MAN || cur == MakhosEngine.P_KING
                    if ((curMine && myVacated == 0 && !startVacated) || (!curMine && oppVacated == 0)) {
                        board[r][c] = MakhosEngine.EMPTY
                    }
                } else if (prev != MakhosEngine.EMPTY && cur == MakhosEngine.EMPTY && role in 2..4) {
                    // Rule C: Arrow shaft/hop dot cannot erase a stationary piece when no move landed anywhere
                    if (!anyValidGain) {
                        board[r][c] = prev
                    }
                }
            }
        }
    }

    /**
     * Separates green-bracketed squares into (MINE, OPP) so Portrait 2P (2 players on 1 device)
     * counts green brackets on Player 1 (MINE) as our turn and green brackets on Player 2 (OPP)
     * as opponent's turn immediately.
     */
    private fun splitBracketCellsByOwner(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray,
        rawBracketCells: List<Pair<Int, Int>>,
        landscape: Boolean,
        botClockActive: Boolean,
        topClockActive: Boolean
    ): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
        if (rawBracketCells.isEmpty()) return emptyList<Pair<Int, Int>>() to emptyList()
        if (!sides.ready) {
            return if (landscape || (botClockActive && !topClockActive)) {
                rawBracketCells to emptyList()
            } else {
                emptyList<Pair<Int, Int>>() to emptyList()
            }
        }
        val arrowOn = isArrowCurrentlyVisible()
        val lockBase = if (arrowOn) lockedBaselineBoard else null
        val myList = ArrayList<Pair<Int, Int>>(rawBracketCells.size)
        val oppList = ArrayList<Pair<Int, Int>>(rawBracketCells.size)
        for ((r, c) in rawBracketCells) {
            val key = r * 8 + c
            val role = if (arrowOn) (activeArrowRoles[key] ?: 0) else 0
            val cellX = boardLeft + c * cellW
            val cellY = boardTop + r * cellH
            val bg = if (r <= 3) topBg else botBg
            val occCode = classifyCell(bmp, cellX, cellY, cellW, cellH, bg, role, arrowOn) { true }
            if (occCode == MakhosEngine.EMPTY) continue
            val lockedCode = if (role >= 2 && lockBase != null) lockBase[r][c] else MakhosEngine.EMPTY
            val owner = when (lockedCode) {
                MakhosEngine.P_MAN, MakhosEngine.P_KING -> PieceSideClassifier.MINE
                MakhosEngine.O_MAN, MakhosEngine.O_KING -> PieceSideClassifier.OPP
                else -> sides.classifyCellSideReadOnly(bmp, cellX, cellY, cellW, cellH, role != 0 || arrowOn)
            }
            when (owner) {
                PieceSideClassifier.MINE -> myList.add(r to c)
                PieceSideClassifier.OPP -> oppList.add(r to c)
            }
        }
        return myList to oppList
    }

    /** Checks the latest live frame after an engine search to abort drawing if Portrait 2P already handed turn to OPP. */
    private fun isLatestFramePortraitOppBrackets(landscape: Boolean): Boolean {
        if (landscape || !sides.ready || !ScreenCaptureService.isRunning) return false
        val probe = PixelFrame()
        if (!ScreenCaptureService.copyLatestPixelsInto(probe)) return false
        if (probe.width <= 0 || probe.height <= 0 || probe.width > probe.height) return false
        val w = probe.width.toFloat()
        val h = probe.height.toFloat()
        val (bLeft, bTop, bSize) = snapBoardBounds(probe, 0f, h * 0.277f, w)
        val cW = bSize / 8f
        val cH = bSize / 8f
        val tBg = estimateHalfBg(probe, bLeft, bTop, cW, cH, 0..3)
        val bBg = estimateHalfBg(probe, bLeft, bTop, cW, cH, 4..7)
        val raw = findGreenBracketCells(probe, bLeft, bTop, cW, cH, tBg, bBg)
        if (raw.isEmpty()) return false
        val (mineB, oppB) = splitBracketCellsByOwner(
            probe, bLeft, bTop, cW, cH, tBg, bBg, raw,
            landscape = false, botClockActive = false, topClockActive = false
        )
        return oppB.isNotEmpty() && mineB.isEmpty()
    }

    private fun findGreenBracketCells(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray
    ): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        val dxs = floatArrayOf(0.02f, 0.04f, 0.06f, 0.08f, 0.92f, 0.94f, 0.96f, 0.98f)
        val dys = floatArrayOf(0.02f, 0.04f, 0.06f, 0.08f, 0.92f, 0.94f, 0.96f, 0.98f)
        val arrowOn = isArrowCurrentlyVisible()
        for (r in 0..7) {
            val bg = if (r <= 3) topBg else botBg
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val cx = boardLeft + c * cellW
                val cy = boardTop + r * cellH
                var gCnt = 0
                var cornerMask = 0
                for (dx in dxs) {
                    val x = (cx + cellW * dx).toInt().coerceIn(0, bmp.width - 1)
                    for (dy in dys) {
                        val y = (cy + cellH * dy).toInt().coerceIn(0, bmp.height - 1)
                        val p = bmp.getPixel(x, y)
                        val rr = Color.red(p)
                        val gg = Color.green(p)
                        val bb = Color.blue(p)
                        if (arrowOn && isOverlayOccludedPixel(x, y, rr, gg, bb)) continue
                        if (gg > 170 && (gg - rr) > 50 && (gg - bb) > 50 && (gg - bg[1]) > 45f) {
                            gCnt++
                            val q = (if (dx > 0.5f) 1 else 0) or (if (dy > 0.5f) 2 else 0)
                            cornerMask = cornerMask or (1 shl q)
                        }
                    }
                }
                val cornersHit = (cornerMask and 1) + ((cornerMask shr 1) and 1) +
                    ((cornerMask shr 2) and 1) + ((cornerMask shr 3) and 1)
                if (cornersHit >= 2 || gCnt >= 5) result.add(r to c)
            }
        }
        return result
    }

    private fun findGoldBracketCells(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        topBg: FloatArray,
        botBg: FloatArray
    ): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        val dxs = floatArrayOf(0.03f, 0.05f, 0.07f, 0.09f, 0.91f, 0.93f, 0.95f, 0.97f)
        val dys = floatArrayOf(0.03f, 0.05f, 0.07f, 0.09f, 0.91f, 0.93f, 0.95f, 0.97f)
        val midDxs = floatArrayOf(0.35f, 0.45f, 0.55f, 0.65f)
        val midDys = floatArrayOf(0.03f, 0.06f, 0.94f, 0.97f)
        val arrowOn = isArrowCurrentlyVisible()
        for (r in 0..7) {
            val bg = if (r <= 3) topBg else botBg
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val cx = boardLeft + c * cellW
                val cy = boardTop + r * cellH
                var goldCnt = 0
                for (dx in dxs) {
                    val x = (cx + cellW * dx).toInt().coerceIn(0, bmp.width - 1)
                    for (dy in dys) {
                        val y = (cy + cellH * dy).toInt().coerceIn(0, bmp.height - 1)
                        val p = bmp.getPixel(x, y)
                        val rr = Color.red(p)
                        val gg = Color.green(p)
                        val bb = Color.blue(p)
                        if (arrowOn && isOverlayOccludedPixel(x, y, rr, gg, bb)) continue
                        val diffBg = abs(rr - bg[0]) + abs(gg - bg[1]) + abs(bb - bg[2])
                        if (rr > 175 && gg > 130 && bb < 95 && (rr - bb) > 105 && (gg - bb) > 65 && diffBg > 65f && (rr + gg) - (bg[0] + bg[1]) > 45f) {
                            goldCnt++
                        }
                    }
                }
                if (goldCnt < 3) continue
                // A real bracket "[ ]" only paints the corners; a gold ring/disc paints the edge middles too
                var midGold = 0
                for (dx in midDxs) {
                    val x = (cx + cellW * dx).toInt().coerceIn(0, bmp.width - 1)
                    for (dy in midDys) {
                        val y = (cy + cellH * dy).toInt().coerceIn(0, bmp.height - 1)
                        val p = bmp.getPixel(x, y)
                        val rr = Color.red(p)
                        val gg = Color.green(p)
                        val bb = Color.blue(p)
                        if (arrowOn && isOverlayOccludedPixel(x, y, rr, gg, bb)) continue
                        val diffBg = abs(rr - bg[0]) + abs(gg - bg[1]) + abs(bb - bg[2])
                        if (rr > 175 && gg > 130 && bb < 95 && (rr - bb) > 105 && (gg - bb) > 65 && diffBg > 65f && (rr + gg) - (bg[0] + bg[1]) > 45f) midGold++
                    }
                }
                if (midGold <= 2) result.add(r to c)
            }
        }
        return result
    }

    private fun sampleBoardThumb(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        boardW: Float,
        boardH: Float
    ): IntArray {
        val size = 48
        val out = IntArray(size * size * 3)
        var idx = 0
        for (gy in 0 until size) {
            val y = (boardTop + boardH * (gy + 0.5f) / size).toInt().coerceIn(0, bmp.height - 1)
            for (gx in 0 until size) {
                val x = (boardLeft + boardW * (gx + 0.5f) / size).toInt().coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                out[idx++] = Color.red(p)
                out[idx++] = Color.green(p)
                out[idx++] = Color.blue(p)
            }
        }
        return out
    }

    private fun hasHeavyCenterOverlay(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return false
        val size = 48
        val totalPixels = size * size
        var fullChanged = 0
        var centerPixels = 0
        var centerChanged = 0
        for (gy in 0 until size) {
            val inCenterY = gy in 12..35
            for (gx in 0 until size) {
                val idx = (gy * size + gx) * 3
                val dr = abs(a[idx] - b[idx])
                val dg = abs(a[idx + 1] - b[idx + 1])
                val db = abs(a[idx + 2] - b[idx + 2])
                val diff = max(dr, max(dg, db)) > 24
                if (diff) fullChanged++
                if (inCenterY && gx in 12..35) {
                    centerPixels++
                    if (diff) centerChanged++
                }
            }
        }
        val fullPct = fullChanged * 100f / totalPixels
        val centerPct = if (centerPixels > 0) centerChanged * 100f / centerPixels else 0f
        return centerPct > 22.0f || fullPct > 26.0f
    }

    private fun isOverlayArrowPixel(r: Int, g: Int, bl: Int): Boolean {
        // Electric Cyan (#00E5FF) & anti-aliased fringe over white/wood pixels
        val isCyan = r < 120 && g > 170 && bl > 185 && (bl - r) > 75 && (g - r) > 60
        // Hot Magenta (#FF2E93) & anti-aliased fringe; (r - bl) > 45 avoids purple/fuchsia casino chips (bl ≈ r)
        val isMagenta = r > 155 && g < 125 && bl > 85 && bl < 210 && (r - g) > 65 && (r - bl) > 45
        return isCyan || isMagenta
    }

    private fun detectCellColorVote(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float
    ): Int {
        val x0 = (cellX + cellW * 0.14f).toInt().coerceIn(0, bmp.width - 1)
        val x1 = (cellX + cellW * 0.86f).toInt().coerceIn(x0 + 1, bmp.width)
        val y0 = (cellY + cellH * 0.14f).toInt().coerceIn(0, bmp.height - 1)
        val y1 = (cellY + cellH * 0.86f).toInt().coerceIn(y0 + 1, bmp.height)
        val midX = (x0 + x1) / 2
        val midY = (y0 + y1) / 2
        val step = max(1, (x1 - x0) / 18)
        val arrowOn = isArrowCurrentlyVisible()

        var total = 0
        var whiteCnt = 0
        var tealCnt = 0
        var orangeCnt = 0
        var centerCnt = 0
        var centerSatSum = 0.0

        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val bl = Color.blue(p)
                val mx = max(r, max(g, bl))
                val mn = min(r, min(g, bl))
                val isSmokeOrSpark = (r > 210 && g > 190 && bl < 80) ||
                    (arrowOn && isOverlayOccludedPixel(x, y, r, g, bl))
                if (!isSmokeOrSpark) {
                    val sat = if (mx == 0) 0f else (mx - mn) * 100f / mx
                    if (r > 190 && g > 190 && bl > 190 && (mx - mn) < 30) whiteCnt++
                    if (bl > 110 && g > 105 && (bl - r) > -15 && (g - r) > -10 && (mx - mn) > 25) tealCnt++
                    if (r > 170 && g in 60..175 && bl < 95 && (r - bl) > 95 && (r - g) > 35) orangeCnt++
                    val dx = abs(x - midX) / (max(1, x1 - x0).toFloat() * 0.5f)
                    val dy = abs(y - midY) / (max(1, y1 - y0).toFloat() * 0.5f)
                    if (dx < 0.45f && dy < 0.45f) {
                        centerCnt++
                        centerSatSum += sat
                    }
                    total++
                }
                x += step
            }
            y += step
        }
        if (total == 0) return 0
        val whitePct = whiteCnt * 100f / total
        val tealPct = tealCnt * 100f / total
        val orangePct = orangeCnt * 100f / total
        val centerSatAvg = if (centerCnt > 0) centerSatSum / centerCnt else 100.0
        return when {
            orangePct >= 12.0f && tealPct >= 3.0f && whitePct < 10.0f -> 1
            orangePct >= 35.0f && whitePct < 5.0f -> 1
            whitePct >= 3.5f && (tealPct < 2.0f || orangePct < 4.0f) && centerSatAvg < 28.0 -> -1
            else -> 0
        }
    }

    private fun detectPlayerOrangeSafe(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        bracketCells: List<Pair<Int, Int>>
    ): Boolean {
        // 1) Primary: inner-72% color proof on green-bracketed cells (100% immune to green borders!)
        var orangeVotes = 0
        var whiteVotes = 0
        for ((r, c) in bracketCells) {
            when (detectCellColorVote(bmp, boardLeft + c * cellW, boardTop + r * cellH, cellW, cellH)) {
                1 -> orangeVotes++
                -1 -> whiteVotes++
            }
        }
        if (orangeVotes != whiteVotes && (lastKnownOrange == null || bracketCells.size >= 2)) {
            return orangeVotes > whiteVotes
        }

        // 2) Secondary: NCC template fallback
        var orangeSum = 0f
        var whiteSum = 0f
        var validVotes = 0
        for ((r, c) in bracketCells) {
            val patch = samplePatch8x8(bmp, boardLeft + c * cellW, boardTop + r * cellH, cellW, cellH)
            val o = max(nccRgb(patch, T_OM), nccRgb(patch, T_OK))
            val w = max(nccRgb(patch, T_WM), nccRgb(patch, T_WK))
            if (max(o, w) >= 0.40f) {
                orangeSum += o
                whiteSum += w
                validVotes++
            }
        }
        if (validVotes > 0 && abs(orangeSum - whiteSum) >= 0.05f * validVotes) {
            return orangeSum >= whiteSum
        }
        // 3) Portrait Bot mode (no green brackets):
        //    - If bottom home rows (6..7) clearly have >= 4 pieces of one color (start of match / rematch),
        //      ALWAYS trust the live home-row color so switching Orange <-> White on rematch never sticks!
        //    - Midgame/endgame (< 4 home-row pieces): lock onto lastKnownOrange so pieces crossing halves never flip color.
        var homeOrange = 0
        var homeWhite = 0
        for (r in 6..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                when (detectCellColorVote(bmp, boardLeft + c * cellW, boardTop + r * cellH, cellW, cellH)) {
                    1 -> homeOrange++
                    -1 -> homeWhite++
                }
            }
        }
        if (homeOrange >= 4 && homeWhite == 0) return true
        if (homeWhite >= 4 && homeOrange == 0) return false
        lastKnownOrange?.let { return it }
        val trayGuess = detectPlayerOrangeFromTray(bmp)
        if (trayGuess != null) return trayGuess
        val boardGuess = detectPlayerOrangeFromBoard(bmp, boardLeft, boardTop, cellW, cellH)
        if (boardGuess != null) return boardGuess
        return true
    }

    private fun detectPlayerOrangeFromTray(bmp: PixelFrame): Boolean? {
        if (bmp.width <= bmp.height) return null
        fun orangePct(x0f: Float, x1f: Float, y0f: Float, y1f: Float): Float {
            val x0 = (bmp.width * x0f).toInt().coerceIn(0, bmp.width - 1)
            val x1 = (bmp.width * x1f).toInt().coerceIn(x0 + 1, bmp.width)
            val y0 = (bmp.height * y0f).toInt().coerceIn(0, bmp.height - 1)
            val y1 = (bmp.height * y1f).toInt().coerceIn(y0 + 1, bmp.height)
            var tot = 0
            var ora = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = bmp.getPixel(x, y)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    if (r > 170 && g in 60..175 && b < 95 && (r - b) > 95 && (r - g) > 35) ora++
                    tot++
                    x += 3
                }
                y += 3
            }
            return if (tot > 0) ora * 100f / tot else 0f
        }
        val botTrayOra = orangePct(0.09f, 0.22f, 0.56f, 0.76f)
        val topTrayOra = orangePct(0.09f, 0.22f, 0.18f, 0.38f)
        // Bottom tray holds caps WE captured (Orange caps in bottom tray => opponent is Orange => WE are White)
        if (botTrayOra >= 5.0f && topTrayOra < 2.5f) return false
        // Top tray holds caps OPPONENT captured (Orange caps in top tray => WE are Orange)
        if (topTrayOra >= 5.0f && botTrayOra < 2.5f) return true
        return null
    }

    private fun detectPlayerOrangeFromBoard(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float
    ): Boolean? {
        // Inner-72% color proof on our bottom rows (5..7) only: top rows may hold our own pieces late game
        var botOrangeVotes = 0
        var botWhiteVotes = 0
        for (r in 5..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                when (detectCellColorVote(bmp, boardLeft + c * cellW, boardTop + r * cellH, cellW, cellH)) {
                    1 -> botOrangeVotes++
                    -1 -> botWhiteVotes++
                }
            }
        }
        if (botOrangeVotes != botWhiteVotes) {
            return botOrangeVotes > botWhiteVotes
        }
        return null
    }

    private fun sampleRectThumb(
        bmp: PixelFrame,
        left: Float,
        top: Float,
        rectW: Float,
        rectH: Float
    ): IntArray {
        val cols = 24
        val rows = 10
        val out = IntArray(cols * rows * 3)
        var idx = 0
        for (gy in 0 until rows) {
            val y = (top + rectH * (gy + 0.5f) / rows).toInt().coerceIn(0, bmp.height - 1)
            for (gx in 0 until cols) {
                val x = (left + rectW * (gx + 0.5f) / cols).toInt().coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                out[idx++] = Color.red(p)
                out[idx++] = Color.green(p)
                out[idx++] = Color.blue(p)
            }
        }
        return out
    }

    private fun isClockChanged(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return false
        val pixels = a.size / 3
        var changed = 0
        var i = 0
        while (i < a.size) {
            val dr = abs(a[i] - b[i])
            val dg = abs(a[i + 1] - b[i + 1])
            val db = abs(a[i + 2] - b[i + 2])
            if (max(dr, max(dg, db)) > 25) changed++
            i += 3
        }
        return changed * 100f / pixels >= 1.2f
    }

    /** 32-square playable grid key ('p'/'P'/'o'/'O'/'.'), independent of spoken numbering orientation. */
    private fun buildGridKey(board: Array<IntArray>): String {
        val sb = StringBuilder(32)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                sb.append(
                    when (board[r][c]) {
                        MakhosEngine.P_MAN -> 'p'
                        MakhosEngine.P_KING -> 'P'
                        MakhosEngine.O_MAN -> 'o'
                        MakhosEngine.O_KING -> 'O'
                        else -> '.'
                    }
                )
            }
        }
        return sb.toString()
    }

    private fun buildBoardKey(orange: Boolean, board: Array<IntArray>): String =
        (if (orange) "O" else "W") + buildGridKey(board)

    /** True only when an opponent piece appeared on a square not previously occupied by opponent (ignores our captures). */
    private fun didOpponentMoveSince(refOppSig: String, curOppSig: String): Boolean {
        if (refOppSig == curOppSig || refOppSig.length != curOppSig.length) return false
        for (i in curOppSig.indices) {
            if (curOppSig[i] == 'o' && refOppSig[i] == '.') return true
        }
        return false
    }

    private fun isStartPosition(board: Array<IntArray>): Boolean {
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                val ok = when {
                    r <= 1 -> p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING
                    r >= 6 -> p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING
                    else -> p == MakhosEngine.EMPTY
                }
                if (!ok) return false
            }
        }
        return true
    }

    private fun buildOppSig(board: Array<IntArray>): String {
        val sb = StringBuilder(32)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                sb.append(if (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) 'o' else '.')
            }
        }
        return sb.toString()
    }

    private fun buildMySig(board: Array<IntArray>): String {
        val sb = StringBuilder(32)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                sb.append(if (p == MakhosEngine.P_MAN || p == MakhosEngine.P_KING) 'p' else '.')
            }
        }
        return sb.toString()
    }

    private fun collectOppCoords(board: Array<IntArray>): Set<Int> {
        val out = HashSet<Int>(10)
        for (r in 0..7) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val p = board[r][c]
                if (p == MakhosEngine.O_MAN || p == MakhosEngine.O_KING) {
                    out.add(r * 8 + c)
                }
            }
        }
        return out
    }

    // 8x8 RGB piece templates (0xRRGGBB)
    private val T_OM = intArrayOf(
        0x9C5D3D, 0x9E6040, 0xA4643F, 0xAD673A, 0xAF683A, 0xA86F44, 0xA16F48, 0xA2724C,
        0xA66544, 0xB16E47, 0xBE7948, 0xCA8E5D, 0xCA905E, 0xBD804D, 0xAE7548, 0xA97951,
        0xA86643, 0xB4784C, 0xA29C83, 0xA0AC9A, 0x95A899, 0x909A86, 0xAD7F56, 0xB2774B,
        0xA96840, 0xBC8656, 0x86A59D, 0x78A7AA, 0x6AA2A6, 0x72A5A4, 0xB3926C, 0xBF7844,
        0xA86A40, 0xCE874B, 0xB49872, 0xAA9777, 0xA29779, 0xA89879, 0xC98E5B, 0xBF7842,
        0x935E3C, 0xC57638, 0xD69357, 0xD59E68, 0xD29C69, 0xD59762, 0xCE7C3F, 0xA86A3C,
        0x8B5638, 0x96582D, 0xC57A3E, 0xDA985D, 0xDA995F, 0xD08549, 0xAC6431, 0x925A39,
        0x965A3B, 0x804C2F, 0x844E27, 0xA26535, 0xA66838, 0x94582E, 0x885231, 0x925A3C
    )

    private val T_OK = intArrayOf(
        0x926541, 0xA16A3E, 0xB57141, 0xB77242, 0xAA6439, 0xA16542, 0x946742, 0x967449,
        0x9B6F42, 0xA0835E, 0xBF8A5E, 0xBE7C4B, 0xB27D51, 0xBC7849, 0xA3683A, 0x936E44,
        0xB57746, 0xA28B70, 0xC48755, 0xAD8F6E, 0x8F9C8E, 0xB39D80, 0xC4895D, 0xAB6639,
        0xC37A43, 0xA97B54, 0xCB834A, 0xAF8F6D, 0x759A9A, 0x779B9C, 0x9A9989, 0xAD6C46,
        0xB36D39, 0xAB6737, 0xCF854B, 0xC28B5F, 0x9A8871, 0x69878A, 0x648B93, 0x947361,
        0x8B5630, 0x925429, 0xC98048, 0xD09866, 0xBE845A, 0x9F7E64, 0x7E7A73, 0xA4694F,
        0x7C4E33, 0x6A4026, 0xA65E2F, 0xCC8756, 0xC9885A, 0xBD6E45, 0xAD6241, 0xA25231,
        0x8A5737, 0x75472E, 0x784324, 0x9B552E, 0xAF5F38, 0xAB522D, 0x984C29, 0x88492C
    )

    private val T_WM = intArrayOf(
        0xA95A47, 0x9D5F4D, 0x926557, 0x7B6457, 0x6D6051, 0x735D4C, 0x805D45, 0x967150,
        0x945A46, 0x876B5C, 0x888175, 0x858175, 0x787567, 0x6F6B5E, 0x675948, 0x87664A,
        0x715442, 0x827F74, 0x8A8A7E, 0x838274, 0x7D7A6C, 0x736F61, 0x6D695C, 0x725944,
        0x695748, 0x95958B, 0x898A7D, 0x8D8E81, 0x8A8A7C, 0x7B7769, 0x7C7A6E, 0x6C5746,
        0x6C5544, 0xA09E94, 0x9C9C8E, 0x9B9C8D, 0x969686, 0x8D8A7C, 0x8E897C, 0x725844,
        0x764E37, 0x8E8274, 0xA9A79A, 0xA7A899, 0xA1A192, 0x999588, 0x897C6D, 0x7C543D,
        0x8D5437, 0x73513D, 0x87786B, 0x90887B, 0x8F8679, 0x877769, 0x785744, 0x8D563B,
        0x945738, 0x804C31, 0x67442F, 0x6C5140, 0x6E5241, 0x6A4732, 0x7C4C32, 0x93583A
    )

    private val T_WK = intArrayOf(
        0x956042, 0x705A48, 0x5B584C, 0x494A3C, 0x423F35, 0x605645, 0x8A694E, 0xA37C54,
        0x6F5746, 0x646257, 0x4E4E43, 0x57564C, 0x64645A, 0x75756C, 0x7E786D, 0x837058,
        0x6A665A, 0x4F4F46, 0x605F56, 0x71716A, 0x82827A, 0x8C8C83, 0x9A9A92, 0x97968C,
        0x6F6E64, 0x4C4C44, 0x727269, 0x888880, 0xA2A29A, 0xA4A49C, 0x9E9F97, 0xBABAB4,
        0x645D52, 0x52534A, 0x77786F, 0x95958C, 0xADADA4, 0xAEAEA6, 0xA6A79E, 0xB9B9B3,
        0x5E4433, 0x464236, 0x6B6C63, 0x94968E, 0xACACA5, 0xAFAFA8, 0xACADA4, 0x9F9B90,
        0x814D33, 0x503424, 0x443A30, 0x76746C, 0x999790, 0xA29E98, 0x90867C, 0x725745,
        0x985A3B, 0x844F34, 0x5F3B27, 0x533A2A, 0x624C3D, 0x684E3E, 0x6E4A34, 0x885237
    )

    private fun isNearArrowShaft(
        x: Int,
        y: Int,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        arrowRole: Int
    ): Boolean {
        if (arrowRole < 2) return false
        val u = (x - cellX) / max(1f, cellW)
        val v = (y - cellY) / max(1f, cellH)
        val band = 0.28f
        return when (arrowRole) {
            2 -> abs(u - v) <= band
            3 -> abs(u + v - 1f) <= band
            else -> abs(u - v) <= band || abs(u + v - 1f) <= band
        }
    }

    private fun isOnIntermediateHopDot(
        x: Int,
        y: Int,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        arrowRole: Int
    ): Boolean {
        if (arrowRole != 4) return false
        val du = (x + 0.5f - cellX) / max(1f, cellW) - 0.5f
        val dv = (y + 0.5f - cellY) / max(1f, cellH) - 0.5f
        return (du * du + dv * dv) <= 0.24f * 0.24f
    }

    private fun isArrowShaftArtifact(
        r: Int,
        g: Int,
        bl: Int,
        bg: FloatArray?,
        nearShaft: Boolean
    ): Boolean {
        if (!nearShaft) return false
        val isFringe = (bl > 90 && g > 90 && (bl - r) > 18 && (g - r) > 14) ||
            (r > 125 && bl > 60 && (r - g) > 32)
        if (isFringe) return true
        if (bg == null) return false
        val bgSum = bg[0] + bg[1] + bg[2]
        if (bgSum <= 60f) return false
        val ratio = (r + g + bl).toFloat() / bgSum
        return ratio in 0.18f..0.85f &&
            abs(r - bg[0] * ratio) + abs(g - bg[1] * ratio) + abs(bl - bg[2] * ratio) < 42f
    }

    private fun samplePatch8x8(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        arrowRole: Int = 0,
        bg: FloatArray? = null
    ): FloatArray {
        val arrowOn = arrowRole != 0 || isArrowCurrentlyVisible()
        val margin = 0.08f
        val x0 = cellX + cellW * margin
        val y0 = cellY + cellH * margin
        val spanW = cellW * (1f - 2f * margin)
        val spanH = cellH * (1f - 2f * margin)
        val out = FloatArray(64 * 3)
        val filled = BooleanArray(64)
        var totalR = 0f
        var totalG = 0f
        var totalB = 0f
        var filledCount = 0
        val centerX = cellX + cellW * 0.5f
        val centerY = cellY + cellH * 0.5f
        val ringR = if (arrowRole == 5) cellW * 0.36f else cellW * 0.38f
        val ringHalf = (max(4f, cellW * 0.072f) + 6f) * 0.5f + cellW * 0.04f
        val shaftHalf = (max(6f, cellW * 0.12f) + 8f) * 0.5f + cellW * 0.05f
        for (gy in 0 until 8) {
            val py0 = (y0 + spanH * gy / 8f).toInt().coerceIn(0, bmp.height - 1)
            val py1 = (y0 + spanH * (gy + 1) / 8f).toInt().coerceIn(py0 + 1, bmp.height)
            for (gx in 0 until 8) {
                val px0 = (x0 + spanW * gx / 8f).toInt().coerceIn(0, bmp.width - 1)
                val px1 = (x0 + spanW * (gx + 1) / 8f).toInt().coerceIn(px0 + 1, bmp.width)
                var sr = 0f
                var sg = 0f
                var sb = 0f
                var cnt = 0
                val sy = max(1, (py1 - py0) / 3)
                val sx = max(1, (px1 - px0) / 3)
                var yy = py0
                while (yy < py1) {
                    var xx = px0
                    while (xx < px1) {
                        val p = bmp.getPixel(xx, yy)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        val nearShaft = if (arrowRole >= 2) isNearArrowShaft(xx, yy, cellX, cellY, cellW, cellH, arrowRole) else false
                        val onEndpointMark = if (arrowRole == 1 || arrowRole == 5) {
                            val dx = xx + 0.5f - centerX
                            val dy = yy + 0.5f - centerY
                            val d = sqrt(dx * dx + dy * dy)
                            abs(d - ringR) <= ringHalf ||
                                (d > ringR * 0.85f && abs(abs(dx) - abs(dy)) * 0.7071f <= shaftHalf)
                        } else {
                            false
                        }
                        val skipPx = onEndpointMark ||
                            isOnIntermediateHopDot(xx, yy, cellX, cellY, cellW, cellH, arrowRole) ||
                            (arrowOn && (isOverlayOccludedPixel(xx, yy, r, g, b) || isArrowShaftArtifact(r, g, b, bg, nearShaft)))
                        if (!skipPx) {
                            sr += r
                            sg += g
                            sb += b
                            cnt++
                        }
                        xx += sx
                    }
                    yy += sy
                }
                if (cnt > 0) {
                    val i = gy * 8 + gx
                    out[i * 3] = sr / cnt
                    out[i * 3 + 1] = sg / cnt
                    out[i * 3 + 2] = sb / cnt
                    filled[i] = true
                    totalR += out[i * 3]
                    totalG += out[i * 3 + 1]
                    totalB += out[i * 3 + 2]
                    filledCount++
                }
            }
        }
        if (filledCount > 0) {
            for (i in 0 until 64) {
                if (!filled[i]) {
                    out[i * 3] = totalR / filledCount
                    out[i * 3 + 1] = totalG / filledCount
                    out[i * 3 + 2] = totalB / filledCount
                }
            }
        }
        return out
    }

    private fun nccRgb(patch: FloatArray, tpl: IntArray): Float {
        var meanP = 0f
        var meanT = 0f
        for (i in 0 until 64) {
            val pIdx = i * 3
            val c = tpl[i]
            meanP += patch[pIdx] + patch[pIdx + 1] + patch[pIdx + 2]
            meanT += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
        }
        meanP /= 192f
        meanT /= 192f
        var num = 0f
        var denP = 0f
        var denT = 0f
        for (i in 0 until 64) {
            val pIdx = i * 3
            val c = tpl[i]
            val pr = patch[pIdx] - meanP
            val pg = patch[pIdx + 1] - meanP
            val pb = patch[pIdx + 2] - meanP
            val tr = ((c shr 16) and 0xFF) - meanT
            val tg = ((c shr 8) and 0xFF) - meanT
            val tb = (c and 0xFF) - meanT
            num += pr * tr + pg * tg + pb * tb
            denP += pr * pr + pg * pg + pb * pb
            denT += tr * tr + tg * tg + tb * tb
        }
        val den = sqrt(denP * denT)
        return if (den > 1e-4f) num / den else 0f
    }

    private fun estimateHalfBg(
        bmp: PixelFrame,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        rows: IntRange
    ): FloatArray {
        data class PatchStat(val std: Float, val r: Float, val g: Float, val b: Float, val arrowTouched: Boolean)
        val stats = ArrayList<PatchStat>()
        val arrowOn = isArrowCurrentlyVisible()
        for (r in rows) {
            for (c in 0..7) {
                if ((r + c) % 2 != 1) continue
                val touched = arrowOn && (activeArrowRoles[r * 8 + c] ?: 0) != 0
                val x0 = (boardLeft + c * cellW + cellW * 0.25f).toInt().coerceIn(0, bmp.width - 1)
                val x1 = (boardLeft + c * cellW + cellW * 0.75f).toInt().coerceIn(x0 + 1, bmp.width)
                val y0 = (boardTop + r * cellH + cellH * 0.25f).toInt().coerceIn(0, bmp.height - 1)
                val y1 = (boardTop + r * cellH + cellH * 0.75f).toInt().coerceIn(y0 + 1, bmp.height)

                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                var sumSq = 0.0
                var n = 0
                val step = max(1, (x1 - x0) / 8)
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val p = bmp.getPixel(x, y)
                        val ri = Color.red(p)
                        val gi = Color.green(p)
                        val bi = Color.blue(p)
                        if (!(arrowOn && isOverlayOccludedPixel(x, y, ri, gi, bi))) {
                            val pr = ri.toDouble()
                            val pg = gi.toDouble()
                            val pb = bi.toDouble()
                            sumR += pr
                            sumG += pg
                            sumB += pb
                            val lum = 0.299 * pr + 0.587 * pg + 0.114 * pb
                            sumSq += lum * lum
                            n++
                        }
                        x += step
                    }
                    y += step
                }
                if (n < 8) continue
                val mr = (sumR / n).toFloat()
                val mg = (sumG / n).toFloat()
                val mb = (sumB / n).toFloat()
                val mLum = 0.299 * mr + 0.587 * mg + 0.114 * mb
                val variance = max(0.0, sumSq / n - mLum * mLum)
                stats.add(PatchStat(sqrt(variance).toFloat(), mr, mg, mb, touched))
            }
        }
        if (stats.isEmpty()) return floatArrayOf(120f, 80f, 50f, 5f)
        val cleanPool = stats.filter { !it.arrowTouched }
        val pool = if (cleanPool.size >= 4) cleanPool else stats
        val pick = pool.sortedBy { it.std }.take(4)
        val rs = pick.map { it.r }.sorted()
        val gs = pick.map { it.g }.sorted()
        val bs = pick.map { it.b }.sorted()
        val stds = pick.map { it.std }.sorted()
        val mid = pick.size / 2
        return floatArrayOf(rs[mid], gs[mid], bs[mid], stds[mid])
    }

    private fun classifyCell(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        bg: FloatArray,
        arrowRole: Int = 0,
        arrowOn: Boolean = false,
        known: () -> Boolean
    ): Int {
        // 1) Occupancy gate: inner 52-56% core on start/end ring cells stays inside our hollow overlay rings;
        //    every pixel inside ArrowMaskGeometry (rings, shaft, halo, intermediate hop dot, arrowhead) is also excluded.
        val margin = when (arrowRole) {
            1 -> 0.22f
            5 -> 0.24f
            else -> 0.14f
        }
        val x0 = (cellX + cellW * margin).toInt().coerceIn(0, bmp.width - 1)
        val x1 = (cellX + cellW * (1f - margin)).toInt().coerceIn(x0 + 1, bmp.width)
        val y0 = (cellY + cellH * margin).toInt().coerceIn(0, bmp.height - 1)
        val y1 = (cellY + cellH * (1f - margin)).toInt().coerceIn(y0 + 1, bmp.height)
        val midX = (x0 + x1) / 2
        val midY = (y0 + y1) / 2
        val step = max(1, (x1 - x0) / 18)
        val checkArrow = arrowRole > 0 || arrowOn

        var total = 0
        var sampled = 0
        var arrowPx = 0
        var bgDiff = 0
        var whiteCnt = 0
        var tealCnt = 0
        var orangeCnt = 0
        var sumR = 0.0
        var sumRSq = 0.0
        var sumLum = 0.0
        var sumSat = 0.0
        var centerCnt = 0
        var centerSatSum = 0.0
        var centerLumSum = 0.0
        var centerLumSqSum = 0.0

        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val bl = Color.blue(p)
                val mx = max(r, max(g, bl))
                val mn = min(r, min(g, bl))

                val nearShaft = if (arrowRole >= 2) isNearArrowShaft(x, y, cellX, cellY, cellW, cellH, arrowRole) else false
                val isArrowPx = checkArrow && isOverlayOccludedPixel(x, y, r, g, bl)
                sampled++
                if (isArrowPx) arrowPx++
                val isSmokeOrSpark = isArrowPx ||
                    isOnIntermediateHopDot(x, y, cellX, cellY, cellW, cellH, arrowRole) ||
                    isArrowShaftArtifact(r, g, bl, bg, nearShaft)
                if (!isSmokeOrSpark) {
                    val sat = if (mx == 0) 0f else (mx - mn) * 100f / mx

                    if (abs(r - bg[0]) + abs(g - bg[1]) + abs(bl - bg[2]) > 55f) bgDiff++
                    if (r > 190 && g > 190 && bl > 190 && (mx - mn) < 30) whiteCnt++
                    if (bl > 110 && g > 105 && (bl - r) > -15 && (g - r) > -10 && (mx - mn) > 25) tealCnt++
                    if (r > 170 && g in 60..175 && bl < 95 && (r - bl) > 95 && (r - g) > 35) orangeCnt++
                    val lum = 0.299 * r + 0.587 * g + 0.114 * bl
                    sumR += r
                    sumRSq += r.toDouble() * r.toDouble()
                    sumLum += lum
                    sumSat += sat

                    val dx = abs(x - midX) / (max(1, x1 - x0).toFloat() * 0.5f)
                    val dy = abs(y - midY) / (max(1, y1 - y0).toFloat() * 0.5f)
                    if (dx < 0.45f && dy < 0.45f) {
                        centerCnt++
                        centerSatSum += sat
                        centerLumSum += lum
                        centerLumSqSum += lum * lum
                    }
                    total++
                }
                x += step
            }
            y += step
        }

        if (total < 6) return MakhosEngine.EMPTY
        val bgDiffPct = bgDiff * 100f / total
        val arrowFrac = arrowPx.toFloat() / max(1, sampled)
        val centerLumMean = if (centerCnt > 0) centerLumSum / centerCnt else 0.0
        val centerLumStd = if (centerCnt > 0) {
            sqrt(max(0.0, centerLumSqSum / centerCnt - centerLumMean * centerLumMean))
        } else 0.0
        val minBgDiff = when {
            arrowRole == 5 -> 56f
            arrowRole >= 2 -> 52f
            arrowRole == 0 && arrowFrac in 0.04f..0.60f -> 48f
            else -> 45f
        }
        var cachedRimContrast = -1f
        fun rimContrast(): Float {
            if (cachedRimContrast < 0f) {
                cachedRimContrast = measureCapRimContrast(bmp, cellX, cellY, cellW, cellH, bg, arrowRole, checkArrow)
            }
            return cachedRimContrast
        }
        if (bgDiffPct < minBgDiff) {
            // Skin-agnostic fallback for dark/split/low-contrast caps (e.g., Yin-Yang or dark cap on black tile):
            // requires textured interior (immune to hollow overlay/previous-move rings) + crisp 3D circular rim.
            val minFallbackBg = when {
                arrowRole == 5 -> 36f
                arrowRole >= 2 -> 28f
                else -> 18f
            }
            if (bgDiffPct < minFallbackBg || centerLumStd < 13.0) return MakhosEngine.EMPTY
            if (rimContrast() < 75f) return MakhosEngine.EMPTY
        }

        // High-texture boards (e.g. Crystal facets, Kevlar weave, Jeans): empty tiles have high local pixel noise
        // but nearly identical mean color between inner disk/ring and outer tile border.
        val bgNoise = if (bg.size >= 4) bg[3] else 0f
        if (bgNoise >= 15f) {
            val centerOuter = measureCenterOuterContrast(bmp, cellX, cellY, cellW, cellH, bg, arrowRole, checkArrow)
            if (centerOuter < 24f || rimContrast() < 75f) return MakhosEngine.EMPTY
        }

        val whitePct = whiteCnt * 100f / total
        val tealPct = tealCnt * 100f / total
        val orangePct = orangeCnt * 100f / total
        val meanR = sumR / total
        val stdR = sqrt(max(0.0, sumRSq / total - meanR * meanR))
        val meanLum = sumLum / total
        val meanSat = sumSat / total
        val centerSatAvg = if (centerCnt > 0) centerSatSum / centerCnt else 100.0

        // Previous-move ring (orange circle on an empty square): flat interior, no cap texture/highlights.
        // Protect hollow-center caps (e.g., Black Nut / Silver Washer) that have a strong 3D rim and are not orange rings.
        val flatHollowCandidate = (centerLumStd < 8.5 || (centerLumStd < 11.0 && !known())) &&
            whitePct < 2.0f && tealPct < 2.0f && orangePct < 82.0f
        if (flatHollowCandidate) {
            val isHollowCap = orangePct < 15.0f && rimContrast() >= 75f
            if (!isHollowCap) return MakhosEngine.EMPTY
        }

        // 2) 8x8 RGB Template Matching
        val patch = samplePatch8x8(bmp, cellX, cellY, cellW, cellH, arrowRole, bg)
        val sOM = nccRgb(patch, T_OM)
        val sOK = nccRgb(patch, T_OK)
        val sWM = nccRgb(patch, T_WM)
        val sWK = nccRgb(patch, T_WK)
        val maxO = max(sOM, sOK)
        val maxW = max(sWM, sWK)

        // Reject fading capture explosion smoke/burn marks so they never become phantom opponent pieces
        if (bgDiffPct < 80f && orangePct < 5.0f && tealPct < 2.0f && maxW < 0.65f && (meanLum < 105.0 && centerLumStd < 18.0) && meanSat > 45.0 && !known()) {
            return MakhosEngine.EMPTY
        }

        val isDefaultOrange = whitePct < 10f && (
            (orangePct >= 12.0f && tealPct >= 3.0f && stdR > 42.0) ||
            (orangePct >= 30.0f && stdR > 35.0)
        )
        // White piece detection immune to <10s red low-time warning flash via NCC template matching
        val isDefaultWhite = (whitePct >= 3.5f && (tealPct < 2.0f || orangePct < 4.0f) && centerSatAvg < 28.0) ||
            (maxW >= 0.72f && maxW > maxO + 0.03f && (tealPct < 2.0f || orangePct < 4.0f))
        // T_OK กับ T_OM คล้ายกันเอง (NCC 0.88) ฮอสตรง template 100% ต่างกันแค่ ~0.12 จึงห้ามตั้งส่วนต่างสูงกว่านั้น
        val isOrangeKing = sOK >= 0.78f && sOK > sOM + 0.06f
        val isWhiteKing = sWK >= 0.72f && sWK > sWM + 0.14f
        // คืนแค่ "มีหมาก + ลายฮอสเฉพาะสกินมาตรฐาน" (และห้ามทายฮอสเมื่อก้านลูกศร/หัวลูกศรพาดทับ arrowRole >= 2)
        // ส่วนสกินฝาหมากอื่นทั้งหมดใช้กฎหมากฮอส (แถวเข้าฮอส/การเดินฮอส) เพื่อไม่ให้ลายฝาหลอนเป็นฮอส
        val templateKing = when {
            arrowRole >= 2 -> false
            isDefaultOrange && !isDefaultWhite -> isOrangeKing
            isDefaultWhite && !isDefaultOrange -> isWhiteKing
            else -> false
        }
        lastCellHasManArt = arrowRole < 2 && when {
            isDefaultOrange && !isDefaultWhite -> sOM >= 0.70f && sOM > sOK + 0.05f
            isDefaultWhite && !isDefaultOrange -> sWM >= 0.70f && sWM > sWK + 0.14f
            else -> false
        }
        return if (templateKing) MakhosEngine.O_KING else MakhosEngine.O_MAN
    }

    /**
     * Skin-agnostic radial rim contrast around a circular cap boundary (r=0.30/0.37 vs r=0.45).
     * Skips the top-right square-number corner and exact geometric overlay arrow + halo pixels.
     * On start/end hollow-ring cells (role 1 or 5), falls back to rIn=0.21 vs diagonal outer tile rOut=0.51.
     */
    private fun measureCapRimContrast(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        bg: FloatArray,
        arrowRole: Int,
        checkArrow: Boolean = arrowRole > 0
    ): Float {
        val rays = 24
        var sum = 0f
        var valid = 0
        val stepAngle = (2.0 * Math.PI) / rays
        for (i in 0 until rays) {
            val ang = stepAngle * i
            val ca = cos(ang).toFloat()
            val sa = sin(ang).toFloat()
            val uOut = 0.5f + 0.45f * ca
            val vOut = 0.5f + 0.45f * sa
            // Ignore top-right square number label corner
            if (uOut > 0.55f && vOut < 0.32f) continue

            val xOut = (cellX + cellW * uOut).toInt().coerceIn(0, bmp.width - 1)
            val yOut = (cellY + cellH * vOut).toInt().coerceIn(0, bmp.height - 1)
            val pOut = bmp.getPixel(xOut, yOut)
            val rOut = Color.red(pOut)
            val gOut = Color.green(pOut)
            val bOut = Color.blue(pOut)
            val nearOut = arrowRole >= 2 && isNearArrowShaft(xOut, yOut, cellX, cellY, cellW, cellH, arrowRole)
            if ((checkArrow && isOverlayOccludedPixel(xOut, yOut, rOut, gOut, bOut)) || isArrowShaftArtifact(rOut, gOut, bOut, bg, nearOut)) continue

            val xIn = (cellX + cellW * (0.5f + 0.30f * ca)).toInt().coerceIn(0, bmp.width - 1)
            val yIn = (cellY + cellH * (0.5f + 0.30f * sa)).toInt().coerceIn(0, bmp.height - 1)
            val pIn = bmp.getPixel(xIn, yIn)
            val rIn = Color.red(pIn)
            val gIn = Color.green(pIn)
            val bIn = Color.blue(pIn)
            val nearIn = arrowRole >= 2 && isNearArrowShaft(xIn, yIn, cellX, cellY, cellW, cellH, arrowRole)
            if ((checkArrow && isOverlayOccludedPixel(xIn, yIn, rIn, gIn, bIn)) || isArrowShaftArtifact(rIn, gIn, bIn, bg, nearIn)) continue

            val xMid = (cellX + cellW * (0.5f + 0.37f * ca)).toInt().coerceIn(0, bmp.width - 1)
            val yMid = (cellY + cellH * (0.5f + 0.37f * sa)).toInt().coerceIn(0, bmp.height - 1)
            val pMid = bmp.getPixel(xMid, yMid)
            val rMid = Color.red(pMid)
            val gMid = Color.green(pMid)
            val bMid = Color.blue(pMid)
            val nearMid = arrowRole >= 2 && isNearArrowShaft(xMid, yMid, cellX, cellY, cellW, cellH, arrowRole)
            val midSkip = (checkArrow && isOverlayOccludedPixel(xMid, yMid, rMid, gMid, bMid)) || isArrowShaftArtifact(rMid, gMid, bMid, bg, nearMid)

            val dIn = (abs(rIn - rOut) + abs(gIn - gOut) + abs(bIn - bOut)).toFloat()
            val dMid = if (midSkip) 0f else (abs(rMid - rOut) + abs(gMid - gOut) + abs(bMid - bOut)).toFloat()
            sum += max(dIn, dMid)
            valid++
        }
        if (valid >= 12) return sum / valid

        if (arrowRole == 1 || arrowRole == 5) {
            var ringSum = 0f
            var ringValid = 0
            for (i in 0 until rays) {
                val ang = stepAngle * i
                val ca = cos(ang).toFloat()
                val sa = sin(ang).toFloat()
                val uOut = (0.5f + 0.52f * ca).coerceIn(0.11f, 0.89f)
                val vOut = (0.5f + 0.52f * sa).coerceIn(0.11f, 0.89f)
                if (uOut > 0.55f && vOut < 0.32f) continue
                val duO = uOut - 0.5f
                val dvO = vOut - 0.5f
                if (duO * duO + dvO * dvO < 0.485f * 0.485f) continue

                val xOut = (cellX + cellW * uOut).toInt().coerceIn(0, bmp.width - 1)
                val yOut = (cellY + cellH * vOut).toInt().coerceIn(0, bmp.height - 1)
                val pOut = bmp.getPixel(xOut, yOut)
                val rOut = Color.red(pOut)
                val gOut = Color.green(pOut)
                val bOut = Color.blue(pOut)
                if (checkArrow && isOverlayOccludedPixel(xOut, yOut, rOut, gOut, bOut)) continue

                val xIn = (cellX + cellW * (0.5f + 0.21f * ca)).toInt().coerceIn(0, bmp.width - 1)
                val yIn = (cellY + cellH * (0.5f + 0.21f * sa)).toInt().coerceIn(0, bmp.height - 1)
                val pIn = bmp.getPixel(xIn, yIn)
                val rIn = Color.red(pIn)
                val gIn = Color.green(pIn)
                val bIn = Color.blue(pIn)
                if (checkArrow && isOverlayOccludedPixel(xIn, yIn, rIn, gIn, bIn)) continue

                ringSum += (abs(rIn - rOut) + abs(gIn - gOut) + abs(bIn - bOut)).toFloat()
                ringValid++
            }
            if (ringValid >= 6) return ringSum / ringValid
        }
        return 0f
    }

    /**
     * Mean RGB L1 contrast between the inner disk/mid-ring of a square and its outer tile border.
     * Separates real caps from high-texture empty boards (e.g. Crystal, Kevlar, Jeans) where
     * local pixel std is high but inner and outer means remain nearly identical.
     */
    private fun measureCenterOuterContrast(
        bmp: PixelFrame,
        cellX: Float,
        cellY: Float,
        cellW: Float,
        cellH: Float,
        bg: FloatArray,
        arrowRole: Int,
        checkArrow: Boolean
    ): Float {
        var inR = 0.0; var inG = 0.0; var inB = 0.0; var inN = 0
        var rgR = 0.0; var rgG = 0.0; var rgB = 0.0; var rgN = 0
        var ouR = 0.0; var ouG = 0.0; var ouB = 0.0; var ouN = 0
        val grid = 16
        for (gy in 0 until grid) {
            val v = (gy + 0.5f) / grid
            val dv = v - 0.5f
            val y = (cellY + cellH * v).toInt().coerceIn(0, bmp.height - 1)
            for (gx in 0 until grid) {
                val u = (gx + 0.5f) / grid
                // Skip top-right square number corner on outer border
                if (u > 0.55f && v < 0.32f) continue
                val du = u - 0.5f
                val dist = sqrt(du * du + dv * dv)
                if (dist > 0.54f) continue
                val x = (cellX + cellW * u).toInt().coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val bl = Color.blue(p)
                val near = arrowRole >= 2 && isNearArrowShaft(x, y, cellX, cellY, cellW, cellH, arrowRole)
                if ((checkArrow && isOverlayOccludedPixel(x, y, r, g, bl)) || isArrowShaftArtifact(r, g, bl, bg, near)) continue
                if (dist <= 0.30f) {
                    inR += r; inG += g; inB += bl; inN++
                }
                if (dist in 0.22f..0.37f) {
                    rgR += r; rgG += g; rgB += bl; rgN++
                }
                if (dist >= 0.41f && u in 0.10f..0.90f && v in 0.10f..0.90f) {
                    ouR += r; ouG += g; ouB += bl; ouN++
                }
            }
        }
        if (ouN == 0) return 0f
        val omR = ouR / ouN; val omG = ouG / ouN; val omB = ouB / ouN
        val inDiff = if (inN > 0) (abs(inR / inN - omR) + abs(inG / inN - omG) + abs(inB / inN - omB)).toFloat() else 0f
        val rgDiff = if (rgN > 0) (abs(rgR / rgN - omR) + abs(rgG / rgN - omG) + abs(rgB / rgN - omB)).toFloat() else 0f
        return max(inDiff, rgDiff)
    }

    private fun attachOverlayNow() {
        if (!autoRunning || arrowOverlayView != null) return
        val wm = windowManager ?: return
        try {
            val view = MoveArrowOverlayView(this)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    fitInsetsTypes = 0
                }
            }
            view.setShowPill(showStatusPill)
            wm.addView(view, params)
            arrowOverlayView = view
        } catch (_: Exception) {
        }
    }

    private fun ensureOverlayAttached() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachOverlayNow()
        } else {
            mainHandler.post { attachOverlayNow() }
        }
    }

    private fun detachOverlay() {
        mainHandler.post {
            val view = arrowOverlayView ?: return@post
            arrowOverlayView = null
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: Exception) {
                try { windowManager?.removeView(view) } catch (_: Exception) { }
            }
        }
    }

    private fun showOverlayArrow(
        move: MakhosEngine.Move,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        bmpW: Int,
        bmpH: Int,
        highlight: Boolean,
        statusText: String = "",
        statusAlert: Boolean = false,
        statusWarn: Boolean = false
    ) {
        val rawPath = if (move.path.size >= 2) {
            move.path
        } else {
            listOf(move.fromRow to move.fromCol, move.toRow to move.toCol)
        }
        val roles = HashMap<Int, Int>(10)
        for (i in 0 until rawPath.size - 1) {
            val (r0, c0) = rawPath[i]
            val (r1, c1) = rawPath[i + 1]
            val dr = when {
                r1 > r0 -> 1
                r1 < r0 -> -1
                else -> 0
            }
            val dc = when {
                c1 > c0 -> 1
                c1 < c0 -> -1
                else -> 0
            }
            val shaftRole = if (dr * dc > 0) 2 else 3
            var cr = r0 + dr
            var cc = c0 + dc
            while (cr != r1 || cc != c1) {
                if (cr in 0..7 && cc in 0..7) {
                    val key = cr * 8 + cc
                    val prev = roles[key] ?: 0
                    roles[key] = if ((prev == 2 && shaftRole == 3) || (prev == 3 && shaftRole == 2) || prev == 4) 4 else shaftRole
                }
                cr += dr
                cc += dc
            }
        }
        for (i in rawPath.indices) {
            val (r, c) = rawPath[i]
            if (r in 0..7 && c in 0..7) {
                val key = r * 8 + c
                roles[key] = when {
                    i == 0 -> 1
                    i == rawPath.size - 1 -> if (roles[key] == 1) 1 else 5
                    else -> 4
                }
            }
        }
        val pts = FloatArray(rawPath.size * 2)
        for (i in rawPath.indices) {
            val (r, c) = rawPath[i]
            pts[i * 2] = boardLeft + (c + 0.5f) * cellW
            pts[i * 2 + 1] = boardTop + (r + 0.5f) * cellH
        }
        val prevActive = activeArrowMask
        if (prevActive != null) {
            ghostArrowMask = prevActive
            arrowGhostUntilMs = SystemClock.uptimeMillis() + 250L
        }
        activeArrowRoles = roles
        activeArrowMask = ArrowMaskGeometry(pts, cellW)
        mainHandler.post {
            if (!autoRunning || !isBettingMode()) return@post
            if (arrowOverlayView == null) {
                ensureOverlayAttached()
            }
            arrowOverlayView?.setOverlayState(
                pts, boardLeft, boardTop, cellW, bmpW, bmpH, highlight,
                showStatusPill, statusText, statusAlert, statusWarn
            )
        }
    }

    private fun clearOverlayStatus() {
        lastShownStatusText = ""
        lastShownStatusAlert = false
        lastShownStatusWarn = false
        mainHandler.post { arrowOverlayView?.clearStatus() }
    }

    private fun clearOverlayArrow() {
        if (lastDrawnKey != null || activeArrowMask != null) {
            activeArrowMask?.let { ghostArrowMask = it }
            arrowGhostUntilMs = SystemClock.uptimeMillis() + 250L
        }
        lastDrawnKey = null
        activeArrowMask = null
        mainHandler.post {
            arrowOverlayView?.clearMovePath()
        }
    }

    private class MoveArrowOverlayView(context: Context) : View(context) {
        private var points: FloatArray? = null
        private var cellSizePx: Float = 80f
        private var srcW: Int = 1
        private var srcH: Int = 1
        private var isHighlight: Boolean = false
        private var boardLeftPx: Float = 0f
        private var boardTopPx: Float = 0f
        private var showPill: Boolean = true
        private var statusText: String = ""
        private var statusAlert: Boolean = false
        private var statusWarn: Boolean = false

        private val pillRect = RectF()
        private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }

        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(145, 0, 0, 0)
        }

        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val arrowPath = Path()
        private val locOnScreen = IntArray(2)
        private val screenTransform = FloatArray(4)

        private fun resolveScreenTransform() {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val realW: Int
            val realH: Int
            if (wm != null && Build.VERSION.SDK_INT >= 30) {
                val bounds = wm.currentWindowMetrics.bounds
                realW = bounds.width()
                realH = bounds.height()
            } else {
                realW = width
                realH = height
            }
            if (realW > 0 && realH > 0) {
                getLocationOnScreen(locOnScreen)
                screenTransform[0] = realW.toFloat() / srcW.toFloat()
                screenTransform[1] = realH.toFloat() / srcH.toFloat()
                screenTransform[2] = locOnScreen[0].toFloat()
                screenTransform[3] = locOnScreen[1].toFloat()
            } else {
                screenTransform[0] = width.toFloat() / srcW.toFloat()
                screenTransform[1] = height.toFloat() / srcH.toFloat()
                screenTransform[2] = 0f
                screenTransform[3] = 0f
            }
        }

        fun setShowPill(show: Boolean) {
            showPill = show
            updateVisibility()
            invalidate()
        }

        fun setOverlayState(
            pts: FloatArray,
            boardLeft: Float,
            boardTop: Float,
            cellW: Float,
            bmpW: Int,
            bmpH: Int,
            highlight: Boolean,
            pill: Boolean,
            text: String,
            alert: Boolean,
            warn: Boolean = false
        ) {
            points = pts
            boardLeftPx = boardLeft
            boardTopPx = boardTop
            cellSizePx = cellW
            srcW = max(1, bmpW)
            srcH = max(1, bmpH)
            isHighlight = highlight
            showPill = pill
            statusText = text
            statusAlert = alert
            statusWarn = warn
            updateVisibility()
            invalidate()
        }

        fun setStatusOnly(text: String, alert: Boolean, pill: Boolean) {
            // Do not overwrite an active move evaluation pill once an arrow is already displayed
            if (points != null) return
            showPill = pill
            statusText = text
            statusAlert = alert
            statusWarn = false
            updateVisibility()
            invalidate()
        }

        fun clearStatusIfNoArrow() {
            if (points != null) return
            if (statusText.isNotEmpty()) {
                statusText = ""
                statusAlert = false
                statusWarn = false
                updateVisibility()
                invalidate()
            }
        }

        fun clearStatus() {
            statusText = ""
            statusAlert = false
            statusWarn = false
            updateVisibility()
            invalidate()
        }

        fun clearMovePath() {
            if (points != null) {
                points = null
                updateVisibility()
                invalidate()
            }
        }

        private fun updateVisibility() {
            val want = points != null || (showPill && statusText.isNotEmpty())
            val target = if (want) VISIBLE else GONE
            if (visibility != target) visibility = target
        }

        private fun drawStatusPill(canvas: Canvas) {
            if (!showPill || statusText.isEmpty()) return
            val density = resources.displayMetrics.density
            resolveScreenTransform()
            val sx = screenTransform[0]
            val sy = screenTransform[1]
            val ox = screenTransform[2]
            val oy = screenTransform[3]
            val bLeft = boardLeftPx * sx - ox
            val bTop = boardTopPx * sy - oy
            val pad = 8f * density
            val edge = 6f * density
            pillText.textSize = 11.5f * density
            val textW = pillText.measureText(statusText)
            val pillW = textW + pad * 2f
            val pillH = 24f * density
            val landscape = width > height
            val left: Float
            val top: Float
            if (landscape && bLeft >= pillW + edge + 2f * density) {
                left = bLeft - edge - pillW
                top = max(edge, bTop + 2f * density)
            } else {
                left = max(edge, bLeft + 4f * density)
                top = max(edge, bTop - pillH - edge)
            }
            pillRect.set(left, top, left + pillW, top + pillH)
            val gold = isHighlight || statusText.contains("WIN") || statusText.endsWith("READY")
            if (statusAlert) {
                pillFill.color = Color.parseColor("#DD8B1A1A")
                pillBorder.color = Color.parseColor("#FFFF5252")
            } else if (statusWarn) {
                pillFill.color = Color.parseColor("#D81A1410")
                pillBorder.color = Color.parseColor("#CCF59E0B")
            } else {
                pillFill.color = Color.parseColor("#CC10131C")
                pillBorder.color = if (gold) Color.parseColor("#CCE5B84B") else Color.parseColor("#AA00E5FF")
            }
            pillBorder.strokeWidth = 1.5f * density
            val radius = pillH / 2f
            canvas.drawRoundRect(pillRect, radius, radius, pillFill)
            canvas.drawRoundRect(pillRect, radius, radius, pillBorder)
            val baseline = pillRect.centerY() - (pillText.descent() + pillText.ascent()) / 2f
            canvas.drawText(statusText, pillRect.left + pad, baseline, pillText)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width <= 0 || height <= 0) return
            drawStatusPill(canvas)
            val pts = points ?: return
            if (pts.size < 4) return

            resolveScreenTransform()
            val sx = screenTransform[0]
            val sy = screenTransform[1]
            val ox = screenTransform[2]
            val oy = screenTransform[3]
            val cell = cellSizePx * (sx + sy) * 0.5f

            // Electric Cyan (#00E5FF) for normal moves; Hot Magenta (#FF2E93) for multi-captures / 100% forced wins.
            // Both colors are 100% invisible to Green/Gold bracket detectors and Orange/White piece classifiers!
            val accentColor = if (isHighlight) Color.rgb(255, 46, 147) else Color.rgb(0, 229, 255)
            val strokeW = max(6f, cell * 0.12f)
            val ringStrokeW = max(4f, cell * 0.072f)
            val startRadius = cell * 0.38f
            val endRadius = cell * 0.36f

            val count = pts.size / 2
            val x0 = pts[0] * sx - ox
            val y0 = pts[1] * sy - oy
            val xLast = pts[(count - 1) * 2] * sx - ox
            val yLast = pts[(count - 1) * 2 + 1] * sy - oy

            // 1) Hollow start ring (strictly inside square borders, outside inner cap core)
            haloPaint.strokeWidth = ringStrokeW + 3f
            canvas.drawCircle(x0, y0, startRadius, haloPaint)
            linePaint.color = accentColor
            linePaint.strokeWidth = ringStrokeW
            canvas.drawCircle(x0, y0, startRadius, linePaint)

            // 2) Hollow destination ring
            haloPaint.strokeWidth = ringStrokeW + 2.5f
            canvas.drawCircle(xLast, yLast, endRadius, haloPaint)
            linePaint.strokeWidth = ringStrokeW * 0.85f
            canvas.drawCircle(xLast, yLast, endRadius, linePaint)

            // 3) Directional arrow shaft(s) stopping outside piece centers
            val headLen = max(18f, cell * 0.36f)
            val headHalfAngle = 0.48
            for (i in 0 until count - 1) {
                val ax = pts[i * 2] * sx - ox
                val ay = pts[i * 2 + 1] * sy - oy
                val bx = pts[(i + 1) * 2] * sx - ox
                val by = pts[(i + 1) * 2 + 1] * sy - oy
                val dx = bx - ax
                val dy = by - ay
                val dist = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                if (dist < 4f) continue
                val ux = dx / dist
                val uy = dy / dist

                val trimStart = if (i == 0) startRadius else cell * 0.14f
                val trimEnd = if (i == count - 2) endRadius else cell * 0.14f
                val sxPt = ax + ux * min(trimStart, dist * 0.35f)
                val syPt = ay + uy * min(trimStart, dist * 0.35f)
                val exPt = bx - ux * min(trimEnd, dist * 0.35f)
                val eyPt = by - uy * min(trimEnd, dist * 0.35f)

                val lineEndX = if (i == count - 2) exPt - ux * (headLen * 0.55f) else exPt
                val lineEndY = if (i == count - 2) eyPt - uy * (headLen * 0.55f) else eyPt

                haloPaint.strokeWidth = strokeW + 6f
                canvas.drawLine(sxPt, syPt, lineEndX, lineEndY, haloPaint)
                linePaint.strokeWidth = strokeW
                canvas.drawLine(sxPt, syPt, lineEndX, lineEndY, linePaint)

                // Intermediate landing dot for multi-captures
                if (i < count - 2) {
                    fillPaint.color = Color.argb(190, 0, 0, 0)
                    canvas.drawCircle(bx, by, cell * 0.15f, fillPaint)
                    fillPaint.color = accentColor
                    canvas.drawCircle(bx, by, cell * 0.10f, fillPaint)
                }

                // Arrowhead on final hop
                if (i == count - 2) {
                    val angle = atan2(dy.toDouble(), dx.toDouble())
                    val leftX = exPt - (headLen * cos(angle - headHalfAngle)).toFloat()
                    val leftY = eyPt - (headLen * sin(angle - headHalfAngle)).toFloat()
                    val rightX = exPt - (headLen * cos(angle + headHalfAngle)).toFloat()
                    val rightY = eyPt - (headLen * sin(angle + headHalfAngle)).toFloat()

                    arrowPath.reset()
                    arrowPath.moveTo(exPt, eyPt)
                    arrowPath.lineTo(leftX, leftY)
                    arrowPath.lineTo(rightX, rightY)
                    arrowPath.close()

                    haloPaint.strokeWidth = 5f
                    canvas.drawPath(arrowPath, haloPaint)
                    fillPaint.color = accentColor
                    canvas.drawPath(arrowPath, fillPaint)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { }

    override fun onInterrupt() { }

    override fun onDestroy() {
        super.onDestroy()
        ScreenCaptureService.removeStateListener(captureStateListener)
        ScreenCaptureService.onFramePublished = null
        try {
            if (::prefs.isInitialized) {
                prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
            }
        } catch (_: Exception) { }
        stopAutoMode()
        try { tts?.shutdown() } catch (_: Exception) { }
        tts = null
        boardGen.incrementAndGet()
        pendingPonder.set(null)
        FreedUciEngine.stopSearch()
        MakhosEngine.cancel()
        worker.shutdownNow()
        ponderExecutor.shutdownNow()
        warmupExecutor.shutdownNow()
        FreedUciEngine.shutdown()
    }
}