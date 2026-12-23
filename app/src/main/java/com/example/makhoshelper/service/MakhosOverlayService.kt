package com.example.makhoshelper.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.example.makhoshelper.engine.MakhosEngine

class MakhosOverlayService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var arrowOverlayView: MoveArrowView? = null
    private var hintBadgeView: TextView? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupOverlayViews()
    }

    private fun setupOverlayViews() {
        val arrowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        arrowOverlayView = MoveArrowView(this)
        windowManager.addView(arrowOverlayView, arrowParams)

        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 140
        }

        hintBadgeView = TextView(this).apply {
            text = "Makhos Helper พร้อมทำงาน"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(200, 18, 18, 18))
            setPadding(32, 16, 32, 16)
        }
        windowManager.addView(hintBadgeView, badgeParams)
    }

    fun showRecommendedMove(
        board: Array<IntArray>,
        boardLeft: Float,
        boardTop: Float,
        boardSize: Float
    ) {
        val bestMove = MakhosEngine.findBestMove(
            board = board,
            isPlayerTurn = true,
            maxDepth = 14,
            timeLimitMs = 1500L
        )
        if (bestMove == null) {
            hintBadgeView?.text = "ไม่มีตาเดินที่ถูกกติกา"
            arrowOverlayView?.clear()
            return
        }

        hintBadgeView?.text = "แนะนำ: ${bestMove.toSquareNotation()} (คะแนน ${bestMove.score})"

        val cell = boardSize / 8f
        val fromX = boardLeft + (bestMove.fromCol + 0.5f) * cell
        val fromY = boardTop + (bestMove.fromRow + 0.5f) * cell
        val toX = boardLeft + (bestMove.toCol + 0.5f) * cell
        val toY = boardTop + (bestMove.toRow + 0.5f) * cell
        arrowOverlayView?.setMove(fromX, fromY, toX, toY, cell * 0.44f)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        arrowOverlayView?.let { windowManager.removeView(it) }
        hintBadgeView?.let { windowManager.removeView(it) }
    }

    private class MoveArrowView(service: AccessibilityService) : View(service) {
        private var hasMove = false
        private var fx = 0f; private var fy = 0f
        private var tx = 0f; private var ty = 0f
        private var radius = 40f

        private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FF66")
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 0, 255, 102)
            style = Paint.Style.FILL
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFE600")
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
        }

        fun setMove(fromX: Float, fromY: Float, toX: Float, toY: Float, r: Float) {
            fx = fromX; fy = fromY; tx = toX; ty = toY; radius = r
            hasMove = true
            invalidate()
        }

        fun clear() {
            hasMove = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!hasMove) return
            canvas.drawCircle(fx, fy, radius, srcPaint)
            canvas.drawCircle(tx, ty, radius, dstPaint)
            canvas.drawCircle(tx, ty, radius, srcPaint)
            canvas.drawLine(fx, fy, tx, ty, linePaint)
        }
    }
}
