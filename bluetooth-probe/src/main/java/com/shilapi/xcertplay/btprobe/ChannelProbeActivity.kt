package com.shilapi.xcertplay.btprobe

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** 1280x720 横屏：左侧通道探针按钮，右侧滚动结果。Phase 0 + Phase 4 前置探测。 */
class ChannelProbeActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var output: TextView
    private lateinit var autoSppButton: Button
    private lateinit var monitorButton: Button
    private var apMonitor: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        record("CarPlay 通道探针启动 uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()}")
        runProbe { ChannelProbes.environment(this, ::record) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(24, 24, 12, 24)
        }
        fun button(text: String, action: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.textSize = 18f
            b.setOnClickListener { action() }
            left.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 96))
        }
        // 最顶部：返回主测试页。
        val backButton = Button(this)
        backButton.text = "← 返回主测试页"
        backButton.textSize = 20f
        backButton.setTextColor(Color.WHITE)
        backButton.setBackgroundColor(Color.rgb(70, 70, 90))
        backButton.setOnClickListener {
            startActivity(android.content.Intent(this, ProbeActivity::class.java))
            finish()
        }
        left.addView(backButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 96))
        // 最显眼位置：ADB 开关（重启后手动开启 ADB 用）。
        val adbButton = Button(this)
        adbButton.textSize = 22f
        adbButton.setBackgroundColor(Color.rgb(20, 110, 60))
        adbButton.setOnClickListener {
            if (!adbButton.isEnabled) return@setOnClickListener
            val target = adbOn != true
            adbButton.isEnabled = false
            adbButton.text = "执行中… 切换为 ${if (target) "ON" else "OFF"}"
            worker.execute {
                val result = runCatching {
                    ChannelProbes.adbToggle(this@ChannelProbeActivity, target, ::record)
                }.getOrElse { "ADB 切换异常: ${it.javaClass.simpleName}: ${it.message}" }
                record(result)
                Thread.sleep(1500)
                refreshAdbButtonAsync(adbButton)
            }
        }
        left.addView(adbButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 140))
        refreshAdbButtonAsync(adbButton)
        button("一键全部执行") {
            runProbe { ChannelProbes.environment(this, ::record) }
            runProbe { ChannelProbes.blueforceReachability(::record) }
            runProbe { ChannelProbes.sppCurrent(::record) }
            runProbe { ChannelProbes.debugLevelCurrent(::record) }
            runProbe { ChannelProbes.setAppleCertAndRecheck(::record) }
            runProbe { ChannelProbes.ipodAuthState(::record) }
            runProbe { ChannelProbes.bluetoothAdapterInfo(::record) }
            runProbe { ChannelProbes.hotspotInfo(this, ::record) }
            runProbe { ChannelProbes.systemServicesInventory(::record) }
            runProbe { HotspotArbitrationProbe.lockHolders(this) }
            runProbe { HmiCoordinationProbe.carModeManagerInventory(::record) }
            runProbe { HmiCoordinationProbe.foregroundActivity(this) }
        }
        button("环境信息") { runProbe { ChannelProbes.environment(this, ::record) } }
        button("SPP Apple 当前值") { runProbe { ChannelProbes.sppCurrent(::record) } }
        button("调试级别") { runProbe { ChannelProbes.debugLevelCurrent(::record) } }
        button("设置 CERT_APPLE 并复读 SPP（核心）") { runProbe { ChannelProbes.setAppleCertAndRecheck(::record) } }
        button("iAP2 认证芯片 / 链路") { runProbe { ChannelProbes.ipodAuthState(::record) } }
        button("Blueforce 可达性") { runProbe { ChannelProbes.blueforceReachability(::record) } }
        button("车载热点信息") { runProbe { ChannelProbes.hotspotInfo(this, ::record) } }
        button("蓝牙适配器信息") { runProbe { ChannelProbes.bluetoothAdapterInfo(::record) } }
        button("系统服务清单（Phase 4 前置）") { runProbe { ChannelProbes.systemServicesInventory(::record) } }
        button("测试结论（2026-11-11 验证记录）") { runProbe { ChannelProbes.testConclusions() } }
        button("车机 MFi 芯片测试（I2C）") { runProbe { IapAuthChipProbe.run(this, ::record) } }
        button("热点锁持有者探测") { runProbe { HotspotArbitrationProbe.lockHolders(this) } }
        monitorButton = Button(this)
        monitorButton.setOnClickListener {
            if (apMonitor != null) {
                runCatching { apMonitor?.close() }
                apMonitor = null
                record("AP 状态监听已停止")
            } else {
                apMonitor = HotspotArbitrationProbe.startMonitor(this) { event ->
                    record(event)
                }
            }
            refreshMonitorButton()
        }
        left.addView(monitorButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 96))
        refreshMonitorButton()
        button("AP 启动方式对比（框架 vs root）") { runProbe { HotspotArbitrationProbe.compareStart(this, ::record) } }
        button("HMI 模式/场景探测") {
            runProbe { HmiCoordinationProbe.carModeManagerInventory(::record) }
            runProbe { HmiCoordinationProbe.carplayTransitionAttempt(::record) }
            runProbe { HmiCoordinationProbe.foregroundActivity(this) }
        }
        autoSppButton = Button(this)
        autoSppButton.setOnClickListener {
            val next = !ChannelProbes.autoSppAtBoot(this)
            ChannelProbes.setAutoSppAtBoot(this, next)
            refreshAutoSppButton()
            record("开机自动设置 SPP -> $next")
        }
        left.addView(autoSppButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 96))
        refreshAutoSppButton()
        fun bootToggle(label: String, current: () -> Boolean, set: (Boolean) -> Unit): Button {
            val b = Button(this)
            fun refresh() { b.text = if (current()) "$label：开（点击关闭）" else "$label：关（点击开启）" }
            b.setOnClickListener { val next = !current(); set(next); refresh(); record("$label -> $next") }
            left.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 96))
            refresh()
            return b
        }
        bootToggle("开机自动开网络 ADB", { ChannelProbes.autoAdbTcpAtBoot(this) },
            { ChannelProbes.setAutoAdbTcpAtBoot(this, it) })
        bootToggle("开机准备车机热点（系统自启模式只观察）", { ChannelProbes.autoHotspotAtBoot(this) },
            { ChannelProbes.setAutoHotspotAtBoot(this, it) })
        button("立即执行：开网络 ADB + 起热点") { runProbe {
            buildString {
                appendLine(ChannelProbes.bootEnableAdbTcp(this@ChannelProbeActivity, ::record))
                appendLine(ChannelProbes.bootHotspot(this@ChannelProbeActivity, log = ::record))
            }
        } }

        val right = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f)
            setPadding(12, 24, 24, 24)
        }
        output = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.TOP
        }
        right.addView(output, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(left)
        root.addView(right)
        setContentView(root)
    }

    private fun refreshAutoSppButton() {
        autoSppButton.text = if (ChannelProbes.autoSppAtBoot(this))
            "开机自动设置 SPP：开（点击关闭）" else "开机自动设置 SPP：关（点击开启）"
    }

    private var adbOn: Boolean? = null

    private fun refreshAdbButton(button: Button, state: String, on: Boolean?) {
        button.text = "$state\n点击切换为 ${if (on == true) "OFF" else "ON"}"
    }

    /** 后台读取真实 ADB 状态（root 兜底），期间按钮禁用并显示"读取中…"。 */
    private fun refreshAdbButtonAsync(button: Button) {
        button.isEnabled = false
        button.text = "ADB 状态读取中…"
        worker.execute {
            val (state, on) = ChannelProbes.adbState(this)
            adbOn = on
            runOnUiThread {
                if (!isDestroyed) {
                    button.isEnabled = true
                    refreshAdbButton(button, state, on)
                }
            }
        }
    }

    private fun refreshMonitorButton() {
        monitorButton.text = if (apMonitor != null) "AP 状态监听：开（点击停止）" else "AP 状态监听：关（点击开始）"
    }

    override fun onDestroy() {
        apMonitor?.close()
        apMonitor = null
        super.onDestroy()
    }

    private fun runProbe(probe: () -> String) {
        worker.execute {
            val started = System.currentTimeMillis()
            val text = runCatching { probe() }.getOrElse {
                "探针异常: ${it.javaClass.simpleName}: ${it.message}"
            }
            val elapsed = System.currentTimeMillis() - started
            record("${text.trim()}\n---- 耗时 ${elapsed}ms ----")
        }
    }

    private fun record(text: String) {
        ChannelProbeLog.log(this, text.replace("\n", " | "))
        runOnUiThread {
            // 最新结果置顶，免滚动即可看到 ADB 开关执行结果。
            output.text = "$text\n\n" + output.text
        }
    }
}
