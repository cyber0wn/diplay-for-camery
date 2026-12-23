package com.shilapi.xcertplay.btprobe

import android.os.SystemClock
import androidx.multidex.MultiDexApplication

class ProbeApplication : MultiDexApplication() {
    override fun onCreate() {
        val enteredAt = SystemClock.elapsedRealtime()
        super.onCreate()
        // This measures Application.onCreate entry, not the earlier OS process fork.
        ChannelProbeLog.log(this, ProbeTimeline.processStarted(enteredAt))
        // Bootstrap only the existing shared root host while the desktop gate is observing.
        // Keep all service/class/file setup off the main thread. No HOTSPOT_WARM, AP
        // configuration, radio or firewall operation is issued here; those keep their gate.
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val app = applicationContext
            ProbeHotspotRetention.recover(app)
            if (!ChannelProbes.autoHotspotAtBoot(app) || !ProbeHotspotControl.automaticAllowed(app)) return@Thread
            val begin = SystemClock.elapsedRealtime()
            ChannelProbeLog.log(app, "ROOT_PREWARM_BEGIN source=application_background monoMs=$begin")
            runCatching { com.shilapi.xcertplay.pioneer.PioneerRootSession.start(app) }
                .onSuccess {
                    ChannelProbeLog.log(app, "ROOT_PREWARM_SUBMITTED source=application_background elapsedMs=${SystemClock.elapsedRealtime()-begin}（仅共享服务引导，非热点就绪）")
                }
                .onFailure {
                    ChannelProbeLog.log(app, "ROOT_PREWARM_FAILED source=application_background reason=${it.javaClass.simpleName}（保留桌面后的原有兜底）")
                }
        }, "probe-application-root-warm").apply { isDaemon = true; start() }
    }
}
