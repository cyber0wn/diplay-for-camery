package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.net.wifi.WifiManager
import com.shilapi.xcertplay.btprobe.PlatformCalls.CERT_APPLE
import com.shilapi.xcertplay.btprobe.PlatformCalls.DEVELOP
import org.json.JSONObject
import java.io.File

/** Phase 0 / Phase 4 通道探测集合；每个探针都防御性执行，失败不中断。 */
object ChannelProbes {
    const val SYSTEM_AP_OBSERVE = "system_ap_observe"
    const val SYSTEM_AP_EARLY = "system_ap_early"
    fun isSystemApStrategy(strategy: String) = strategy == SYSTEM_AP_OBSERVE || strategy == SYSTEM_AP_EARLY
    private val bootStrategies = setOf("baseline", "oem_ap", "oem_ap_direct", SYSTEM_AP_OBSERVE, SYSTEM_AP_EARLY)

    /** This validation APK defaults to the new path once, retaining the previous strategy. */
    @Synchronized fun bootStrategy(context: Context): String {
        val prefs = context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("system_ap_validation_v1_configured", false)) {
            check(prefs.edit().putString("before_system_ap_validation", prefs.getString("boot_strategy", "baseline"))
                .putString("boot_strategy", SYSTEM_AP_OBSERVE)
                .putBoolean("system_ap_validation_v1_configured", true).commit()) { "无法保存系统AP验证模式" }
            HotspotArbitrationProbe.lastSequenceReady = false
        }
        return prefs.getString("boot_strategy", SYSTEM_AP_OBSERVE) ?: SYSTEM_AP_OBSERVE
    }

    @Synchronized fun setBootStrategy(context: Context, strategy: String) {
        require(strategy in bootStrategies)
        bootStrategy(context)
        check(!HotspotArbitrationProbe.bootSequenceRunning() && !ProbeActivity.flowRunning && !ProbeHotspotControl.busy()) { "请先结束当前测试，再切换热点路径" }
        check(context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).edit()
            .putString("boot_strategy", strategy)
            .putBoolean("system_ap_first_5ghz", if(isSystemApStrategy(strategy)) ProbeHotspotControl.directFirstFive(context) else false).commit()) { "无法保存热点策略" }
        HotspotArbitrationProbe.lastSequenceReady = false
    }

    fun previousBootStrategy(context: Context): String = context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
        .getString("before_system_ap_validation", "oem_ap_direct")?.takeIf { it in bootStrategies && !isSystemApStrategy(it) }
        ?: "oem_ap_direct"

    private fun currentBootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    @Synchronized fun recoveryState(context: Context): JSONObject {
        val boot = currentBootId()
        val saved = runCatching { JSONObject(context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getString("system_ap_recovery_state", "{}") ?: "{}") }.getOrDefault(JSONObject())
        val strategy = bootStrategy(context)
        return if (boot != null && saved.optString("bootId") == boot &&
            (saved.optBoolean("uncertain") || saved.optString("strategy", SYSTEM_AP_OBSERVE) == strategy)) saved
        else JSONObject().put("bootId", boot).put("strategy", strategy)
    }

    @Synchronized private fun saveRecoveryState(context: Context, passed: Boolean, unknown: Boolean, reason: String) {
        val state = recoveryState(context)
        if (!state.has("initialValidationPassed")) state.put("initialValidationPassed", passed)
        state.put("validationPassed", passed).put("recoveryRequired", !passed)
            .put("uncertain", unknown || state.optBoolean("uncertain")).put("reason", reason)
            .put("updatedMonoMs", android.os.SystemClock.elapsedRealtime())
        persistRecoveryState(context, state)
    }

    @Synchronized private fun saveRescueResult(context: Context, ready: Boolean) {
        val state = recoveryState(context).put("rescueUsed", true).put("rescueReady", ready)
            .put("validationPassed", false).put("recoveryRequired", true)
        state.put("rescueAttempts", state.optInt("rescueAttempts") + 1)
        persistRecoveryState(context, state)
    }

    private fun persistRecoveryState(context: Context, state: JSONObject) {
        check(context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).edit()
            .putString("system_ap_recovery_state", state.toString()).commit()) { "无法保存系统AP验证/救援结果" }
    }

    private fun sampleSystemAp(context: Context): SystemApReuseProbe.Sample {
        val iface = java.net.NetworkInterface.getByName("bcm1")
        val ipv4 = iface?.takeIf { it.isUp }?.inetAddresses?.let { java.util.Collections.list(it) }
            ?.any { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress } == true
        return SystemApReuseProbe.Sample(HotspotArbitrationProbe.apState(context), ipv4)
    }

    fun hotspotNetworkAvailable(context: Context): Boolean = runCatching {
        sampleSystemAp(context).let { it.apState == 13 && it.interfaceReady }
    }.getOrDefault(false)

    private fun acceptedRootCancellation(context: Context, cancelled: () -> Boolean): () -> Boolean = {
        HotspotSwitchSequence.cancelAcceptedOperation(ProbeHotspotControl.enabled(context),cancelled())
    }

    private fun requireEarlyRescueRadioAvailable(context: Context) {
        if (bootStrategy(context) != SYSTEM_AP_EARLY) return
        // A saved rescue obligation never overrides the current OEM OFF/STA policy.
        val mode = try {
            com.shilapi.xcertplay.pioneer.PioneerRootSession.request(context, "PROBE",
                org.json.JSONObject().put("action", "WIFI_POLICY"), 15_000).getInt("mode")
        } catch (failure: Exception) {
            throw IllegalStateException("EARLY_AP_DEFERRED_POLICY recovery_policy_unavailable_no_takeover", failure)
        }
        check(mode == 2) { "EARLY_AP_DEFERRED_POLICY recovery_requires_AP_mode" }
        val ap = HotspotArbitrationProbe.apState(context)
        if (ap == 13) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        check(wifi.wifiState == WifiManager.WIFI_STATE_DISABLED) {
            "EARLY_AP_DEFERRED_STA_ACTIVE recovery_does_not_take_over"
        }
    }

    /** Called only by the user-control queue, never by the watchdog. */
    internal fun applyUserHotspot(context: Context, enabled: Boolean, log: (String) -> Unit) {
        var acquired=false
        try {
            HotspotSwitchSequence(
                persist = { check(ProbeHotspotControl.enabled(context)==it) },
                quiesce = {
                    val end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(180)
                    if(enabled && !ProbeDesktopGate.readyThisBoot(context)) context.startService(
                        android.content.Intent(context,ProbeDesktopWaitService::class.java).putExtra("observe_only",true))
                    while ((enabled && !ProbeDesktopGate.readyThisBoot(context)) || ProbeActivity.flowRunning || !HotspotArbitrationProbe.tryAcquireBootSequence()) {
                        check(System.nanoTime()<end) { "等待当前连接/热点操作结束超时；用户选择已保存" }
                        Thread.sleep(100)
                    }
                    acquired=true
                    check(!recoveryState(context).optBoolean("uncertain")) { "此前热点操作结果未知，请先只读确认，禁止盲目重放" }
                    check(HotspotArbitrationProbe.awaitApSettled(context,30_000,log)!=null) {
                        "系统热点仍在切换，暂不叠加用户开关；选择已保存，可稍后重试"
                    }
                },
                policy = { on ->
                    com.shilapi.xcertplay.pioneer.PioneerRootSession.request(context,"PROBE",
                        JSONObject().put("action","WIFI_POLICY").put("arg",if(on) "2" else "0"),15_000)
                    log("HOTSPOT_USER_POLICY mode=${if(on) 2 else 0}")
                },
                start = {
                    saveRecoveryState(context,false,false,"manual_user_enable")
                    DiPlayRoot.withRescue {
                        if(HotspotArbitrationProbe.apState(context)==13 && !hotspotNetworkAvailable(context))
                            log(DiPlayRoot.stop(context,log))
                        log(legacyHotspot(context,previousBootStrategy(context),{ false },log))
                    }
                    check(HotspotArbitrationProbe.lastSequenceReady && hotspotNetworkAvailable(context)) { "热点尚未就绪，保留后续恢复机会" }
                    saveRescueResult(context,true)
                },
                stop = {
                    DiPlayRoot.withRescue { log(DiPlayRoot.stop(context,log)) }
                    HotspotArbitrationProbe.lastSequenceReady=false
                    check(HotspotArbitrationProbe.apState(context)==11) { "关闭请求已保存，但系统热点尚未确认关闭" }
                },
                unknown = { it is com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown },
                rememberUnknown = { saveRecoveryState(context,false,true,"manual_switch_completion_unknown") },
            ).run(enabled)
        } finally { if(acquired) HotspotArbitrationProbe.releaseBootSequence() }
    }

    fun environment(context: Context, log: (String) -> Unit): String {
        return buildString {
            appendLine("== 环境信息 ==")
            appendLine("android=${android.os.Build.VERSION.RELEASE} api=${android.os.Build.VERSION.SDK_INT}")
            appendLine("product=${android.os.Build.PRODUCT} device=${android.os.Build.DEVICE} board=${android.os.Build.BOARD}")
            appendLine("fingerprint=${android.os.Build.FINGERPRINT}")
            appendLine("appVersion=${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"}")
            appendLine("logFile=${ChannelProbeLog.logFile(context).absolutePath}")
        }
    }

    fun sppCurrent(log: (String) -> Unit): String {
        val result = runCatching { PlatformCalls.getSppEnableApple() }
        return result.fold(
            onSuccess = { "SPP Apple 当前值 = $it" },
            onFailure = { "SPP Apple 读取失败: ${describe(it)}" },
        )
    }

    fun debugLevelCurrent(log: (String) -> Unit): String {
        val result = runCatching { PlatformCalls.getDebugModeLevel() }
        return result.fold(
            onSuccess = { "调试级别当前值 = $it (${levelName(it)})" },
            onFailure = { "调试级别读取失败: ${describe(it)}" },
        )
    }

    /** 核心实验：设置 CERT_APPLE(4)，复读 SPP 与级别，然后恢复原级别。 */
    fun setAppleCertAndRecheck(log: (String) -> Unit): String {
        return buildString {
            val before = runCatching { PlatformCalls.getDebugModeLevel() }.getOrNull()
            appendLine("设置前级别 = ${before ?: "?"} (${before?.let(::levelName) ?: "?"})")
            val sppBefore = runCatching { PlatformCalls.getSppEnableApple() }.getOrNull()
            appendLine("设置前 SPP Apple = $sppBefore")
            runCatching { PlatformCalls.setDebugModeLevel(CERT_APPLE) }
                .fold(
                    onSuccess = { appendLine("setDebugModeLevel($CERT_APPLE) -> 成功") },
                    onFailure = { appendLine("setDebugModeLevel($CERT_APPLE) -> 失败: ${describe(it)}") },
                )
            Thread.sleep(1200)
            val after = runCatching { PlatformCalls.getDebugModeLevel() }.getOrNull()
            appendLine("设置后级别 = ${after ?: "?"}")
            val sppAfter = runCatching { PlatformCalls.getSppEnableApple() }.getOrNull()
            appendLine("设置后 SPP Apple = $sppAfter")
            if (sppBefore == null || sppAfter == null || sppBefore == sppAfter) {
                appendLine("结论: 调试级别未改变 SPP Apple 状态（before=$sppBefore after=$sppAfter）")
            } else {
                appendLine("结论: 调试级别影响 SPP Apple: $sppBefore -> $sppAfter")
            }
            val restore = before ?: DEVELOP
            runCatching { PlatformCalls.setDebugModeLevel(restore) }
                .fold(
                    onSuccess = { appendLine("恢复级别 $restore -> 成功") },
                    onFailure = { appendLine("恢复级别 $restore -> 失败: ${describe(it)}") },
                )
        }
    }

    /** iAP2 认证芯片 / 链路状态（经平台 IPODController）。 */
    fun ipodAuthState(log: (String) -> Unit): String {
        return buildString {
            appendLine("== iAP2 链路（IPODController） ==")
            val controller = runCatching { PlatformCalls.ipodController() }.getOrNull()
            if (controller == null) {
                appendLine("IPODController.getInstance() 不可用（可能无 iPod/iAP2 通道）")
                return@buildString
            }
            runCatching { PlatformCalls.authInfoReadResult() }.fold(
                onSuccess = { appendLine("认证芯片信息读取(I2C) = $it (${authReadName(it)})") },
                onFailure = { appendLine("认证芯片信息读取失败: ${describe(it)}") },
            )
            runCatching { PlatformCalls.ipodAuthStatus() }.fold(
                onSuccess = { appendLine("iAP2 认证状态 = $it (${authStatusName(it)})") },
                onFailure = { appendLine("iAP2 认证状态读取失败: ${describe(it)}") },
            )
            runCatching { PlatformCalls.deviceProtocolVersion() }.fold(
                onSuccess = { appendLine("设备协议版本 = $it") },
                onFailure = { appendLine("设备协议版本读取失败: ${describe(it)}") },
            )
        }
    }

    fun blueforceReachability(log: (String) -> Unit): String {
        val result = runCatching { PlatformCalls.blueforceDefault() }
        return result.fold(
            onSuccess = { "BlueforceService.getDefault() 可达（实例存在）" },
            onFailure = { "BlueforceService 不可达: ${describe(it)}" },
        )
    }

    /** 车载热点信息：SSID/密码（供 Mac 加入热点走 8721 通道）+ 当前 AP 状态。 */
    fun hotspotInfo(context: Context, log: (String) -> Unit): String {
        return buildString {
            appendLine("== 车载热点 ==")
            val jsonFile = File(context.filesDir, "pioneer-wireless-hotspot.json")
            if (jsonFile.isFile) {
                runCatching {
                    val json = JSONObject(jsonFile.readText())
                    val ssid = json.optString("ssid").ifBlank { json.optString("SSID") }
                    val pass = json.optString("passphrase").ifBlank { json.optString("preSharedKey") }
                    appendLine("SSID=$ssid")
                    appendLine("passphrase=$pass")
                    appendLine("其他字段=${json.keys().asSequence().filter { it !in setOf("ssid", "passphrase", "SSID", "preSharedKey") }.joinToString()}")
                }.onFailure { appendLine("热点 json 解析失败: ${describe(it)}") }
            } else {
                appendLine("无 pioneer-wireless-hotspot.json（DiPlay 尚未成功创建过热点）")
            }
            runCatching {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val method = wifi.javaClass.getMethod("getWifiApState")
                val state = method.invoke(wifi) as Int
                appendLine("getWifiApState=$state (${apStateName(state)})")
            }.onFailure { appendLine("AP 状态读取失败: ${describe(it)}") }
        }
    }

    fun bluetoothAdapterInfo(log: (String) -> Unit): String {
        return buildString {
            appendLine("== 平台蓝牙适配器 ==")
            val adapter = runCatching { PlatformCalls.bluetoothAdapter() }.getOrNull()
            if (adapter == null) {
                appendLine("BluetoothAdapter.getDefaultAdapter() 返回 null")
                return@buildString
            }
            runCatching { PlatformCalls.adapterName() }.fold(
                onSuccess = { appendLine("适配器名称 = $it") },
                onFailure = { appendLine("适配器名称读取失败: ${describe(it)}") },
            )
            runCatching { PlatformCalls.getSppEnableApple() }.fold(
                onSuccess = { appendLine("SPP Apple = $it") },
                onFailure = { appendLine("SPP Apple 读取失败: ${describe(it)}") },
            )
        }
    }

    /** Phase 4 前置：盘点系统服务，找出 CarPlay 场景/模式相关服务。 */
    fun systemServicesInventory(log: (String) -> Unit): String {
        return buildString {
            appendLine("== 系统服务清单（pioneer/ceam/iap/ios/car 相关） ==")
            val sm = Class.forName("android.os.ServiceManager")
            val services = runCatching {
                val method = sm.getMethod("listServices")
                @Suppress("UNCHECKED_CAST")
                (method.invoke(null) as Array<String>).toList()
            }.getOrElse {
                appendLine("listServices 不可用: ${describe(it)}")
                return@buildString
            }
            val getService = sm.getMethod("getService", String::class.java)
            val interesting = services.filter { name ->
                val lower = name.lowercase()
                listOf("pioneer", "ceam", "iap", "ios", "car", "smartphone", "blueforce", "wifi", "mfi").any { it in lower }
            }
            appendLine("服务总数=${services.size} 相关=${interesting.size}")
            for (name in interesting.sorted()) {
                val reachable = runCatching { getService.invoke(null, name) != null }
                    .fold(onSuccess = { "$it" }, onFailure = { "读取失败" })
                appendLine("  $name (binder=$reachable)")
            }
        }
    }

    /** 开机自动设置开关（持久化到 prefs；BootChannelReceiver 读取）。 */
    fun autoSppAtBoot(context: Context): Boolean =
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getBoolean("auto_spp_at_boot", false)

    fun setAutoSppAtBoot(context: Context, enabled: Boolean) {
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .edit().putBoolean("auto_spp_at_boot", enabled).apply()
    }

    fun autoAdbTcpAtBoot(context: Context): Boolean =
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getBoolean("auto_adb_tcp_at_boot", true)

    fun setAutoAdbTcpAtBoot(context: Context, enabled: Boolean) {
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .edit().putBoolean("auto_adb_tcp_at_boot", enabled).apply()
    }

    fun autoHotspotAtBoot(context: Context): Boolean =
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getBoolean("auto_hotspot_at_boot", true)

    fun setAutoHotspotAtBoot(context: Context, enabled: Boolean) {
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .edit().putBoolean("auto_hotspot_at_boot", enabled).apply()
    }

    /** 开机自动启用网络 ADB（root）：setprop + 重启 adbd；输出含 RESULT 供轮询。 */
    fun bootEnableAdbTcp(context: Context, log: (String) -> Unit): String {
        if (!RootCommand(context, log).available()) return "root 通路不可用，网络 ADB 未设置"
        return runCatching {
            RootCommand(context, log).runShell(
                "setprop service.adb.tcp.port 5555; stop adbd; start adbd; sleep 1; getprop service.adb.tcp.port; echo RESULT: adb-tcp-ready",
                30_000,
            )
        }.getOrElse { "网络 ADB 设置失败: ${it.message}" }
    }

    /**
     * system_ap_observe: observe system AP + IPv4 for at most 90s, verify OEM mode 2,
     * then apply the existing post-configuration. On failure, persist the failed experiment
     * before invoking the original bounded legacy rescue; watchdog may retry failed rescue.
     * Legacy strategies retain the previous startup/retry behavior below:
     * 1) 每次动作前等待状态机落定（DISABLING/ENABLING 中间态不盲发 START）；
     * 2) START（含 FAILED(14) 的 STOP→START 恢复）→ 状态判定 → 5GHz → 放行；
     * 3) 失败退避 15s/30s/60s 重试，最多 4 次；
     * 4) 全程由 BootChannelReceiver 的 AP 事件监听取证系统侧动作（广播制协调，非文件锁）。
     * 进程级单飞：同一时刻只允许一个热点启动序列（防双 BOOT_COMPLETED / Activity 并发）。
     */
    fun bootHotspot(context: Context, isCancelled: () -> Boolean = { false }, forConnection: Boolean = false, log: (String) -> Unit): String {
        val requestedCancellation=isCancelled
        val isCancelled = { requestedCancellation() || !ProbeHotspotControl.enabled(context) }
        check(!ProbeHotspotControl.busy()) { "用户热点开关正在处理" }
        val selectedStrategy = bootStrategy(context)
        fun checkActive() = check(ProbeHotspotControl.enabled(context) && !isCancelled() && !Thread.currentThread().isInterrupted) { "热点准备已取消或被用户关闭" }
        checkActive()
        check(ProbeDesktopGate.readyThisBoot(context)) { "桌面尚未验证，不开始热点准备" }
        log("AP_PREPARE_ENTER monoMs=${android.os.SystemClock.elapsedRealtime()} strategy=$selectedStrategy")
        if (HotspotArbitrationProbe.lastSequenceReady && hotspotNetworkAvailable(context)) {
            return "本进程热点、频段及防火墙序列已完成，跳过重复开机触发"
        }
        if (!HotspotArbitrationProbe.tryAcquireBootSequence()) {
            return "热点启动序列已在执行（重复触发或并发流程），跳过本轮"
        }
        try {
            if (forConnection && HotspotArbitrationProbe.apState(context) !in setOf(12, 13)) {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                if (wifi.wifiState != WifiManager.WIFI_STATE_DISABLED)
                    prepareConnectionApMode(context, isCancelled, log)
            }
            if (isSystemApStrategy(selectedStrategy)) {
                log("BOOT_STRATEGY strategy=$selectedStrategy monoMs=${android.os.SystemClock.elapsedRealtime()}")
                val app = context.applicationContext
                // Warm only the existing shared service, independently of AP observation.
                Thread({ runCatching { com.shilapi.xcertplay.pioneer.PioneerRootSession.start(app) } },
                    "probe-system-ap-root-warm").apply { isDaemon = true; start() }
                if (recoveryState(app).optBoolean("validationPassed") && !hotspotNetworkAvailable(app)) {
                    saveRecoveryState(app, false, false, "previous_system_ap_lost")
                    log("SYSTEM_AP_VALIDATION_RESULT pass=false reason=previous_system_ap_lost")
                }
                val state = recoveryState(app)
                check(!state.optBoolean("uncertain")) { "热点IPC结果未知，需只读确认完成状态后再恢复，禁止盲目重放" }
                var earlyReceipt = ""
                var earlyFrequencyConfirmed = false
                var configUnavailableFollow = false
                fun observeSystemAp(gateReceipt: String): String {
                    val receiverGeneration = HotspotArbitrationProbe.receiverPreparationSnapshot().generation
                    var routeAndFirewallReady = false
                    return SystemApReuseProbe(
                        sample = { sampleSystemAp(app) },
                        readMode = {
                            try {
                                com.shilapi.xcertplay.pioneer.PioneerRootSession.request(app, "PROBE",
                                    org.json.JSONObject().put("action", "WIFI_POLICY"), 15_000) { !isCancelled() }
                                    .getInt("mode")
                            } catch (unknown: com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown) {
                                throw HotspotReadOnlyFailure("WIFI_POLICY(read)", unknown)
                            }
                        },
                        firewall = {
                            val receipt = DiPlayRoot.firewall(app, log, acceptedRootCancellation(app,isCancelled))
                            // FIREWALL completes ensureApRoute before allowing local traffic.
                            routeAndFirewallReady = true
                            receipt
                        },
                        readOnlyPostcheck = {
                            val begin = android.os.SystemClock.elapsedRealtime()
                            log("AP_READONLY_POSTCHECK_BEGIN monoMs=$begin")
                            if (ProbeHotspotControl.directFirstFive(app)) {
                                val radio = ProbeApChannelAudit.read(app, isCancelled, log)
                                earlyFrequencyConfirmed = FirstFiveGhzEvidence.confirmed(gateReceipt, radio?.frequencyMhz)
                                log("DIRECT_5GHZ_RESULT pass=$earlyFrequencyConfirmed beforePostSwitch=true channel=${radio?.channel ?: 0} independentVerification=nl80211 frequencyMHz=${radio?.frequencyMhz ?: 0}")
                                checkActive()
                                val current = sampleSystemAp(app)
                                checkActive()
                                if (earlyFrequencyConfirmed && current.apState == 13 && current.interfaceReady &&
                                    HotspotArbitrationProbe.allowReceiverPreparation(receiverGeneration)) {
                                    log("RECEIVER_PASSIVE_PREP_ALLOWED monoMs=${android.os.SystemClock.elapsedRealtime()} radioMutationRequired=false")
                                }
                            }
                            log("AP_READONLY_POSTCHECK_END monoMs=${android.os.SystemClock.elapsedRealtime()}")
                        },
                        fiveGhz = {
                            if (routeAndFirewallReady && earlyFrequencyConfirmed) {
                                log("SYSTEM_AP_POSTCONFIG operation=FIVE_GHZ skipped=true reason=gate_APPLIED_and_independent_nl80211_5GHz routeAndFirewallReady=true")
                                "FIVE_GHZ skipped: gate APPLIED and independent nl80211 verification confirmed 5GHz"
                            } else {
                                HotspotArbitrationProbe.revokeReceiverPreparation()
                                log("SYSTEM_AP_POSTCONFIG operation=FIVE_GHZ skipped=false reason=direct_evidence_not_confirmed")
                                DiPlayRoot.fiveGhz(app, log, acceptedRootCancellation(app,isCancelled))
                            }
                        },
                        cancelled = isCancelled, log = log, systemOwned = selectedStrategy == SYSTEM_AP_OBSERVE || configUnavailableFollow,
                    ).run()
                }
                val observe: () -> String = {
                    var gateReceipt = ""
                    if (selectedStrategy == SYSTEM_AP_EARLY || forConnection) {
                        var replayBegin: Long? = null
                        var returned = false
                        // Emit the captured boundaries after the call so report IO cannot
                        // inflate the measured request interval before dispatch.
                        val begin = android.os.SystemClock.elapsedRealtime()
                        try {
                            try {
                                gateReceipt = DiPlayRoot.earlyAp(app, ProbeHotspotControl.directFirstFive(app), { message ->
                                    if (replayBegin == null) {
                                        replayBegin = android.os.SystemClock.elapsedRealtime()
                                        log("EARLY_AP_REQUEST_REPLAY_BEGIN capturedMonoMs=$replayBegin rootPhaseMonoMs=embedded")
                                    }
                                    log(message)
                                }, acceptedRootCancellation(app,isCancelled))
                                returned = true
                            } finally {
                                val end = android.os.SystemClock.elapsedRealtime()
                                log("EARLY_AP_REQUEST_BEGIN capturedMonoMs=$begin emission=after_request")
                                log("EARLY_AP_REQUEST_END capturedMonoMs=$end beginMonoMs=$begin elapsedMs=${end-begin} returned=$returned replayBeginMonoMs=${replayBegin ?: -1} includesLogReplay=true")
                            }
                            earlyReceipt = gateReceipt
                            log("EARLY_AP_REQUEST_FINISHED directApplied=${FirstFiveGhzEvidence.applied(gateReceipt)}")
                        } catch (unknown: com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown) {
                            throw unknown
                        } catch (failure: IllegalStateException) {
                            val preStartRejection = failure.message.orEmpty().let {
                                !it.contains("EARLY_AP_COMPLETION_UNKNOWN") &&
                                    (it.contains("EARLY_AP_DEFERRED_POLICY") || it.contains("EARLY_AP_DEFERRED_STA_ACTIVE"))
                            }
                            if (forConnection && preStartRejection) {
                                // The helper explicitly rejected BEFORE START. Never retry an unknown RPC.
                                prepareConnectionApMode(app, isCancelled, log)
                                gateReceipt = DiPlayRoot.earlyAp(app, ProbeHotspotControl.directFirstFive(app), log,
                                    acceptedRootCancellation(app, isCancelled))
                                earlyReceipt = gateReceipt
                                log("AP_MODE_TAKEOVER early_request_completed=true after_prestart_rejection=true")
                            } else {
                                // Only this pre-mutation marker permits following.
                                if (!failure.message.orEmpty().contains("EARLY_AP_CONFIG_UNAVAILABLE configLoadCalls=0 frameworkStartCalls=0")) throw failure
                                checkActive()
                                configUnavailableFollow = true
                                log("EARLY_AP_CONFIG_FOLLOW reason=OEM_values_unavailable configLoadCalls=0 frameworkStartCalls=0 legacyRescueAllowed=false")
                            }
                        }
                    } else if (ProbeHotspotControl.directFirstFive(app)) {
                        gateReceipt = DiPlayRoot.observeFirstFiveGhz(app,log,acceptedRootCancellation(app,isCancelled))
                        log("DIRECT_5GHZ_GATE_FINISHED applied=${FirstFiveGhzEvidence.applied(gateReceipt)}")
                    }
                    observeSystemAp(gateReceipt)
                }
                // A pre-load config miss follows only the system AP. If observation or
                // postconfiguration fails, propagate it without entering legacy rescue.
                val observed = if (state.optBoolean("recoveryRequired")) null else try {
                    Result.success(observe())
                } catch (failure: Exception) {
                    if (configUnavailableFollow) {
                        if (failure is com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown) {
                            saveRecoveryState(app, false, true, failure.javaClass.simpleName)
                        }
                        log("EARLY_AP_CONFIG_FOLLOW_FAILED legacyRescueAllowed=false reason=${failure.javaClass.simpleName}")
                        throw failure
                    }
                    Result.failure<String>(failure)
                }
                val result = SystemApRecovery(
                    observe = { checkNotNull(observed).getOrThrow() },
                    rescue = {
                        HotspotArbitrationProbe.revokeReceiverPreparation()
                        DiPlayRoot.withRescue {
                            requireEarlyRescueRadioAvailable(app)
                            if (HotspotArbitrationProbe.apState(app) == 13 && !hotspotNetworkAvailable(app)) {
                                log("HOTSPOT_RESCUE_RESET reason=enabled_without_interface_address")
                                DiPlayRoot.stop(app, log, acceptedRootCancellation(app,isCancelled))
                            }
                            val text = legacyHotspot(app, previousBootStrategy(app), isCancelled, log)
                            SystemApRecovery.Result(text, HotspotArbitrationProbe.lastSequenceReady)
                        }
                    },
                    saveFailure = { failure, unknown -> saveRecoveryState(app, false, unknown, failure.javaClass.simpleName) },
                    saveSuccess = {
                        saveRecoveryState(app, true, false, "network_ready")
                        if (selectedStrategy == SYSTEM_AP_EARLY) {
                            val starts = earlyReceipt.lineSequence().count { it.contains("EARLY_AP phase=start_requested ") }
                            val armed = earlyReceipt.contains("EARLY_AP phase=gate_armed ")
                            val direct = ProbeHotspotControl.directFirstFive(app)
                            val passed = starts == 1 && (!direct || (armed && earlyFrequencyConfirmed))
                            val evidence = JSONObject().put("passed", passed).put("startRequests", starts)
                                .put("gateArmed", armed).put("directFiveGhz", direct)
                                .put("directFrequencyConfirmed", earlyFrequencyConfirmed)
                                .put("reason", if (passed) "cold_request_ready" else "reuse_follow_or_missing_direct_evidence")
                            persistRecoveryState(app, recoveryState(app).put("networkReady", true)
                                .put("validationMeaning", "network_readiness").put("earlyExperiment", evidence))
                            log("EARLY_AP_EXPERIMENT_RESULT pass=$passed startRequests=$starts gateArmed=$armed directFiveGhz=$direct frequencyConfirmed=$earlyFrequencyConfirmed networkReady=true")
                        }
                    },
                    saveRescue = { ready -> saveRescueResult(app, ready) },
                    cancelled = isCancelled,
                    uncertain = { it is com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown },
                    log = log,
                    deferred = { selectedStrategy == SYSTEM_AP_EARLY && it !is com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown &&
                        (it.message.orEmpty().contains("EARLY_AP_DEFERRED_STA_ACTIVE") ||
                            it.message.orEmpty().contains("EARLY_AP_DEFERRED_POLICY") ||
                            it.message.orEmpty().contains("SYSTEM_AP_MODE_MISMATCH")) },
                ).run(recoveryPending = state.optBoolean("recoveryRequired"))
                checkActive()
                HotspotArbitrationProbe.lastSequenceReady = result.ready
                return result.text
            }
            return legacyHotspot(context, selectedStrategy, isCancelled, log)
        } finally {
            HotspotArbitrationProbe.releaseBootSequence()
        }
    }

    /** Explicit connection demand may take STA over; boot/watchdog observers must not. */
    private fun prepareConnectionApMode(context: Context, cancelled: () -> Boolean, log: (String) -> Unit) {
        fun current() = check(!cancelled() && ProbeHotspotControl.enabled(context) &&
            !Thread.currentThread().isInterrupted) { "连接热点模式准备已取消" }
        current()
        check(!recoveryState(context).optBoolean("uncertain")) { "此前热点结果未知，禁止模式切换" }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ap = HotspotArbitrationProbe.apState(context)
        if (ap in setOf(12, 13)) return
        check(ap in setOf(11, 14)) { "AP 正在关闭，稍后再连接" }
        log("AP_MODE_TAKEOVER monoMs=${android.os.SystemClock.elapsedRealtime()} begin=true")
        fun mutate(action: String, arg: String? = null) {
            current()
            // Durable before submission. Death, cancellation or UNKNOWN keeps the obligation.
            saveRecoveryState(context, false, true, "connection_mode_pending_$action")
            val payload = JSONObject().put("action", action)
            if (arg != null) payload.put("arg", arg)
            com.shilapi.xcertplay.pioneer.PioneerRootSession.request(context, "PROBE", payload, 15_000)
            // Clear only this acknowledged call's pending bit. Generic recovery deliberately
            // keeps UNKNOWN sticky, so saveRecoveryState(false) cannot perform this transition.
            persistRecoveryState(context, recoveryState(context).put("uncertain", false)
                .put("reason", "connection_mode_confirmed_$action"))
        }
        if (wifi.wifiState != WifiManager.WIFI_STATE_DISABLED) {
            mutate("WIFI_STA_OFF")
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
            while (wifi.wifiState != WifiManager.WIFI_STATE_DISABLED) {
                current()
                check(System.nanoTime() < end) { "等待 STA 关闭超时" }
                Thread.sleep(50)
            }
        }
        mutate("WIFI_POLICY", "2")
        ProbeHotspotRetention.modePrepared(context)
        // This is normal preparation, not an instruction to skip early START and enter rescue.
        val ready = recoveryState(context).put("uncertain", false).put("recoveryRequired", false)
            .put("validationPassed", false).put("reason", "connection_AP_mode_ready")
        persistRecoveryState(context, ready)
        log("AP_MODE_TAKEOVER monoMs=${android.os.SystemClock.elapsedRealtime()} ready=true mode=2 sta=disabled")
    }

    private fun legacyHotspot(context: Context, strategy: String, isCancelled: () -> Boolean,
                              log: (String) -> Unit): String {
        fun checkActive() = check(ProbeHotspotControl.enabled(context) && !isCancelled() && !Thread.currentThread().isInterrupted) { "热点准备已取消或被用户关闭" }
        fun failureText(action: String, failure: Throwable): String {
            if (failure is com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown) throw failure
            checkActive()
            return "$action 失败: ${failure.message}"
        }
        return buildString {
            var up = false
            val retryDelaysMs = intArrayOf(15_000, 30_000, 60_000)
            // 开机早期系统自己也会尝试起 AP（实测 11→12→14 失败序列）：先等系统尝试落定
            // （静默期），避免两个 startTethering 并发竞争导致失败。
            log("BOOT_STRATEGY strategy=$strategy monoMs=${android.os.SystemClock.elapsedRealtime()}")
            if (strategy != "baseline") {
                val root = try {
                    com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
                        context, "PING", org.json.JSONObject(), 60_000,
                    ) { !isCancelled() && !Thread.currentThread().isInterrupted }
                } catch (unknown: com.shilapi.xcertplay.pioneer.PioneerRootIpc.CompletionUnknown) {
                    throw HotspotReadOnlyFailure("PING", unknown)
                }
                log("ROOT_READY pid=${root.optInt("pid")} monoMs=${android.os.SystemClock.elapsedRealtime()}")
            } else {
                appendLine("等待系统 AP 尝试落定（静默期，最长 60s）")
                appendLine(if (HotspotArbitrationProbe.awaitApQuiet(context, 60_000, 3) { appendLine(it) })
                    "静默期达成，开始热点序列" else "静默期未达成，直接开始热点序列")
            }
            for (attempt in 1..4) {
                checkActive()
                appendLine("热点尝试 $attempt/4 前置取证: ${HotspotArbitrationProbe.wifiMoment(context)}")
                val settled = HotspotArbitrationProbe.awaitApSettled(context, 30_000) { appendLine(it) }
                if (settled == null) {
                    appendLine("AP 状态机 30s 未落定，跳过本轮")
                    continue
                }
                if (settled == 13) {
                    up = true
                    break
                }
                requireEarlyRescueRadioAvailable(context)
                appendLine(runCatching {
                    if (strategy == "oem_ap_direct") DiPlayRoot.startApOnly(context, log, acceptedRootCancellation(context,isCancelled))
                    else DiPlayRoot.start(context, log, acceptedRootCancellation(context,isCancelled))
                }
                    .getOrElse { failureText("START", it) })
                checkActive()
                val state = HotspotArbitrationProbe.apState(context)
                if (state == 13) {
                    up = true
                    break
                }
                appendLine("AP 未就绪（状态=${HotspotArbitrationProbe.apStateName(state)}）")
                if (attempt < 4) {
                    appendLine("等待 ${retryDelaysMs[attempt - 1] / 1000} 秒后重试")
                    Thread.sleep(retryDelaysMs[attempt - 1].toLong())
                }
            }
            if (up) {
                checkActive()
                val firewall = runCatching { DiPlayRoot.firewall(context, log, acceptedRootCancellation(context,isCancelled)) }
                appendLine(firewall.getOrElse { failureText("FIREWALL", it) })
                checkActive()
                val radio = runCatching { DiPlayRoot.fiveGhz(context, log, acceptedRootCancellation(context,isCancelled)) }
                appendLine(radio.getOrElse { failureText("FIVE_GHZ", it) })
                checkActive()
                HotspotArbitrationProbe.lastSequenceReady = firewall.isSuccess && radio.isSuccess &&
                    HotspotArbitrationProbe.apState(context) == 13
            } else {
                appendLine("热点 4 次仍未就绪，放弃（由 DiPlay 自身或用户侧恢复）")
            }
        }
    }

    /**
     * 等待平台服务就绪：以 getSppEnableApple 调用成功（蓝牙适配器可达）为判据，
     * 避免开机早期在系统 Blueforce 栈就绪前"提早介入"系统蓝牙组件库。
     * 就绪返回 true；超时返回 false（可远程 trigger 补救）。
     */
    fun awaitPlatformReady(context: Context, timeoutMs: Long, log: (String) -> Unit): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            val ok = runCatching { PlatformCalls.getSppEnableApple(); true }.getOrDefault(false)
            val now = "可达=$ok"
            if (now != last) {
                log("平台就绪检查：$now")
                last = now
            }
            if (ok) return true
            Thread.sleep(3000)
        }
        log("平台服务 ${timeoutMs / 1000}s 未就绪，放弃自动拉起连接")
        return false
    }

    /** ADB On USB 开关：官方路径失败时自动走 root 兜底（AdbRootHelper）。 */
    fun adbToggle(context: Context, on: Boolean, log: (String) -> Unit): String = buildString {
        appendLine("== ADB On USB -> ${if (on) "ON" else "OFF"} ==")
        val before = PlatformCalls.dataManagerGetAdb()
        appendLine("DataManager 当前值 = ${before ?: "读取失败/不可用"}")
        var officialOk = true
        runCatching { PlatformCalls.dataManagerSetAdb(on) }
            .fold(
                onSuccess = { appendLine("DataManager.SetDataInfo -> 成功") },
                onFailure = { officialOk = false; appendLine("DataManager.SetDataInfo -> 失败: ${describe(it)}") },
            )
        runCatching { PlatformCalls.setADBonUSB(on) }
            .fold(
                onSuccess = { appendLine("DebugModeServiceProxy.setADBonUSB -> 成功（即时生效）") },
                onFailure = { officialOk = false; appendLine("DebugModeServiceProxy.setADBonUSB -> 失败: ${describe(it)}") },
            )
        if (!officialOk) {
            appendLine("官方路径未全部成功，走 root 兜底（AdbRootHelper）…")
            if (RootCommand(context, log).available()) {
                val result = runCatching {
                    RootCommand(context, log).runHelper(
                        "com.shilapi.xcertplay.btprobe.AdbRootHelper",
                        listOf(if (on) "on" else "off", context.packageName),
                        60_000,
                    )
                }.getOrElse { "root 兜底失败: ${describe(it)}" }
                appendLine(result)
            } else {
                appendLine("root 通路不可用（pioneer.pfilesdoperator 不存在），无法兜底")
            }
        }
        Thread.sleep(800)
        val after = PlatformCalls.dataManagerGetAdb()
        appendLine("设置后 DataManager 值 = ${after ?: "读取失败"}")
        appendLine("提示：USB 枚举生效可能需要数秒；Mac 端 adb devices 确认。")
    }

    /** 实机 ADB 状态：优先应用内读 sys.usb.state，读不到走 root status。返回 (文案, 是否开启?)。 */
    fun adbState(context: Context): Pair<String, Boolean?> {
        val usb = runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, "sys.usb.state") as String
        }.getOrNull()
        if (!usb.isNullOrBlank() && usb != "unreadable") {
            val on = "adb" in usb.split(',')
            return "ADB 当前=${if (on) "开" else "关"}（sys.usb.state=$usb）" to on
        }
        val rootRead = runCatching {
            RootCommand(context) {}.runHelper(
                "com.shilapi.xcertplay.btprobe.AdbRootHelper",
                listOf("status", context.packageName),
                15_000,
            )
        }.getOrNull()
        val resultLine = rootRead?.lineSequence()?.firstOrNull { it.startsWith("RESULT:") }
        if (resultLine != null) {
            val persisted = resultLine.substringAfter("persistedAdb=", "").trim()
            return when (persisted) {
                "true", "1" -> "ADB 当前=开（root 读持久值）" to true
                "false", "0" -> "ADB 当前=关（root 读持久值）" to false
                else -> "ADB 当前=未知（root 读回：$resultLine）" to null
            }
        }
        return "ADB 当前=未知（root 通路不可用）" to null
    }

    fun adbToggleTarget(context: Context): Boolean = adbState(context).second != true

    /** 2026-11-11 实车验证结论（零重启无线场景），供后续 DiPlay 重构参考。 */
    fun testConclusions(): String = buildString {
        appendLine("== 无线交接验证结论（2026-11-11 实车） ==")
        appendLine("1. 完整链路（系统蓝牙通道+车机热点+软件MFi）4 轮全指标 PASS；")
        appendLine("   第 1 轮失败根因：热点只有 tethering，CARNET_OUT -j DROP 丢数据面。")
        appendLine("2. 正确热点顺序：START(tethering) → FIVE_GHZ(5785) → FIREWALL(放行 bcm1 CARNET_IN/OUT ACCEPT)。")
        appendLine("3. 蓝牙走系统 Blueforce index0 通道：识别+MFi AA05+订阅+0x5703+StartSession 全通；")
        appendLine("   系统 Apple SPP 开关实测为开（getSppEnableApple=true）。")
        appendLine("4. MFi 为 DiPlay 同款软件实现（offline-mfi 资产），车机 I2C 认证芯片未参与。")
        appendLine("5. 双配对设备场景（非 prepare 路径）通过；prepare 模式限单设备是安全策略。")
        appendLine("6. 速度：完整交接最好 13.5s / 典型 14-18s / 最差 20.4s；")
        appendLine("   耗时主体=手机加入热点与 AirPlay/Wi-Fi 认证（0.2-12s 波动）+ 蓝牙协议往返（4-6s）。")
        appendLine("   Blueforce binder 每次往返 50-200ms（服务端固有），优化方向=减少查询次数，非缓存。")
        appendLine("7. 对 DiPlay 重构指导：")
        appendLine("   a) 蓝牙通道可替换为系统 index0（消除开机抢占）；")
        appendLine("   b) 热点可简化为全放行（START+FIVE_GHZ+FIREWALL），去掉 localOnly 防御策略，")
        appendLine("      优先稳定性与连接速度（结论已记，代码后续重构时再改）。")
        appendLine("8. 未验证：localOnly 隔离模式数据面、冷启动/重启场景（ADB 开关按钮崩溃待修）、有线场景。")
    }

    private fun describe(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message ?: t.toString()}"

    private fun levelName(level: Int): String = when (level) {
        1 -> "SALES"
        2 -> "SERVICE"
        3 -> "DEVELOP"
        4 -> "CERT_APPLE"
        5 -> "CERT_GOOGLE"
        6 -> "POSEIDON"
        7 -> "OFF"
        else -> "UNKNOWN"
    }

    private fun authReadName(v: Int): String = when (v) {
        0 -> "READ_NG"
        1 -> "READ_OK"
        else -> "value=$v"
    }

    private fun authStatusName(v: Int): String = when (v) {
        0 -> "NONE"
        1 -> "COMPLETED"
        6 -> "REMOVED"
        else -> "value=$v"
    }

    private fun apStateName(v: Int): String = when (v) {
        10 -> "AP_STATE_DISABLING"
        11 -> "AP_STATE_DISABLED"
        12 -> "AP_STATE_ENABLING"
        13 -> "AP_STATE_ENABLED"
        14 -> "AP_STATE_FAILED"
        else -> "value=$v"
    }
}
