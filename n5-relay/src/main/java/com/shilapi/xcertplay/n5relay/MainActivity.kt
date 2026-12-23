package com.shilapi.xcertplay.n5relay

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** 简易配置页：车机热点 SSID/密码、目标地址、转发端口表；一键启动中转服务。 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("relay", MODE_PRIVATE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); setPadding(40, 40, 40, 40) }
        fun label(text: String): TextView = TextView(this).apply {
            this.text = text; setTextColor(Color.WHITE); textSize = 16f
        }
        fun input(default: String): EditText = EditText(this).apply {
            setText(default); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 110)
        }
        root.addView(label("车机热点 SSID"))
        val ssid = input(prefs.getString("ssid", "Camry-a6EZ") ?: "Camry-a6EZ")
        root.addView(ssid)
        root.addView(label("车机热点密码"))
        val pass = input(prefs.getString("pass", "") ?: "")
        root.addView(pass)
        root.addView(label("车机地址（默认 192.168.43.1）"))
        val host = input(prefs.getString("host", "192.168.43.1") ?: "192.168.43.1")
        root.addView(host)
        root.addView(label("转发表 local=target（逗号分隔，如 15555=5555,18721=8721）"))
        val forwards = input(prefs.getString("forwards", "15555=5555,18721=8721") ?: "15555=5555,18721=8721")
        root.addView(forwards)
        val start = Button(this).apply {
            text = "启动中转"
            setOnClickListener {
                prefs.edit()
                    .putString("ssid", ssid.text.toString())
                    .putString("pass", pass.text.toString())
                    .putString("host", host.text.toString())
                    .putString("forwards", forwards.text.toString())
                    .apply()
                startService(Intent(this@MainActivity, RelayService::class.java)
                    .putExtra("ssid", ssid.text.toString())
                    .putExtra("pass", pass.text.toString())
                    .putExtra("host", host.text.toString())
                    .putExtra("forwards", forwards.text.toString()))
            }
        }
        root.addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 120))
        setContentView(root)
    }
}
