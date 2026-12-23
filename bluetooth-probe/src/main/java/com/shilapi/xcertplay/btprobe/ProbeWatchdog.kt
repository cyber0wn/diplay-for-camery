package com.shilapi.xcertplay.btprobe

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * 自愈看门狗：定时检查"最近是否有成功交接"，没有则自动拉起连接界面（Activity 启动即跑交接流程）。
 * 用途：开机广播没送到 / 进程被杀 / 交接失败后无人干预时，自动恢复，不依赖任何人工点击。
 * 闹钟是系统侧的——即使探针进程被杀，闹钟仍会触发并把应用重新拉起。
 */
object ProbeWatchdog {
    const val ACTION = "com.shilapi.xcertplay.btprobe.WATCHDOG_TICK"
    const val SUCCESS_WINDOW_MS = 10 * 60_000L
    private const val INTERVAL_MS = 3 * 60_000L

    fun schedule(context: Context) {
        val app = context.applicationContext
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = PendingIntent.getBroadcast(app, 0,
            Intent(app, WatchdogReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching {
            alarm.setInexactRepeating(AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + INTERVAL_MS, INTERVAL_MS, pending)
        }.onFailure {
            ChannelProbeLog.log(app, "Watchdog: 调度失败 ${it.message}")
        }
    }

    fun lastSuccessAt(context: Context): Long =
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getLong("last_connect_ok_at", 0)

    fun markSuccess(context: Context) {
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .edit().putLong("last_connect_ok_at", System.currentTimeMillis()).apply()
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ProbeWatchdog.ACTION) return
        val app = context.applicationContext
        Thread({
            try {
                // AP recovery is the debug lifeline. Do not let recent phone success, missing
                // Bluetooth services or a busy connection attempt suppress hotspot recovery.
                ProbeRemote.start(app)
                ProbeHotspotRetention.recover(app)
                if (!ProbeHotspotControl.automaticAllowed(app)) {
                    ChannelProbeLog.log(app,"Watchdog: 用户关闭热点或正在操作开关，跳过热点恢复和自动连接")
                    return@Thread
                }
                if (!ProbeDesktopGate.readyThisBoot(app)) {
                    app.startService(Intent(app, ProbeDesktopWaitService::class.java).putExtra("observe_only", true))
                    return@Thread
                }
                if (ProbeHotspotRetention.backgroundAllowed(app) && (ChannelProbes.autoHotspotAtBoot(app) || ChannelProbes.isSystemApStrategy(ChannelProbes.bootStrategy(app))) &&
                    (!ChannelProbes.hotspotNetworkAvailable(app) || !HotspotArbitrationProbe.lastSequenceReady) &&
                    !HotspotArbitrationProbe.bootSequenceRunning()) {
                    if (ChannelProbes.recoveryState(app).optBoolean("uncertain")) {
                        ChannelProbeLog.log(app, "Watchdog: 热点IPC结果未知，保留只读取证通道，不盲目重放")
                    } else {
                        ChannelProbeLog.log(app, "Watchdog: 热点不可用，独立重试热点准备/既有兜底")
                        runCatching { ChannelProbes.bootHotspot(app) { ChannelProbeLog.log(app, it) } }
                            .onSuccess { ChannelProbeLog.log(app, "Watchdog: 热点恢复序列结束 ready=${ChannelProbes.hotspotNetworkAvailable(app)}") }
                            .onFailure { ChannelProbeLog.log(app, "Watchdog: 热点本轮恢复失败，保留后续闹钟重试：${it.javaClass.simpleName}") }
                    }
                }
                if (ProbeHotspotRetention.idleThisBoot(app)) return@Thread
                if (!app.getSharedPreferences("carplay-probe-auto", Context.MODE_PRIVATE)
                    .getBoolean("connect_on_launch", true)) return@Thread
                val lastOk = ProbeWatchdog.lastSuccessAt(app)
                if (System.currentTimeMillis() - lastOk < ProbeWatchdog.SUCCESS_WINDOW_MS) return@Thread
                if (ProbeActivity.flowRunning) return@Thread
                val platformOk = runCatching { PlatformCalls.getSppEnableApple(); true }.getOrDefault(false)
                if (!platformOk) {
                    ChannelProbeLog.log(app, "Watchdog: 平台未就绪，本轮跳过")
                    return@Thread
                }
                ChannelProbeLog.log(app, "Watchdog: 无近期成功记录（lastOk=$lastOk），自动拉起连接")
                runCatching {
                    app.startActivity(Intent(app, ProbeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    ChannelProbeLog.log(app, "Watchdog: 拉起失败 ${it.message}")
                }
            } catch (failure: Throwable) {
                ChannelProbeLog.log(app, "Watchdog: 异常 ${failure.javaClass.simpleName}: ${failure.message}")
            }
        }, "probe-watchdog").start()
    }
}
