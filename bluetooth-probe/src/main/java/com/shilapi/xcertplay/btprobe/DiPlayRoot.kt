package com.shilapi.xcertplay.btprobe

import android.content.Context
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.RootCommand

/**
 * 完全对齐 DiPlay 的 root 使用模式：热点动作经 shared RootCommand（PioneerRootSession
 * 的 TASK 操作，root 服务进程内执行），不再新拉独立 app_process。
 * 重启后首连因此无 2.7 分钟 ART 冷启动成本（root 服务引导为一次性 ~10s）。
 */
object DiPlayRoot {
    private val rescueScope = ThreadLocal<Boolean>()

    /** Only the single-flight recovery/user controller may bypass validation's manual START guard. */
    internal fun <T> withRescue(block: () -> T): T {
        val previous = rescueScope.get()
        rescueScope.set(true)
        return try { block() } finally {
            if (previous == null) rescueScope.remove() else rescueScope.set(previous)
        }
    }
    // root 服务端校验 token 必须为 [0-9a-f]{32}（PioneerRootHotspotService.hotspotAllowed）。
    private const val TOKEN = "b7b2e0c9a1d24f3e8b6c5d4a9f0e1d2c"

    private fun run(
        context: Context,
        action: com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction,
        log: (String) -> Unit,
        cancelled: () -> Boolean = { false },
    ): String {
        check(action in setOf(com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.STATUS,
            com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.STOP) || ProbeHotspotControl.enabled(context)) { "用户已关闭热点，禁止自动开启或配置" }
        if (ChannelProbes.isSystemApStrategy(ChannelProbes.bootStrategy(context)) && rescueScope.get() != true) {
            check(action !in setOf(
                com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.START,
                com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.START_AP_ONLY,
                com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.STOP,
            )) { "系统自启AP验证中，禁止代起/停止热点；请先切回旧策略" }
        }
        return RootCommand(context.applicationContext, TOKEN, cancelled, log).run(action)
    }

    fun start(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.START, log, cancelled)

    fun startApOnly(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.START_AP_ONLY, log, cancelled)

    fun earlyAp(context: Context, directFive: Boolean, log: (String) -> Unit, cancelled: () -> Boolean = { false }): String {
        check(ChannelProbes.isSystemApStrategy(ChannelProbes.bootStrategy(context))) { "未选择系统AP路径" }
        return run(context, if (directFive) com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.EARLY_AP_5GHZ
            else com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.EARLY_AP, log, cancelled)
    }

    fun observeFirstFiveGhz(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.OBSERVE_FIRST_5GHZ, log, cancelled)

    fun fiveGhz(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.FIVE_GHZ, log, cancelled)

    fun firewall(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.FIREWALL, log, cancelled)

    fun stop(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.STOP, log, cancelled)

    fun status(context: Context, log: (String) -> Unit, cancelled: () -> Boolean = { false }) =
        run(context, com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction.STATUS, log, cancelled)
}
