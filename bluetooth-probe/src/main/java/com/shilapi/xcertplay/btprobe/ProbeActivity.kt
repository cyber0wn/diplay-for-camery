package com.shilapi.xcertplay.btprobe

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.View
import android.widget.*
import androidx.core.content.FileProvider
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 1280×720 横屏：左侧步骤，右侧证据；设备选择和报告独立于主 DiPlay。 */
class ProbeActivity : Activity() {
    companion object {
        /** 交接流程是否正在执行（看门狗据此避免重复拉起）。 */
        @Volatile var flowRunning = false
        private const val UI_LOG_CHARACTERS = 6_000
        private const val UI_LOG_REFRESH_MILLIS = 750L
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)
    private val renderScheduled = AtomicBoolean(false)
    private val uiFirstDrawn = AtomicBoolean(false)
    private val renderReport = Runnable {
        renderScheduled.set(false)
        if (!isDestroyed && uiFirstDrawn.get() && ::output.isInitialized) {
            output.text = report.read().takeLast(UI_LOG_CHARACTERS)
            logScroll.post { if (!isDestroyed) logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
    private lateinit var report: ProbeReport
    private lateinit var output: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var devices: Spinner
    private lateinit var hotspotSsid: EditText
    private lateinit var originalProfile: EditText
    private lateinit var hotspotPassword: EditText
    private lateinit var status: TextView
    private val buttons = mutableListOf<Button>()
    private val stages = mutableListOf<TextView>()
    private val pioneer = PioneerAdapter()
    private var paired = emptyList<PairedDevice>()
    private var adapterAvailable = false
    private var busy = false
    private var receiverRegistered = false
    private val activityId = java.util.UUID.randomUUID().toString()
    private val sessionId = java.util.UUID.randomUUID().toString()
    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val extras = runCatching { intent.extras?.keySet()?.joinToString { key ->
                "$key=${intent.extras?.get(key)}"
            } }.getOrElse { "extras 无法解码：${message(it)}" }
            record("蓝牙事件 ${intent.action} $extras")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val enteredAt = android.os.SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        val desktopReady = ProbeDesktopGate.readyThisBoot(this)
        val gateCheckedAt = android.os.SystemClock.elapsedRealtime()
        val entry = ProbeTimeline.marker("APP_ONCREATE_ENTER", enteredAt, sessionId, activityId,
            "entryKind=${if (!desktopReady) "deferred" else if (savedInstanceState != null) "recreate" else "launch"} " +
                "recreated=${savedInstanceState != null} desktopAccepted=$desktopReady")
        ChannelProbeLog.log(this, entry)
        val gateMarker = ProbeTimeline.marker(
            if (desktopReady) "APP_DESKTOP_ACCEPTED" else "APP_DESKTOP_DEFERRED",
            gateCheckedAt, sessionId, activityId, "source=onCreate")
        ChannelProbeLog.log(this, gateMarker)
        ProbeWatchdog.schedule(this)
        if (!desktopReady) {
            ProbeTimeline.rememberDeferred(entry)
            ProbeTimeline.rememberDeferred(gateMarker)
            ChannelProbeLog.log(this, "DESKTOP_GATE_DEFER 外部启动已接收；等待本次开机完成及动画停止，不展示测试界面或连接")
            ProbeDesktopGate.request(this, intent)
            finish()
            val returnedAt = android.os.SystemClock.elapsedRealtime()
            val returned = ProbeTimeline.marker("APP_ONCREATE_RETURN", returnedAt, sessionId, activityId,
                "desktopAccepted=false entryKind=deferred")
            ChannelProbeLog.log(this, returned)
            ProbeTimeline.rememberDeferred(returned)
            return
        }
        // Root startup is needed by hotspot post-configuration and Bluetooth diagnostics.
        // Overlap its cold launch with UI/device preparation, after the boot readiness proof. All
        // class/file/bootstrap work stays on this worker; the shared owner deduplicates it.
        val app = applicationContext
        Thread({
            ChannelProbeLog.log(app, "ROOT_PREWARM_BEGIN source=desktop_ready_activity")
            runCatching { com.shilapi.xcertplay.pioneer.PioneerRootSession.start(app) }
                .onSuccess { ChannelProbeLog.log(app, "ROOT_PREWARM_SUBMITTED source=desktop_ready_activity（请求已提交，非就绪判定）") }
                .onFailure { ChannelProbeLog.log(app, "ROOT_PREWARM_FAILED ${it.javaClass.simpleName}（热点序列仍保留原有启动/兜底）") }
        }, "probe-desktop-root-warm").apply { isDaemon = true; start() }
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        report = ProbeReport(this)
        (ProbeTimeline.earlyMarkers() + listOf(entry, gateMarker)).forEach { report.append(it) }
        PioneerBlueforceNative.configure(this, ::record)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        record("新测试会话 uid=${Process.myUid()} pid=${Process.myPid()}；历史日志仅供回溯")
        registerEvents()
        refreshDevices(if (autoConnectOnLaunch() && ProbeHotspotControl.automaticAllowed(this) && !intent.hasExtra("probe_action") && !uiOnlyThisBoot(intent)) {
            { if (!isDestroyed) autoConnectFlow() }
        } else null)
        dispatchProbeIntent(intent)
        ProbeRemote.start(this)
        record("局域网调试服务已启动（8721/9911/9912）")
        val returnedAt = android.os.SystemClock.elapsedRealtime()
        val returned = ProbeTimeline.marker("APP_ONCREATE_RETURN", returnedAt, sessionId, activityId,
            "desktopAccepted=true recreated=${savedInstanceState != null}")
        ChannelProbeLog.log(this, returned)
        report.append(returned)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun uiOnlyThisBoot(command: Intent): Boolean {
        if (!command.getBooleanExtra("probe_ui_only", false)) return false
        val boot = runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull()
        // Recent-task restoration can retain Intent extras across a reboot.
        return ProbeDesktopPolicy.sameBoot(command.getStringExtra("probe_ui_only_boot_id"), boot)
    }

    fun autoConnectOnLaunch(): Boolean =
        getSharedPreferences("carplay-probe-auto", MODE_PRIVATE).getBoolean("connect_on_launch", true)

    fun setAutoConnectOnLaunch(enabled: Boolean) {
        getSharedPreferences("carplay-probe-auto", MODE_PRIVATE).edit()
            .putBoolean("connect_on_launch", enabled).apply()
    }

    /** 模拟用户开机自动连接：起热点（与 boot 序列互斥 + 租约锁）→ 选 iPhone → 完整蓝牙交接。 */
    private fun autoConnectFlow() {
        if (!ProbeHotspotControl.automaticAllowed(this)) { record("用户关闭热点或正在操作开关，跳过自动连接"); return }
        if (busy) { mainHandler.postDelayed({ if (!isDestroyed) autoConnectFlow() }, 3_000); return }
        runTest {
            record("自动连接流程：热点准备（单飞）与蓝牙识别认证并行 → 就绪后下发 Wi-Fi 参数")
            val monitor = HotspotArbitrationProbe.startMonitor(this) { record(it) }
            try {
                val device = awaitAutoConnectDevice()
                getSharedPreferences("carplay-probe-auto", MODE_PRIVATE).edit()
                    .putString("last_address", device.address).apply()
                record("自动连接：目标=${device.name} ${device.address}")
                val verified = fullCarPlay(device, false, CarPlayProbeSettings("", "", true))
                record("自动连接流程结束：以 bluetoothWorkVerified 与分阶段证据为准")
                if (verified) {
                    ProbeWatchdog.markSuccess(this)
                    record("看门狗：本轮交接成功标记已更新")
                } else {
                    record("看门狗：本轮未达 bluetoothWorkVerified，不标记成功（看门狗将继续重试）")
                }
                // 芯片探测放交接之后：不阻塞连接建立（探测耗时 ~60s，仅做记录）。
                if (this.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).getBoolean("chip_probe_enabled", true)) {
                val chip = IapAuthChipProbe.run(this, ::record)
                IapAuthChipProbe.saveResult(this, chip)
                record(chip)
                record("MFi 后端决策：芯片=${if (IapAuthChipProbe.chipOk(chip)) "可用（记录，待 Phase 2 接入）" else "不可达/未验证"} → 本次交接已用内置 MFi 兜底")
                }
            } finally {
                runCatching { monitor.close() }
            }
        }
    }
    private fun awaitAutoConnectDevice(): PairedDevice {
        val target = getSharedPreferences("carplay-probe-auto", MODE_PRIVATE).getString("last_address", null)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(360)
        var lastState = ""
        while (true) {
            check(!cancelled.get() && System.nanoTime() < deadline) { "等待蓝牙平台及目标配对就绪超时或取消" }
            val spp = pioneer.query("getSppEnableApple") == true
            val pairedNow = if (spp) pioneer.paired() else emptyList()
            val device = if (!target.isNullOrBlank()) pairedNow.firstOrNull { it.address.equals(target, true) }
                else pairedNow.firstOrNull { it.name.contains("iPhone", true) || it.name.contains("Apple", true) }
            if (device != null) {
                record("BT_PLATFORM_READY monoMs=${android.os.SystemClock.elapsedRealtime()}")
                return device
            }
            val state = "spp=$spp targetPaired=${device != null}"
            if (state != lastState) { record("BT_PLATFORM_WAIT $state"); lastState = state }
            Thread.sleep(500)
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!ProbeDesktopGate.readyThisBoot(this)) {
            ProbeDesktopGate.request(this, intent)
            finish()
            return
        }
        setIntent(intent)
        dispatchProbeIntent(intent)
        if (!intent.hasExtra("probe_action") && !uiOnlyThisBoot(intent) && autoConnectOnLaunch() && ProbeHotspotControl.automaticAllowed(this) && !busy) {
            mainHandler.post { if (!isDestroyed && !busy) autoConnectFlow() }
        }
    }
    private fun dispatchProbeIntent(command: Intent) {
        val action = command.getStringExtra("probe_action") ?: return
        val handler = android.os.Handler(mainLooper)
        val task = object : Runnable {
            override fun run() {
                if (isDestroyed) return
                if (busy) { handler.postDelayed(this, 250); return }
                runTest {
                    record("ADB 技术验证 action=$action")
                    when (action) {
                        "wifi_hotspot_diag", "wifi_hotspot_start", "wifi_hotspot_5g", "wifi_hotspot_status", "wifi_hotspot_stop", "wifi_hotspot_firewall" -> {
                            val result = when (action) {
                                "wifi_hotspot_firewall" -> runCatching { DiPlayRoot.firewall(this@ProbeActivity, ::record) { cancelled.get() } }
                                "wifi_hotspot_start" -> runCatching {
                                    ProbeHotspotControl.request(this@ProbeActivity,true,log=::record)
                                    "开启请求已保存，后台处理；以实际热点状态为准"
                                }
                                "wifi_hotspot_5g" -> runCatching { DiPlayRoot.fiveGhz(this@ProbeActivity, ::record) { cancelled.get() } }
                                "wifi_hotspot_stop" -> runCatching {
                                    ProbeHotspotControl.request(this@ProbeActivity,false,{ cancelled.set(true) },::record)
                                    "关闭请求已保存，后台处理；以实际热点状态为准"
                                }
                                else -> runCatching { DiPlayRoot.status(this@ProbeActivity, ::record) { cancelled.get() } }
                            }
                            record(result.fold(onSuccess = { it }, onFailure = { "热点动作失败: ${it.message}" }))
                        }
                        "bluetooth" -> inspect(commandTarget(command))
                        "blueforce_callback_audit" -> PioneerCallbackRepair(this@ProbeActivity,cancelled,::record).audit()
                        "blueforce_callback_repair" -> PioneerCallbackRepair(this@ProbeActivity,cancelled,::record).repair()
                        "blueforce_restore_profile" -> PioneerSerialProbe(this@ProbeActivity,pioneer,cancelled,::record)
                            .restoreProfile(commandTarget(command),command.getIntExtra("profile_mask",-1))
                        "blueforce_observe" -> serial(commandTarget(command), false)
                        "blueforce_carplay", "blueforce_carplay_ap", "blueforce_prepare_carplay", "blueforce_prepare_carplay_ap" -> fullCarPlay(commandTarget(command),
                            action.startsWith("blueforce_prepare_carplay"), commandSettings(command))
                        "blueforce_iap2" -> serial(commandTarget(command), true)
                        "blueforce_prepare_iap2" -> serial(commandTarget(command), true, true)
                        "audio_inventory" -> AudioChannelProbe(this@ProbeActivity, ::record, cancelled).inventory()
                        "audio" -> AudioChannelProbe(this@ProbeActivity, ::record, cancelled).play(
                            command.getIntExtra("source", 300), command.getIntExtra("stream", 401),
                            command.getStringExtra("token"), command.getIntExtra("focus_stream", -1),
                            command.getIntExtra("duration_ms", 8000), command.getBooleanExtra("restore", true))
                        else -> record("未知验证动作=$action")
                    }
                }
            }
        }
        handler.postDelayed(task, 500)
    }
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.rgb(12, 17, 27))
        }
        root.addView(label("CarPlay 蓝牙协商 · 分步验证", 23f))
        status = label("普通 APP · 先查接口与证据，再推进协议", 14f)
        root.addView(status)
        val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(columns, LinearLayout.LayoutParams(-1, 0, 1f))
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), dp(14), 0)
        }
        val leftScroll = ScrollView(this).apply { addView(left) }
        columns.addView(leftScroll, LinearLayout.LayoutParams(0, -1, 0.38f))
        left.addView(Button(this).apply {
            text = "▶ ADB 开关 / CarPlay 通道探针（重启后点这里开 ADB）"
            isAllCaps = false
            textSize = 19f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(16, 110, 56))
            setOnClickListener { startActivity(Intent(this@ProbeActivity, ChannelProbeActivity::class.java)) }
        }, LinearLayout.LayoutParams(-1, dp(76)))
        // Keep recovery available even while the test worker is busy or blocked.
        left.addView(Button(this).apply {
            text = "结束测试 APP 进程（手动重试）"
            isAllCaps = false
            textSize = 17f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(150, 45, 40))
            setOnClickListener {
                record("MANUAL_PROCESS_EXIT 用户结束当前测试 APP 进程，重新打开后可重试")
                cancelled.set(true)
                Process.killProcess(Process.myPid())
            }
        }, LinearLayout.LayoutParams(-1, dp(56)))
        val autoButton = Button(this).apply {
            isAllCaps = false
            textSize = 17f
            setOnClickListener {
                val next = !autoConnectOnLaunch()
                setAutoConnectOnLaunch(next)
                text = if (next) "启动自动连接：开（模拟开机自连）" else "启动自动连接：关"
                record("启动自动连接 -> $next")
            }
        }
        autoButton.text = if (autoConnectOnLaunch()) "启动自动连接：开（模拟开机自连）" else "启动自动连接：关"
        left.addView(autoButton, LinearLayout.LayoutParams(-1, dp(56)))
        val hotspotSwitch = Switch(this).apply {
            text="车机热点（记住开关，开机恢复）"
            isChecked=ProbeHotspotControl.enabled(this@ProbeActivity)
            setTextColor(Color.WHITE)
        }
        val hotspotState=label("实际热点：${HotspotArbitrationProbe.apStateName(HotspotArbitrationProbe.apState(this))}；关闭后将停止自动连接",13f)
        left.addView(hotspotSwitch,LinearLayout.LayoutParams(-1,dp(56)))
        left.addView(hotspotState)
        val retryHotspot=Button(this).apply { text="重试当前热点开关"; isAllCaps=false }
        left.addView(retryHotspot,LinearLayout.LayoutParams(-1,dp(48)))
        val applyHotspotSwitch: (Boolean) -> Unit = { on ->
            hotspotSwitch.isEnabled=false
            retryHotspot.isEnabled=false
            hotspotState.text=if(on) "正在开启热点…" else "关闭选择已保存，等待当前操作结束…"
            runCatching {
                ProbeHotspotControl.request(this,on,{ cancelled.set(true) },::record) { failure ->
                    runOnUiThread {
                        if(!isDestroyed) {
                            hotspotSwitch.isEnabled=true
                            retryHotspot.isEnabled=true
                            hotspotSwitch.isChecked=ProbeHotspotControl.enabled(this)
                            hotspotState.text="实际热点：${HotspotArbitrationProbe.apStateName(HotspotArbitrationProbe.apState(this))}；"+
                                (failure?.let { "操作未完成：${message(it)}" } ?: if(on) "已开启" else "已关闭，看门狗不会代开")
                        }
                    }
                }
            }.onFailure {
                hotspotSwitch.isEnabled=true
                retryHotspot.isEnabled=true
                hotspotSwitch.isChecked=ProbeHotspotControl.enabled(this)
                hotspotState.text="操作未提交：${message(it)}"
            }
        }
        hotspotSwitch.setOnClickListener { applyHotspotSwitch(hotspotSwitch.isChecked) }
        retryHotspot.setOnClickListener { applyHotspotSwitch(ProbeHotspotControl.enabled(this)) }
        val keepMode = Switch(this).apply {
            text = "保持热点模式（断开后不切回 STA）"
            isChecked = ProbeHotspotRetention.keep(this@ProbeActivity)
            setTextColor(Color.WHITE)
            setOnClickListener {
                runCatching { ProbeHotspotRetention.setKeep(this@ProbeActivity, isChecked) }
                    .onSuccess { record("热点保留模式=$isChecked；已断开时关闭则立即切回STA，连接中关闭则断开后计时") }
                    .onFailure { record("保留策略设置失败：${message(it)}"); isChecked = ProbeHotspotRetention.keep(this@ProbeActivity) }
            }
        }
        left.addView(keepMode, LinearLayout.LayoutParams(-1, dp(64)))
        val retentionDuration = Button(this).apply { isAllCaps = false }
        fun updateRetentionDuration() { retentionDuration.text = "关闭保持模式后，断开保留：${ProbeHotspotRetention.seconds(this)} 秒" }
        updateRetentionDuration()
        retentionDuration.setOnClickListener {
            val values = intArrayOf(0, 10, 20, 30, 60)
            val labels = values.map { if (it == 0) "立即切回 STA" else "$it 秒" }.toTypedArray()
            android.app.AlertDialog.Builder(this).setTitle("断开后的热点保留时长")
                .setSingleChoiceItems(labels, values.indexOf(ProbeHotspotRetention.seconds(this))) { dialog, which ->
                    ProbeHotspotRetention.setSeconds(this, values[which]); updateRetentionDuration(); dialog.dismiss()
                    record("热点保留时长=${values[which]}秒，下次断开生效")
                }.setNegativeButton("取消", null).show()
        }
        left.addView(retentionDuration, LinearLayout.LayoutParams(-1, dp(56)))
        val directFive = CheckBox(this).apply {
            text="首次直启5GHz（实验，下一次冷启动验证）"
            isChecked=ProbeHotspotControl.directFirstFive(this@ProbeActivity)
            setTextColor(Color.WHITE)
            setOnClickListener { view ->
                val button=view as CheckBox
                val on=button.isChecked
                runCatching { ProbeHotspotControl.setDirectFirstFive(this@ProbeActivity,on) }
                    .onSuccess { record("首次5GHz实验=$on；仅下次热点创建尝试，暖复用不算验证通过") }
                    .onFailure { record("直启实验未切换：${message(it)}"); button.isChecked=!on }
            }
        }
        left.addView(directFive,LinearLayout.LayoutParams(-1,dp(64)))
        buttons.add(directFive)
        val hotspotPath = Button(this).apply { isAllCaps = false; textSize = 15f }
        fun updateHotspotPath() {
            hotspotPath.text = when (ChannelProbes.bootStrategy(this)) {
                ChannelProbes.SYSTEM_AP_EARLY -> "热点：提前请求 AP 实验（点击切被动对照）"
                ChannelProbes.SYSTEM_AP_OBSERVE -> "热点：系统自启被动对照（点击切旧兜底）"
                else -> "热点：旧兜底策略（点击切提前请求 AP 实验）"
            }
        }
        updateHotspotPath()
        hotspotPath.setOnClickListener {
            runCatching {
                val next = when (ChannelProbes.bootStrategy(this)) {
                    ChannelProbes.SYSTEM_AP_EARLY -> ChannelProbes.SYSTEM_AP_OBSERVE
                    ChannelProbes.SYSTEM_AP_OBSERVE -> ChannelProbes.previousBootStrategy(this)
                    else -> ChannelProbes.SYSTEM_AP_EARLY
                }
                ChannelProbes.setBootStrategy(this, next)
                updateHotspotPath()
                directFive.isChecked=ProbeHotspotControl.directFirstFive(this)
                record("热点路径已保存：$next；下一次连接生效")
            }.onFailure { record("热点路径未切换：${message(it)}") }
        }
        left.addView(hotspotPath, LinearLayout.LayoutParams(-1, dp(64)))
        buttons.add(hotspotPath)
        devices = Spinner(this).apply { setBackgroundColor(Color.rgb(225, 231, 239)) }
        left.addView(devices, LinearLayout.LayoutParams(-1, dp(48)))
        button(left, "刷新已配对设备") { refreshDevices() }
        val titles = listOf("1. 适配器与现有连接", "2. CarPlay 能力发现 / EIR、SDP",
            "3. 配对 / SSP 安全属性", "4. 蓝牙 iAP2 数据通道", "5. iAP2 链路与 MFi", "6. 无线授权与 Wi-Fi 参数")
        titles.forEach { title ->
            val row = label("$title\n待验证", 15f).apply { setPadding(0, dp(5), 0, dp(3)) }
            stages.add(row)
            left.addView(row)
        }
        button(left, "读取步骤 1–4 的接口证据") { runSelected { inspect(it) } }
        val prefs = getSharedPreferences("probe-existing-wifi", MODE_PRIVATE)
        val defaults = ProbeNetworkDefaults.read(this)
        left.addView(label("CarPlay 验证：车机与 iPhone 连接同一 Wi-Fi", 15f))
        hotspotSsid = EditText(this).apply {
            hint="Wi-Fi 名称"; setText(prefs.getString("ssid", defaults.ssid)); setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY); isSingleLine=true
        }
        hotspotPassword = EditText(this).apply {
            hint="Wi-Fi 密码"; setText(prefs.getString("password", defaults.password))
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); isSingleLine=true
        }
        left.addView(hotspotSsid); left.addView(hotspotPassword)
        left.addView(label("先审计服务回调；主动验证会按需使用 DiPlay root 通道补注册",14f))
        button(left, "只读审计服务内部回调（root）") { runTest {
            PioneerCallbackRepair(this,cancelled,::record).audit()
        } }
        button(left, "按需补注册服务串口回调（root）") { runTest {
            PioneerCallbackRepair(this,cancelled,::record).repair()
        } }
        originalProfile=EditText(this).apply {
            hint="现场原 profile 掩码（上次为2）";setText("2");setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY);inputType=android.text.InputType.TYPE_CLASS_NUMBER;isSingleLine=true
        }
        left.addView(originalProfile)
        button(left, "清理目标残留并恢复原 profile（root）") {
            runCatching { selected() to originalProfile.text.toString().toInt() }.onSuccess { (device,mask) ->
                runTest { PioneerSerialProbe(this,pioneer,cancelled,::record).restoreProfile(device,mask) }
            }.onFailure { record("未恢复：${message(it)}") }
        }
        button(left, "完整蓝牙阶段：MFi → CarPlay → Wi-Fi 接管") { runFull(false) }
        button(left, "单设备临时配置 → 完整蓝牙阶段 → 恢复") { runFull(true) }
        button(left, "原生回调只读观察（20秒）") { runSelected { serial(it, false) } }
        button(left, "基础排查：仅验证 iAP2 link") { runSelected { serial(it, true) } }
        button(left, "基础排查：临时配置并验证 link") { runSelected { serial(it, true, true) } }
        button(left, "车机自身热点 → 完整蓝牙交接") { runSelected { fullCarPlay(it,true,CarPlayProbeSettings("","",true)) } }
        button(left, "车机热点：切换5GHz（root）") { runTest { record(DiPlayRoot.fiveGhz(this, ::record) { cancelled.get() }) } }
        button(left, "车机热点：状态（root）") { runTest { record(DiPlayRoot.status(this, ::record) { cancelled.get() }) } }
        button(left, "车机热点：放行专用AP接口（root）") { runTest { record(DiPlayRoot.firewall(this, ::record) { cancelled.get() }) } }
        button(left, "读取音源 / 音频通道清单") { runTest {
            AudioChannelProbe(this, ::record, cancelled).inventory()
        } }
        button(left, "USB 蓝牙模块测试页（OTG · HCI）") {
            startActivity(Intent(this, UsbBtProbeActivity::class.java))
        }
        button(left, "检查步骤 5–6 的前置条件") { runTest {
            stage(4, "先审计/补注册服务内部串口回调，再用 event500 + serialportWriteData 验证真实协议")
            stage(5, "完整验证复用 DiPlay MFi 和无线控制客户端，观察真实 Wi-Fi tunnel 接管")
            record("旧 IOSMgr onBTReceiveData 仅打印日志，已移除 77→65→87 连接测试入口")
        } }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        columns.addView(right, LinearLayout.LayoutParams(0, -1, 0.62f))
        val actions = LinearLayout(this)
        right.addView(actions)
        actions.addView(Button(this).apply { text = "停止测试"; setOnClickListener {
            cancelled.set(true)
            record("请求停止；已受理的本次候选连接由测试线程清理")
        } }, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(Button(this).apply { text = "导出报告"; setOnClickListener { share() } },
            LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(Button(this).apply { text = "清空日志"; setOnClickListener {
            runCatching { report.clear(); output.text = report.read() }
                .onFailure { Toast.makeText(this@ProbeActivity, message(it), Toast.LENGTH_LONG).show() }
        } }, LinearLayout.LayoutParams(0, dp(48), 1f))
        output = label("正在读取设备，日志稍后显示…", 14f).apply {
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        logScroll = ScrollView(this).apply { addView(output) }
        right.addView(logScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val firstDraw = AtomicBoolean(false)
        val drawListener = object : android.view.ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (!firstDraw.compareAndSet(false, true)) return
                val drawnAt = android.os.SystemClock.elapsedRealtime()
                val marker = ProbeTimeline.marker("PROBE_UI_FIRST_DRAW", drawnAt, sessionId, activityId,
                    "source=onDraw desktopAccepted=true")
                root.post {
                    root.viewTreeObserver.removeOnDrawListener(this)
                    if (isDestroyed) return@post
                    report.append(marker)
                    uiFirstDrawn.set(true)
                    scheduleReportRender()
                    val app = applicationContext
                    Thread({ ChannelProbeLog.log(app, marker) }, "probe-first-draw-log")
                        .apply { isDaemon = true; start() }
                }
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.viewTreeObserver.addOnDrawListener(drawListener)
                view.removeOnAttachStateChangeListener(this)
            }
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        setContentView(root)
    }
    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.rgb(228, 236, 248))
    }
    private fun button(parent: LinearLayout, title: String, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = title; isAllCaps = false
            setOnClickListener { action() }; buttons.add(this)
        }, LinearLayout.LayoutParams(-1, dp(50)))
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun selected(): PairedDevice = paired.getOrNull(devices.selectedItemPosition)
        ?: error("请选择已配对设备")
    private fun runSelected(action: (PairedDevice) -> Unit) {
        // 在 UI 线程捕获选择结果，后台线程不读取 Spinner 状态。
        runCatching { selected() }.onSuccess { target -> runTest { action(target) } }
            .onFailure { record("未开始测试：${message(it)}") }
    }
    private fun refreshDevices(onFinished: (() -> Unit)? = null) = runTest(onFinished) {
        // Vendor Binder initialization can block for seconds. Let the desktop-gated UI draw
        // first, while keeping all connection buttons behind the existing busy/ready state.
        if (!adapterAvailable) {
            pioneer.initialize()
            adapterAvailable = true
        }
        check(adapterAvailable) { "这台设备没有可用先锋 SDK；需在先锋车机验证" }
        val found = pioneer.paired()
        runOnUiThread {
            paired = found
            devices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                found.map { it.toString() }.ifEmpty { listOf("没有已配对设备") })
        }
        record("读取已配对设备 ${found.size} 个：${found.joinToString()}")
        record("报告为本 APK 新 UID 的结果；不继承上一 APK 的权限验证结论")
    }
    private fun runTest(onFinished: (() -> Unit)? = null, action: () -> Unit) {
        if (busy) return
        busy = true; cancelled.set(false); flowRunning = true
        buttons.forEach { it.isEnabled = false }; devices.isEnabled = false
        listOf(hotspotSsid,hotspotPassword,originalProfile).forEach { it.isEnabled=false }
        status.text = "测试中 · 结果会自动保存"
        worker.execute {
            try { action() }
            catch (failure: Throwable) { record("TEST_ERROR monoMs=${android.os.SystemClock.elapsedRealtime()} ${message(failure)}"); record("测试未完成：${message(failure)}") }
            finally { runOnUiThread {
                flowRunning = false
                if (!isDestroyed) {
                    busy = false
                    buttons.forEach { it.isEnabled = true }; devices.isEnabled = true
                    listOf(hotspotSsid,hotspotPassword,originalProfile).forEach { it.isEnabled=true }
                    status.text = "本轮结束 · 请查看各步骤证据"
                    onFinished?.invoke()
                }
            } }
        }
    }
    private fun inspect(device: PairedDevice) {
        record("设备=${device.name} address=${device.address} handle=${device.handle}")
        record("fingerprint=${Build.FINGERPRINT}; uid=${Process.myUid()}")
        record("标准 Android Bluetooth enabled=${BluetoothAdapter.getDefaultAdapter()?.isEnabled}")
        for (name in listOf("getState", "isBtValid", "getSppEnableApple", "isSppConnectable")) {
            record("先锋 $name=${pioneer.query(name)}")
        }
        val connection = pioneer.query("getConnectionState", device)
        val profiles = pioneer.query("getProfileSetting", device)
        stage(0, "已读取：device=$connection 配置=$profiles；不推断 iAP2")
        val binder = PioneerBinder(::record)
        check(binder.firmwareKnown()) { "固件不同；已完成 Java 查询，停止原生探测" }
        binder.query(67, device.handle)
        stage(2, "已读取普通配对状态；SSP 模式、密钥类型、加密状态仍未知")
        val supported = binder.output(79, device.handle)
        val connected = binder.output(80, device.handle)
        val setting = binder.output(81, device.handle)
        record("profile 掩码：supported=$supported connected=$connected setting=$setting")
        stage(1, "待验证：profile 掩码不等于 EIR 或 iAP2 SDP 记录")
        for (index in 0..4) binder.query(78, device.handle, index)
        for (index in 0..8) { if (cancelled.get()) break; binder.query(134, index) }
        binder.query(141)
        iosMgrSweep()
        stage(5, "待验证：依赖 iAP2 与 MFi")
        record("SDK 查询接口清单：" + device.native.javaClass.methods.filter {
            it.name.contains("pair", true) || it.name.contains("uuid", true) || it.name.contains("service", true)
        }.joinToString { it.toString() })
    }
    private fun commandTarget(command: Intent): PairedDevice {
        val address = command.getStringExtra("target_address") ?: error("ADB 动作必须提供 target_address，不默认选第一台")
        return pioneer.paired().singleOrNull { PioneerBlueforceNative.sameAddress(it.address, address) }
            ?: error("目标不在当前配对列表中")
    }
    private fun runFull(prepare: Boolean) {
        runCatching {
            val target = selected()
            val settings = CarPlayProbeSettings(hotspotSsid.text.toString(), hotspotPassword.text.toString())
            check(settings.ssid.isNotBlank()) { "请填写车机当前连接的 Wi-Fi 名称" }
            getSharedPreferences("probe-existing-wifi", MODE_PRIVATE).edit().putString("ssid",settings.ssid)
                .putString("password",settings.password).apply()
            runTest { fullCarPlay(target,prepare,settings) }
        }.onFailure { record("未开始测试：${message(it)}") }
    }
    private fun commandSettings(command: Intent): CarPlayProbeSettings {
        if (command.getStringExtra("probe_action") in setOf("blueforce_prepare_carplay_ap", "blueforce_carplay_ap")) {
            return CarPlayProbeSettings("", "", true)
        }
        val prefs=getSharedPreferences("probe-existing-wifi", MODE_PRIVATE)
        val defaults=ProbeNetworkDefaults.read(this)
        return CarPlayProbeSettings(command.getStringExtra("hotspot_ssid") ?: prefs.getString("ssid", defaults.ssid).orEmpty(),
            command.getStringExtra("hotspot_password") ?: prefs.getString("password", defaults.password).orEmpty())
    }
    private fun prepareLocalHotspot(isCancelled: () -> Boolean) {
        check(ProbeHotspotControl.automaticAllowed(this)) { "用户关闭热点或正在操作开关，请先开启" }
        if (!(HotspotArbitrationProbe.lastSequenceReady && HotspotArbitrationProbe.apState(this) == 13) &&
            !HotspotArbitrationProbe.bootSequenceRunning()) {
            record(ChannelProbes.bootHotspot(this, { isCancelled() || Thread.currentThread().isInterrupted }, forConnection = true, log = ::record))
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(360)
        while (HotspotArbitrationProbe.bootSequenceRunning()) {
            check(!isCancelled() && !Thread.currentThread().isInterrupted && System.nanoTime() < deadline) {
                "等待统一热点序列超时或取消"
            }
            Thread.sleep(100)
        }
        // A boot observer may have deferred a STA unit. Only the connection owns takeover.
        if (!HotspotArbitrationProbe.lastSequenceReady || HotspotArbitrationProbe.apState(this) != 13) {
            check(!isCancelled()) { "连接准备已取消" }
            record(ChannelProbes.bootHotspot(this, { isCancelled() }, forConnection = true, log = ::record))
        }
        check(HotspotArbitrationProbe.lastSequenceReady && HotspotArbitrationProbe.apState(this) == 13) {
            "统一热点序列未完成，禁止下发 Wi-Fi 参数"
        }
        ProbeHotspotRetention.networkPrepared(applicationContext)
    }
    private fun fullCarPlay(device: PairedDevice, prepare: Boolean, settings: CarPlayProbeSettings): Boolean {
        stage(4,"完整蓝牙测试：身份识别、MFi、Wi-Fi 配置、CarPlay StartSession")
        if (settings.localHotspot) ProbeHotspotRetention.connectionStarted(applicationContext)
        var completed = false
        val verified = try {
            PioneerCarPlayProbe(this,settings,cancelled,::record).use { probe ->
                probe.prepare(pioneer, if (settings.localHotspot) ::prepareLocalHotspot else null)
                PioneerSerialProbe(this,pioneer,cancelled,::record).run(device,true,prepare,probe::verify)
                probe.workVerified.also { completed = it }
            }
        } finally {
            if (settings.localHotspot) runCatching {
                ProbeHotspotRetention.connectionFinished(applicationContext, retryAllowed = !completed && !cancelled.get())
            }
                .onFailure { record("热点保留状态保存失败：${message(it)}") }
        }
        stage(5,"本轮结束：以 bluetoothWorkVerified 和分阶段证据为准")
        return verified
    }
    private fun serial(device: PairedDevice, active: Boolean, prepare: Boolean = false) {
        stage(3, "Blueforce 原生通道测试：target=${device.address} active=$active prepare=$prepare")
        PioneerSerialProbe(this,pioneer, cancelled, ::record).run(device, active, prepare)
        stage(4, "本轮结束；以 RX、TX 和 iap2Verified 记录为准，不能等同于完整 CarPlay")
    }
    private fun iosMgrSweep() {
        val ios = IosMgrProbe(::record)
        record(ios.availableDescription())
        for (code in listOf(75, 76, 67, 74, 70, 71, 72, 82)) ios.call(code, IosMgrProbe.DEV_BT)
        for (mode in 0..2) ios.call(79, mode)
        stage(3, "已读取 IOSMgr 原生状态；会话有无以 67/74 与 dumpsys IOSMgr 对照为准")
        stage(4, "IOSMgr 接收端仅日志；应使用新版 Blueforce 原始回调验证")
    }
    private fun stage(index: Int, evidence: String) {
        record("步骤 ${index + 1}：$evidence")
        runOnUiThread {
            val title = stages[index].text.toString().substringBefore('\n')
            stages[index].text = "$title\n$evidence"
        }
    }
    private fun record(message: String) {
        report.append(message)
        scheduleReportRender()
    }
    private fun scheduleReportRender() {
        // Saving and protocol work never wait for display. Avoid laying out historical
        // text before the first frame, and coalesce subsequent screen updates only.
        if (!isDestroyed && uiFirstDrawn.get() && renderScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(renderReport, UI_LOG_REFRESH_MILLIS)
        }
    }
    private fun registerEvents() {
        val filter = IntentFilter()
        runCatching {
            val type = Class.forName("jp.pioneer.ceam.bluetooth.BluetoothAdapter")
            for (field in type.fields.filter { it.name.startsWith("ACTION_") && it.type == String::class.java }) {
                (field.get(null) as? String)?.let { filter.addAction(it) }
            }
            if (filter.countActions() > 0) {
                registerReceiver(events, filter); receiverRegistered = true
                record("监听先锋 SDK 已声明的 ${filter.countActions()} 种状态事件；事件本身不证明加密属性")
            }
        }.onFailure { record("事件监听不可用：${message(it)}") }
    }
    private fun share() {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.reports", report.exportSnapshot())
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "导出蓝牙协商报告"))
        }.onFailure { Toast.makeText(this, message(it), Toast.LENGTH_LONG).show() }
    }
    private fun message(failure: Throwable): String {
        val actual = if (failure is InvocationTargetException) failure.targetException else failure
        return "${actual.javaClass.simpleName}: ${actual.message}"
    }
    override fun onDestroy() {
        cancelled.set(true)
        mainHandler.removeCallbacks(renderReport)
        if (receiverRegistered) unregisterReceiver(events)
        worker.shutdown()
        super.onDestroy()
    }
}
