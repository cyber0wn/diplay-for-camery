package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * 远程调试通道（LAN 8721 的 probe-cmd 处理器 + 调试服务启动）。
 * ProbeActivity 与 BootChannelReceiver 共用：重启后无需界面即可恢复通道。
 */
object ProbeRemote {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var registered = false

    fun start(context: Context) {
        val app = context.applicationContext
        runCatching { com.shilapi.xcertplay.pioneer.PioneerDebugRuntime.start(app) }
            .onSuccess { ChannelProbeLog.log(app, "ProbeRemote: 局域网调试服务已启动") }
            .onFailure { ChannelProbeLog.log(app, "ProbeRemote: 调试服务启动失败 ${it.message}") }
        if (registered) return
        registered = true
        com.shilapi.xcertplay.pioneer.PioneerDebugRuntime.probeCommand = { name, request ->
            when (name) {
                "wifi-sta-off" -> {
                    val result = com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
                        app, "PROBE", JSONObject().put("action", "WIFI_STA_OFF"), 20_000,
                    )
                    JSONObject().put("ok", true).put("settings", result)
                }
                "wifi-policy" -> {
                    val result = com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
                        app, "PROBE", JSONObject().put("action", "WIFI_POLICY").put("arg", request.optString("mode")), 15_000,
                    )
                    JSONObject().put("ok", true).put("policy", result)
                }
                "boot-strategy" -> {
                    val strategy = request.getString("strategy")
                    ChannelProbes.setBootStrategy(app, strategy)
                    if (request.has("diagnostics")) {
                        check(app.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).edit()
                            .putBoolean("chip_probe_enabled", request.getBoolean("diagnostics"))
                            .putBoolean("auto_adb_tcp_at_boot", request.getBoolean("diagnostics")).commit()) { "无法保存诊断开关" }
                    }
                    JSONObject().put("ok", true).put("strategy", strategy)
                }
                "reboot" -> {
                    val result = com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
                        app, "PROBE", JSONObject().put("action", "REBOOT"), 15_000,
                    )
                    JSONObject().put("ok", true).put("reboot", result.optString("reboot", "scheduled"))
                }
                "trigger-carplay" -> {
                    val prefs = app.getSharedPreferences("carplay-probe-auto", Context.MODE_PRIVATE)
                    val target = request.optString("target_address")
                        .ifBlank { prefs.getString("last_address", "") ?: "" }
                    main.post {
                        val intent = Intent(app, ProbeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra("probe_action", "blueforce_carplay_ap")
                        if (target.isNotBlank()) intent.putExtra("target_address", target)
                        app.startActivity(intent)
                    }
                    JSONObject().put("ok", true).put("triggered", if (target.isBlank()) "auto-select" else target)
                }
                "hotspot-control" -> {
                    val enabled=request.getBoolean("enabled")
                    ProbeHotspotControl.request(app,enabled,log={ ChannelProbeLog.log(app,it) })
                    JSONObject().put("ok",true).put("queued",true).put("desiredEnabled",enabled)
                }
                "direct-first-5g" -> {
                    ProbeHotspotControl.setDirectFirstFive(app,request.getBoolean("enabled"))
                    JSONObject().put("ok",true).put("nextColdStart",true)
                }
                "hotspot" -> {
                    ProbeHotspotControl.request(app,true,log={ ChannelProbeLog.log(app,it) })
                    JSONObject().put("ok",true).put("queued","start")
                }
                "shell" -> {
                    val command = request.getString("command")
                    val result = com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
                        app, "PROBE", JSONObject().put("action", "SHELL").put("command", command), 60_000,
                    )
                    JSONObject().put("ok", true).put("output", result.optString("output", ""))
                }
                "status" -> {
                    JSONObject().put("ok", true)
                        .put("apState", HotspotArbitrationProbe.apStateName(HotspotArbitrationProbe.apState(app)))
                        .put("bootId", java.io.File("/proc/sys/kernel/random/boot_id").readText().trim())
                        .put("monoMs", android.os.SystemClock.elapsedRealtime())
                        .put("pid", android.os.Process.myPid())
                        .put("versionCode", app.packageManager.getPackageInfo(app.packageName, 0).versionCode)
                        .put("systemApRecovery", ChannelProbes.recoveryState(app))
                        .put("bootStrategy", ChannelProbes.bootStrategy(app))
                        .put("flowRunning", ProbeActivity.flowRunning)
                        .put("bootSequenceRunning", HotspotArbitrationProbe.bootSequenceRunning())
                        .put("chipProbeEnabled", app.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).getBoolean("chip_probe_enabled", true))
                        .put("autoAdbTcpAtBoot", ChannelProbes.autoAdbTcpAtBoot(app))
                        .put("hotspotDesiredEnabled",ProbeHotspotControl.enabled(app))
                        .put("hotspotControlBusy",ProbeHotspotControl.busy())
                        .put("directFirstFiveGhzEnabled",ProbeHotspotControl.directFirstFive(app))
                }
                else -> JSONObject().put("ok", false).put("error", "unknown name=$name")
            }
        }
    }
}
