package com.example.makhoshelper

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Makhos Helper (เอนจินคำนวณลึก)"
            textSize = 22f
            setPadding(0, 0, 0, 24)
        }

        val desc = TextView(this).apply {
            text = "1. กดปุ่มด้านล่างเพื่อเปิดสิทธิ์ การช่วยเหลือพิเศษ (Accessibility)\n" +
                "2. บน Android 13+ ถ้าโดนล็อกให้เข้า ข้อมูลแอป > จุดสามจุด > Allow restricted settings\n" +
                "3. เอนจินใช้ Iterative Deepening + Zobrist TT คำนวณล่วงหน้าภายใน 1.5 วิ/ตา"
            textSize = 15f
            setPadding(0, 0, 0, 36)
        }

        val btn = Button(this).apply {
            text = "เปิดการตั้งค่า Accessibility"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        layout.addView(title)
        layout.addView(desc)
        layout.addView(btn)
        setContentView(layout)
    }
}
