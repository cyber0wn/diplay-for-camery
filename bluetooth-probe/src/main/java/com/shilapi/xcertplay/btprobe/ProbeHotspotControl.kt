package com.shilapi.xcertplay.btprobe

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** User intent is authoritative across boot, watchdog and automatic CarPlay preparation. */
internal object ProbeHotspotControl {
    private val changing = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "probe-hotspot-user") }
    fun enabled(context: Context): Boolean = context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
        .getBoolean("hotspot_user_enabled", true)
    fun busy(): Boolean = changing.get()
    fun automaticAllowed(context: Context) = enabled(context) && !busy()
    fun directFirstFive(context: Context): Boolean = context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
        .getBoolean("system_ap_first_5ghz", false)
    fun setDirectFirstFive(context: Context, enabled: Boolean) {
        check(!busy() && !ProbeActivity.flowRunning && !HotspotArbitrationProbe.bootSequenceRunning()) { "请先结束当前测试再切换直启实验" }
        check(!enabled || ChannelProbes.isSystemApStrategy(ChannelProbes.bootStrategy(context))) { "请先选择系统自启热点路径" }
        check(context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).edit()
            .putBoolean("system_ap_first_5ghz", enabled).commit())
        HotspotArbitrationProbe.lastSequenceReady=false
    }
    fun request(context: Context, on: Boolean, cancelConnection: () -> Unit = {},
                log: (String) -> Unit, done: (Throwable?) -> Unit = {}) {
        check(changing.compareAndSet(false,true)) { "热点开关操作正在处理" }
        val app=context.applicationContext
        try {
            // Persist synchronously so a killed process cannot let watchdog reverse an OFF request.
            check(app.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE).edit()
                .putBoolean("hotspot_user_enabled",on).commit())
            HotspotArbitrationProbe.lastSequenceReady=false
            if(!on) cancelConnection()
            worker.execute {
                val failure=runCatching {
                    // The responsive control lane can suppress an unsubmitted early START
                    // while the accepted HOTSPOT RPC continues to a known completion.
                    com.shilapi.xcertplay.pioneer.PioneerRootSession.request(app, "HOTSPOT_INTENT",
                        org.json.JSONObject().put("enabled", on), 15_000)
                    ProbeHotspotRetention.manualOverride(app)
                    ChannelProbes.applyUserHotspot(app,on,log)
                }.exceptionOrNull()
                changing.set(false)
                if(failure!=null) log("HOTSPOT_USER_RESULT desired=$on completed=false reason=${failure.javaClass.simpleName}")
                else log("HOTSPOT_USER_RESULT desired=$on completed=true")
                done(failure)
            }
        } catch (failure: Exception) { changing.set(false); throw failure }
    }
}
