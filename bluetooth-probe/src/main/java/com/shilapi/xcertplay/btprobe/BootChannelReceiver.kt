package com.shilapi.xcertplay.btprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executors

/**
 * 开机通道证据（Phase 0.6 / Phase C）：
 * - 记录开机时 SPP 当前值与调试级别（持久化问题的实机证据）；
 * - 若用户开启 auto_spp_at_boot，则执行 CERT_APPLE 设置并记录结果。
 */
class BootChannelReceiver : BroadcastReceiver() {
    private val worker = Executors.newSingleThreadExecutor()

    /** 长耗时任务（热点退避循环最长约 2.5 分钟），不能占着广播队列，否则超时被杀。 */
    private val slow = Executors.newSingleThreadExecutor()
    private val launcher = Executors.newSingleThreadExecutor()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val app = context.applicationContext
            ProbeWatchdog.schedule(app)
            val enabled = app.getSharedPreferences("carplay-probe-auto", Context.MODE_PRIVATE)
                .getBoolean("connect_on_launch", true)
            if (enabled && ProbeHotspotControl.automaticAllowed(app) && !ProbeActivity.flowRunning &&
                intent.getParcelableExtra<android.hardware.usb.UsbDevice>(android.hardware.usb.UsbManager.EXTRA_DEVICE) != null) {
                ChannelProbeLog.log(app, "EARLY_USB_TRIGGER 请求桌面门；跳过外部助手固定8秒延迟")
                // Same entry as the existing helper, but without its fixed delay. No hardware
                // work or visible window occurs until ProbeActivity's desktop gate succeeds.
                runCatching { app.startActivity(Intent(app, ProbeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                    .onFailure { ChannelProbeLog.log(app, "EARLY_USB_TRIGGER 启动请求失败=${it.javaClass.simpleName}") }
            }
            return
        }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != "android.intent.action.QUICKBOOT_POWERON") return
        val pending = goAsync()
        worker.execute {
            val app = context.applicationContext
            ChannelProbeLog.log(app, "BOOT probe: action=${intent.action} boot-time=${System.currentTimeMillis()}")
            val sppBefore = runCatching { PlatformCalls.getSppEnableApple() }
                .fold(onSuccess = { "$it" }, onFailure = { "读取失败: $it" })
            ChannelProbeLog.log(app, "BOOT probe: 开机时 SPP Apple = $sppBefore")
            val levelBefore = runCatching { PlatformCalls.getDebugModeLevel() }
                .fold(onSuccess = { "$it" }, onFailure = { "读取失败: $it" })
            ChannelProbeLog.log(app, "BOOT probe: 开机时调试级别 = $levelBefore")
            ChannelProbeLog.log(app, "BOOT probe: 开机时 AP 状态 = " +
                HotspotArbitrationProbe.apStateName(HotspotArbitrationProbe.apState(app)))
            // 自愈看门狗调度（系统侧闹钟，进程被杀也会触发；无需人工点击）。
            ProbeWatchdog.schedule(app)
            // 广播队列内的活到此为止；慢任务（含前台调试服务）尽快启动，避免超时杀进程。
            pending.finish()
            slow.execute {
                // 生命线优先：LAN 调试服务 + probe-cmd 处理器先起（后续任何步骤卡住/进程被杀，
                // 至少远程通道已存在，可拉日志与远程触发）。
                ProbeRemote.start(app)
                // Observe without a window, even if connect_on_launch is disabled. Hotspot and
                // chip work below must not start before the first drawn desktop of this boot.
                app.startService(Intent(app, ProbeDesktopWaitService::class.java).putExtra("observe_only", true))
                launcher.execute {
                    // 平台可达后提交启动请求；Activity 的无界面门先等桌面，再与热点序列并行。
                    // （经单飞门与 boot 热点序列协调；singleTop 防双 BOOT_COMPLETED 重复拉起）。
                    val connectOnLaunch = app.getSharedPreferences("carplay-probe-auto", Context.MODE_PRIVATE)
                        .getBoolean("connect_on_launch", true)
                    if (connectOnLaunch && ProbeHotspotControl.automaticAllowed(app)) {
                        var ready = false
                        for (round in 1..3) {
                            if (ChannelProbes.awaitPlatformReady(app, 90_000) { ChannelProbeLog.log(app, it) }) {
                                ready = true
                                break
                            }
                            ChannelProbeLog.log(app, "BOOT probe: 平台就绪等待第 $round/3 轮超时")
                        }
                        if (ready) {
                            runCatching {
                                app.startActivity(Intent(app, ProbeActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onSuccess {
                                ChannelProbeLog.log(app, "BOOT probe: 已提交连接界面启动请求（仍受桌面门约束）")
                            }.onFailure {
                                ChannelProbeLog.log(app, "BOOT probe: 拉起连接界面失败: ${it.message}")
                            }
                        } else {
                            ChannelProbeLog.log(app, "BOOT probe: 平台 3 轮未就绪，放弃自动拉起（可远程 trigger-carplay）")
                        }
                    }
                }
                while (!ProbeDesktopGate.readyThisBoot(app)) Thread.sleep(1_000)
                // 全程监听 AP/WiFi 状态事件：捕捉系统其他模块切模式的动作（竞争取证）。
                val monitor = HotspotArbitrationProbe.startMonitor(app) { ChannelProbeLog.log(app, it) }
                try {
                    if (ChannelProbes.autoHotspotAtBoot(app) && ProbeHotspotControl.automaticAllowed(app) && ProbeHotspotRetention.backgroundAllowed(app)) {
                        ChannelProbeLog.log(app, "BOOT probe: 开机起热点 -> " +
                            (runCatching { ChannelProbes.bootHotspot(app) { ChannelProbeLog.log(app, it) } }
                                .getOrElse { "bootHotspot 异常退出: ${it.javaClass.simpleName}: ${it.message}" })
                                .replace("\n", " | "))
                    }
                } finally {
                    runCatching { monitor.close() }
                }
                // 车载 MFi 芯片探测放自动拉起之后：不阻塞连接建立（探测耗时 ~60s，仅记录）。
                if (app.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).getBoolean("chip_probe_enabled", true)) {
                val chip = IapAuthChipProbe.run(app) { ChannelProbeLog.log(app, it) }
                IapAuthChipProbe.saveResult(app, chip)
                ChannelProbeLog.log(app, "BOOT probe: MFi 芯片探测 -> " + chip.replace("\n", " | "))
                }
            }
            // 网络 ADB 放最后（最长 30s 超时）：不给关键路径添堵；boot 通道以 8721 为主。
            if (ChannelProbes.autoAdbTcpAtBoot(app)) {
                ChannelProbeLog.log(app, "BOOT probe: 网络 ADB -> " +
                    ChannelProbes.bootEnableAdbTcp(app) { ChannelProbeLog.log(app, it) }.replace("\n", " | "))
            }
            if (ChannelProbes.autoSppAtBoot(app)) {
                while (!ProbeDesktopGate.readyThisBoot(app)) Thread.sleep(1_000)
                val result = runCatching { PlatformCalls.setDebugModeLevel(PlatformCalls.CERT_APPLE) }
                    .fold(onSuccess = { "成功" }, onFailure = { "失败: $it" })
                ChannelProbeLog.log(app, "BOOT probe: 自动设置 CERT_APPLE -> $result")
                Thread.sleep(1000)
                val sppAfter = runCatching { PlatformCalls.getSppEnableApple() }
                    .fold(onSuccess = { "$it" }, onFailure = { "读取失败: $it" })
                ChannelProbeLog.log(app, "BOOT probe: 设置后 SPP Apple = $sppAfter")
            }
        }
    }
}
