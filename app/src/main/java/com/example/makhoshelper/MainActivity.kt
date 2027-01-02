package com.example.makhoshelper

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.makhoshelper.service.ScreenCaptureService

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = "nxaim0zq_prefs"
        const val KEY_ASSISTANT_ENABLED = "assistant_enabled"
        const val KEY_ACTIVE_GAME = "active_game"
        const val KEY_MAKHOS_MODE = "makhos_play_mode"
        const val KEY_THINK_SPEED = "makhos_think_speed"
        const val KEY_SHOW_STATUS_PILL = "show_status_pill"

        const val MODE_FAST_WIN = "FAST_WIN"
        const val MODE_COMBO_TRAP = "COMBO_TRAP"
        const val MODE_BALANCED = "BALANCED"

        const val SPEED_BETTING = "BETTING"
        const val SPEED_BLITZ = "BLITZ"
        const val SPEED_MAX = "MAX"

        private const val STATE_SHOWING_MAKHOS = "state_showing_makhos"
    }

    private lateinit var hubScroll: ScrollView
    private lateinit var makhosScroll: ScrollView

    private lateinit var hubStatusText: TextView
    private lateinit var makhosHubBadge: TextView

    private lateinit var permStatusText: TextView
    private lateinit var permActionBtn: TextView
    private lateinit var toggleAssistantBtn: TextView
    private lateinit var activeHintText: TextView

    private val modeCards = LinkedHashMap<String, LinearLayout>()
    private val modeChecks = LinkedHashMap<String, TextView>()
    private val speedCards = LinkedHashMap<String, LinearLayout>()
    private val speedChecks = LinkedHashMap<String, TextView>()
    private var statusPillCard: LinearLayout? = null
    private var statusPillCheck: TextView? = null

    private var showingMakhosPage = false
    private val captureStateListener: (Boolean) -> Unit = {
        if (!isFinishing && !isDestroyed) {
            refreshUi()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchScreenCaptureIntent()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            // Start ScreenCaptureService first so isStarting=true before prefsListener sees SPEED_BETTING;
            // KEY_ASSISTANT_ENABLED=true is written by ScreenCaptureService once VirtualDisplay + ImageReader are running at 45 FPS.
            ScreenCaptureService.start(this, result.resultCode, data, enableAssistant = true)
            getPrefs().edit()
                .putString(KEY_ACTIVE_GAME, "makhos")
                .putString(KEY_THINK_SPEED, SPEED_BETTING)
                .apply()
        } else {
            Toast.makeText(
                this,
                "ยังไม่ได้อนุญาตจับภาพหน้าจอ (โหมดมหากษัตริย์ต้องกด เริ่มเลย)",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B0B0F")
        window.navigationBarColor = Color.parseColor("#0B0B0F")

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0F"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        hubScroll = buildHubPage()
        makhosScroll = buildMakhosPage()
        showingMakhosPage = savedInstanceState?.getBoolean(STATE_SHOWING_MAKHOS, false) ?: false
        hubScroll.visibility = if (showingMakhosPage) View.GONE else View.VISIBLE
        makhosScroll.visibility = if (showingMakhosPage) View.VISIBLE else View.GONE

        root.addView(hubScroll)
        root.addView(makhosScroll)
        setContentView(root)
        ScreenCaptureService.addStateListener(captureStateListener)
    }

    override fun onDestroy() {
        ScreenCaptureService.removeStateListener(captureStateListener)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SHOWING_MAKHOS, showingMakhosPage)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingMakhosPage) {
            showHubPage()
        } else {
            super.onBackPressed()
        }
    }

    private fun showHubPage() {
        showingMakhosPage = false
        makhosScroll.visibility = View.GONE
        hubScroll.visibility = View.VISIBLE
        refreshUi()
    }

    private fun showMakhosPage() {
        showingMakhosPage = true
        hubScroll.visibility = View.GONE
        makhosScroll.visibility = View.VISIBLE
        refreshUi()
    }

    private fun buildHubPage(): ScrollView {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(28))
        }

        // Hero Cover Card (Mikey)
        val heroCard = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(220)
            ).apply { bottomMargin = dp(22) }
            background = roundBg("#16161F", "#33E5B84B", 22, 1)
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
        }

        val coverImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.app_cover)
        }
        heroCard.addView(coverImg)

        val scrim = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#180B0B0F"),
                    Color.parseColor("#660B0B0F"),
                    Color.parseColor("#F00B0B0F")
                )
            )
        }
        heroCard.addView(scrim)

        val heroTextBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val hubTag = TextView(this).apply {
            text = "AI ENGINE HUB"
            setTextColor(Color.parseColor("#E5B84B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundBg("#B312121A", "#80E5B84B", 99, 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        heroTextBox.addView(hubTag)

        val appTitle = TextView(this).apply {
            text = "nxaim0zq"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTypeface(null, Typeface.BOLD)
        }
        heroTextBox.addView(appTitle)

        hubStatusText = TextView(this).apply {
            text = "ยังไม่เปิดตัวช่วย • เลือกเกมด้านล่าง"
            setTextColor(Color.parseColor("#B8B8C7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(3), 0, 0)
        }
        heroTextBox.addView(hubStatusText)
        heroCard.addView(heroTextBox)
        container.addView(heroCard)

        // Section Label
        val sectionTitle = TextView(this).apply {
            text = "เลือกเกมที่ต้องการ"
            setTextColor(Color.parseColor("#E5E5F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        container.addView(sectionTitle)

        // Game 1: Thai Checkers (Active)
        val makhosCard = buildGameCard(
            iconSymbol = "♟",
            iconBgHex = "#292214",
            iconColorHex = "#E5B84B",
            title = "หมากฮอสไทย (ราชันย์)",
            subtitle = "Freed V3 AI • Multi-Ponder + Smart Time + โหมดมหากษัตริย์ 45 FPS",
            badgeText = "พร้อมใช้งาน",
            isReady = true
        ) {
            showMakhosPage()
        }
        makhosHubBadge = makhosCard.second
        container.addView(makhosCard.first)

        // Game 2: Block Puzzle (Coming Soon)
        val blockCard = buildGameCard(
            iconSymbol = "▦",
            iconBgHex = "#1A1D29",
            iconColorHex = "#7B8AB8",
            title = "เกมต่อบล็อก (Block Puzzle)",
            subtitle = "เอนจินช่วยคำนวณวางบล็อกอัตโนมัติ",
            badgeText = "เร็วๆ นี้",
            isReady = false
        ) {
            Toast.makeText(this, "เกมต่อบล็อก เตรียมเพิ่มในอัปเดตถัดไปครับ", Toast.LENGTH_SHORT).show()
        }
        container.addView(blockCard.first)

        // Game 3: Future Engine Slot
        val moreCard = buildGameCard(
            iconSymbol = "✦",
            iconBgHex = "#1A1A24",
            iconColorHex = "#7A7A90",
            title = "เกมกระดาน / เอนจินอื่นๆ",
            subtitle = "รองรับการเพิ่มเกมใหม่ในอนาคต",
            badgeText = "เร็วๆ นี้",
            isReady = false
        ) {
            Toast.makeText(this, "พร้อมรองรับเกมใหม่เพิ่มในอนาคตครับ", Toast.LENGTH_SHORT).show()
        }
        container.addView(moreCard.first)

        scroll.addView(container)
        return scroll
    }
        private fun buildGameCard(
        iconSymbol: String,
        iconBgHex: String,
        iconColorHex: String,
        title: String,
        subtitle: String,
        badgeText: String,
        isReady: Boolean,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = if (isReady) {
                roundBg("#15151E", "#4DE5B84B", 18, 1)
            } else {
                roundBg("#121219", "#242432", 18, 1)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            setOnClickListener { onClick() }
        }

        val iconView = TextView(this).apply {
            text = iconSymbol
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(iconColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            background = roundBg(iconBgHex, "#00000000", 14, 0)
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply {
                marginEnd = dp(14)
            }
        }
        card.addView(iconView)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(this).apply {
            text = title
            setTextColor(if (isReady) Color.WHITE else Color.parseColor("#9C9CB0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(null, Typeface.BOLD)
        }
        textCol.addView(titleView)

        val subView = TextView(this).apply {
            text = subtitle
            setTextColor(Color.parseColor("#88889E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(3), 0, 0)
        }
        textCol.addView(subView)
        card.addView(textCol)

        val badge = TextView(this).apply {
            text = badgeText
            setTextColor(if (isReady) Color.parseColor("#E5B84B") else Color.parseColor("#77778C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = if (isReady) {
                roundBg("#292214", "#66E5B84B", 99, 1)
            } else {
                roundBg("#1C1C26", "#2C2C3A", 99, 1)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        card.addView(badge)

        return card to badge
    }

    private fun buildMakhosPage(): ScrollView {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val backBtn = TextView(this).apply {
            text = "← กลับ"
            setTextColor(Color.parseColor("#E5B84B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(14), dp(8))
            background = roundBg("#171722", "#33E5B84B", 12, 1)
            setOnClickListener { showHubPage() }
        }
        topBar.addView(backBtn)

        val pageTitle = TextView(this).apply {
            text = "หมากฮอสไทย"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(pageTitle)

        val miniAvatar = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.app_cover)
            background = roundBg("#171722", "#80E5B84B", 99, 1)
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
        }
        topBar.addView(miniAvatar)
        container.addView(topBar)

        // Permission Status Card
        val permCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundBg("#15151E", "#282838", 16, 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        permStatusText = TextView(this).apply {
            text = "สิทธิ์การเข้าถึง: กำลังตรวจสอบ..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
        }
        permCard.addView(permStatusText)

        val permDesc = TextView(this).apply {
            text = "เปิดสิทธิ์ค้างไว้ได้เลย ระบบจะยังไม่เริ่มทำงานจนกว่าคุณจะกดปุ่มเปิดตัวช่วยด้านล่าง"
            setTextColor(Color.parseColor("#8D8DA3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
        }
        permCard.addView(permDesc)

        permActionBtn = TextView(this).apply {
            text = "ไปเปิดสิทธิ์การเข้าถึง"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0B0B0F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundBg("#E5B84B", "#00000000", 12, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener { openAccessibilitySettings() }
        }
        permCard.addView(permActionBtn)
        container.addView(permCard)

        // Playstyle Mode Selector
        val modeHeader = TextView(this).apply {
            text = "เลือกสไตล์การเล่น (ชนะ 100% ทุกโหมด)"
            setTextColor(Color.parseColor("#E5E5F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        container.addView(modeHeader)

        addModeOption(
            container,
            MODE_FAST_WIN,
            "⚡ ปิดเกมไวเด็ดขาด (โหมดปัจจุบัน)",
            "Freed V3 เต็มกำลัง (Book คม + ปิดเกมไว) ชัวร์ 100%"
        )
        addModeOption(
            container,
            MODE_COMBO_TRAP,
            "🔥 กินรวดเหนือชั้น (วางกับดักกดดัน)",
            "Practical Trap/Swindle กดดันคู่แข่งให้พลาดง่ายขึ้น (ไม่ลดความแม่นยำ ชนะ 100%)"
        )
        addModeOption(
            container,
            MODE_BALANCED,
            "⚖️ บาลานซ์คุมกระดาน (สมดุล)",
            "คุมกระดานเหนียวแน่น สมดุลทั้งรุก-รับ เปิดเกมปลอดภัย ชนะ 100%"
        )

        // Think Speed & Mode Selector (3 preset modes)
        val speedHeader = TextView(this).apply {
            text = "เลือกโหมดความเร็วและการแจ้งเตือน"
            setTextColor(Color.parseColor("#E5E5F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        }
        container.addView(speedHeader)

        addSpeedOption(
            container,
            SPEED_BETTING,
            "🎯 โหมดมหากษัตริย์ (เรียลไทม์ • เส้นบอก • ไร้เสียง)",
            "จับภาพ 45 FPS • Multi-Ponder คิดดักล่วงหน้า + Smart Time • ลูกศรนำทางทันทีไร้เสียง"
        )
        addSpeedOption(
            container,
            SPEED_BLITZ,
            "⚡ เกมไว / บลิตซ์ (เสียงบอก • Smart Time)",
            "เหมาะกับเกม 1 นาทีแบบฟังเสียง • Multi-Ponder + ออกเสียงไวไม่หมดเวลา"
        )
        addSpeedOption(
            container,
            SPEED_MAX,
            "🧠 คิดเต็มพลัง (เสียงบอก • Deep Search)",
            "เหมาะกับเกมเวลายาว • Freed V3 คิดลึกสุดขีด + Wave-2 Ponder ดักหลายตา"
        )

        addStatusPillToggle(container)

        // Main Big Toggle Button
        toggleAssistantBtn = TextView(this).apply {
            text = "▶ เปิดตัวช่วยหมากฮอส"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0B0B0F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundBg("#E5B84B", "#00000000", 16, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            setOnClickListener { onToggleAssistantClicked() }
        }
        container.addView(toggleAssistantBtn)

        activeHintText = TextView(this).apply {
            text = "สถานะ: ปิดอยู่ (ยังไม่เริ่มทำงาน)"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#8E8EA4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(activeHintText)

        scroll.addView(container)
        return scroll
    }
        private fun addModeOption(parent: LinearLayout, modeKey: String, title: String, desc: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundBg("#15151E", "#262636", 14, 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                getPrefs().edit().putString(KEY_MAKHOS_MODE, modeKey).apply()
                refreshUi()
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, Typeface.BOLD)
        }
        col.addView(titleTv)

        val descTv = TextView(this).apply {
            text = desc
            setTextColor(Color.parseColor("#9292A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(3), 0, 0)
        }
        col.addView(descTv)
        row.addView(col)

        val checkTv = TextView(this).apply {
            text = ""
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E5B84B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginStart = dp(8)
            }
        }
        row.addView(checkTv)

        modeCards[modeKey] = row
        modeChecks[modeKey] = checkTv
        parent.addView(row)
    }

    private fun addStatusPillToggle(parent: LinearLayout) {
        val prefs = getPrefs()
        val checkTv = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E5B84B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(8) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        fun paint() {
            val on = prefs.getBoolean(KEY_SHOW_STATUS_PILL, true)
            checkTv.text = if (on) "✓" else ""
            row.background = if (on) roundBg("#1D1A10", "#E5B84B", 14, 2) else roundBg("#15151E", "#262636", 14, 1)
        }
        row.setOnClickListener {
            val now = !prefs.getBoolean(KEY_SHOW_STATUS_PILL, true)
            prefs.edit().putBoolean(KEY_SHOW_STATUS_PILL, now).apply()
            refreshUi()
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = "📊 ป้ายสถานะเอนจินมุมกระดาน (Mini Status Pill)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = "แสดงผลกระชับ เช่น TB6 WIN #11 · 3v2 K1:1, +1.8⚡ d24 · 7v6 • กดทะลุได้ ไม่บังหมาก"
            setTextColor(Color.parseColor("#9292A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col)
        row.addView(checkTv)
        statusPillCard = row
        statusPillCheck = checkTv
        paint()
        parent.addView(row)
    }

    private fun addSpeedOption(parent: LinearLayout, speedKey: String, title: String, desc: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundBg("#15151E", "#262636", 14, 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                onSpeedOptionSelected(speedKey)
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, Typeface.BOLD)
        }
        col.addView(titleTv)

        val descTv = TextView(this).apply {
            text = desc
            setTextColor(Color.parseColor("#9292A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(3), 0, 0)
        }
        col.addView(descTv)
        row.addView(col)

        val checkTv = TextView(this).apply {
            text = ""
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E5B84B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginStart = dp(8)
            }
        }
        row.addView(checkTv)

        speedCards[speedKey] = row
        speedChecks[speedKey] = checkTv
        parent.addView(row)
    }

    private fun onSpeedOptionSelected(speedKey: String) {
        val prefs = getPrefs()
        val currentlyOn = prefs.getBoolean(KEY_ASSISTANT_ENABLED, false)
        if (currentlyOn && speedKey == SPEED_BETTING &&
            !ScreenCaptureService.isRunning && !ScreenCaptureService.isStarting
        ) {
            requestScreenCapturePermission()
            return
        }
        prefs.edit().putString(KEY_THINK_SPEED, speedKey).apply()
        if (currentlyOn && speedKey != SPEED_BETTING &&
            (ScreenCaptureService.isRunning || ScreenCaptureService.isStarting)
        ) {
            ScreenCaptureService.stop(this)
        }
        refreshUi()
    }

    private fun requestScreenCapturePermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchScreenCaptureIntent()
    }

    private fun launchScreenCaptureIntent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            Toast.makeText(this, "เครื่องนี้ไม่รองรับการจับภาพหน้าจอเรียลไทม์", Toast.LENGTH_LONG).show()
            return
        }
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun onToggleAssistantClicked() {
        val prefs = getPrefs()
        val currentlyOn = prefs.getBoolean(KEY_ASSISTANT_ENABLED, false) || ScreenCaptureService.isStarting
        val selectedSpeed = prefs.getString(KEY_THINK_SPEED, SPEED_BLITZ) ?: SPEED_BLITZ

        if (!currentlyOn) {
            if (!isAccessibilityEnabled()) {
                Toast.makeText(this, "กรุณาเปิดสิทธิ์การเข้าถึงให้ nxaim0zq ก่อนครับ", Toast.LENGTH_LONG).show()
                openAccessibilitySettings()
                return
            }
            if (selectedSpeed == SPEED_BETTING && !ScreenCaptureService.isRunning) {
                requestScreenCapturePermission()
                return
            }
            if (selectedSpeed != SPEED_BETTING &&
                (ScreenCaptureService.isRunning || ScreenCaptureService.isStarting)
            ) {
                ScreenCaptureService.stop(this)
            }
            prefs.edit()
                .putString(KEY_ACTIVE_GAME, "makhos")
                .putBoolean(KEY_ASSISTANT_ENABLED, true)
                .apply()
            if (selectedSpeed != SPEED_BETTING) {
                Toast.makeText(this, "เปิดตัวช่วยหมากฮอสแล้ว เข้าเกมได้เลยครับ", Toast.LENGTH_SHORT).show()
            }
        } else {
            prefs.edit()
                .putBoolean(KEY_ASSISTANT_ENABLED, false)
                .apply()
            ScreenCaptureService.stop(this)
            Toast.makeText(this, "หยุดตัวช่วยแล้วครับ", Toast.LENGTH_SHORT).show()
        }
        refreshUi()
    }

    private fun refreshUi() {
        val prefs = getPrefs()
        val permOk = isAccessibilityEnabled()
        val isOn = prefs.getBoolean(KEY_ASSISTANT_ENABLED, false) && permOk
        val selectedMode = prefs.getString(KEY_MAKHOS_MODE, MODE_FAST_WIN) ?: MODE_FAST_WIN
        val selectedSpeed = prefs.getString(KEY_THINK_SPEED, SPEED_BLITZ) ?: SPEED_BLITZ
        val isStartingCapture = selectedSpeed == SPEED_BETTING && ScreenCaptureService.isStarting && permOk
        val activeOrStarting = isOn || isStartingCapture

        // Update Hub Page
        if (activeOrStarting) {
            hubStatusText.text = "● กำลังทำงาน: หมากฮอสไทย (${modeShortName(selectedMode)} • ${speedShortName(selectedSpeed)})"
            hubStatusText.setTextColor(Color.parseColor("#34D399"))
            makhosHubBadge.text = "กำลังทำงาน"
            makhosHubBadge.setTextColor(Color.parseColor("#34D399"))
            makhosHubBadge.background = roundBg("#112920", "#6634D399", 99, 1)
        } else {
            hubStatusText.text = "○ ยังไม่เปิดตัวช่วย • แตะที่เกมเพื่อตั้งค่าและเริ่ม"
            hubStatusText.setTextColor(Color.parseColor("#B8B8C7"))
            makhosHubBadge.text = "พร้อมใช้งาน"
            makhosHubBadge.setTextColor(Color.parseColor("#E5B84B"))
            makhosHubBadge.background = roundBg("#292214", "#66E5B84B", 99, 1)
        }

        // Update Permission Card
        if (permOk) {
            permStatusText.text = "สิทธิ์การเข้าถึง: เปิดเรียบร้อย ✓"
            permStatusText.setTextColor(Color.parseColor("#34D399"))
            permActionBtn.visibility = View.GONE
        } else {
            permStatusText.text = "สิทธิ์การเข้าถึง: ยังไม่ได้เปิด"
            permStatusText.setTextColor(Color.parseColor("#F59E0B"))
            permActionBtn.visibility = View.VISIBLE
        }

        // Update Mode Cards
        for ((key, card) in modeCards) {
            val active = (key == selectedMode)
            card.background = if (active) {
                roundBg("#201C14", "#E5B84B", 14, 2)
            } else {
                roundBg("#15151E", "#262636", 14, 1)
            }
            modeChecks[key]?.text = if (active) "✓" else ""
        }

        // Update Speed Cards
        for ((key, card) in speedCards) {
            val active = (key == selectedSpeed)
            val strokeHex = if (key == SPEED_BETTING) "#00E5FF" else "#E5B84B"
            val fillHex = if (key == SPEED_BETTING) "#10222A" else "#201C14"
            card.background = if (active) {
                roundBg(fillHex, strokeHex, 14, 2)
            } else {
                roundBg("#15151E", "#262636", 14, 1)
            }
            speedChecks[key]?.setTextColor(Color.parseColor(strokeHex))
            speedChecks[key]?.text = if (active) "✓" else ""
        }

        // Update Mini Status Pill Toggle
        val pillOn = prefs.getBoolean(KEY_SHOW_STATUS_PILL, true)
        statusPillCheck?.text = if (pillOn) "✓" else ""
        statusPillCard?.background = if (pillOn) {
            roundBg("#1D1A10", "#E5B84B", 14, 2)
        } else {
            roundBg("#15151E", "#262636", 14, 1)
        }

        // Update Toggle Button
        if (activeOrStarting) {
            toggleAssistantBtn.text = "■ หยุดตัวช่วย (กำลังทำงาน)"
            toggleAssistantBtn.setTextColor(Color.WHITE)
            toggleAssistantBtn.background = roundBg("#DC2626", "#00000000", 16, 0)
            val captureTag = if (selectedSpeed == SPEED_BETTING) {
                when {
                    ScreenCaptureService.isRunning -> " • 45 FPS ✓"
                    ScreenCaptureService.isStarting -> " • กำลังเปิด 45 FPS..."
                    else -> " • โหมดสำรอง 1 FPS"
                }
            } else {
                ""
            }
            activeHintText.text = "สถานะ: กำลังทำงาน • ${modeShortName(selectedMode)} • ${speedShortName(selectedSpeed)}$captureTag"
            activeHintText.setTextColor(Color.parseColor("#34D399"))
        } else {
            toggleAssistantBtn.text = if (selectedSpeed == SPEED_BETTING) {
                "▶ เปิดโหมดมหากษัตริย์ (กด เริ่มเลย)"
            } else {
                "▶ เปิดตัวช่วยหมากฮอส"
            }
            toggleAssistantBtn.setTextColor(Color.parseColor("#0B0B0F"))
            toggleAssistantBtn.background = roundBg(
                if (selectedSpeed == SPEED_BETTING) "#00E5FF" else "#E5B84B",
                "#00000000",
                16,
                0
            )
            activeHintText.text = "สถานะ: ปิดอยู่ (ยังไม่เริ่มทำงานจนกว่าจะกดเปิด)"
            activeHintText.setTextColor(Color.parseColor("#8E8EA4"))
        }
    }

    private fun modeShortName(mode: String): String = when (mode) {
        MODE_COMBO_TRAP -> "กินรวดเหนือชั้น"
        MODE_BALANCED -> "บาลานซ์"
        else -> "ปิดเกมไว"
    }

    private fun speedShortName(speed: String): String = when (speed) {
        SPEED_BETTING -> "มหากษัตริย์ (เส้นบอกเรียลไทม์)"
        SPEED_MAX -> "คิดเต็มพลัง (Deep Search)"
        else -> "บลิตซ์ (Smart Time)"
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any {
            it.resolveInfo?.serviceInfo?.packageName == packageName
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(this, "กรุณาเปิด การตั้งค่า -> การช่วยเหลือพิเศษ", Toast.LENGTH_LONG).show()
        }
    }

    private fun getPrefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundBg(fillHex: String, strokeHex: String, radiusDp: Int, strokeDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeDp > 0) {
                setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }
    }
}