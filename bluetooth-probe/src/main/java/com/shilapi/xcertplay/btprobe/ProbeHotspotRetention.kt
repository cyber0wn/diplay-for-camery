package com.shilapi.xcertplay.btprobe

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.shilapi.xcertplay.pioneer.PioneerRootSession
import org.json.JSONObject
import java.io.File
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/** Probe-only AP lifetime. Connection admission and idle mutations share one operation lock. */
internal object ProbeHotspotRetention {
    private val operations = Any()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "probe-ap-retention") }
    @Volatile private var active = false
    private fun prefs(c: Context) = c.getSharedPreferences("probe-ap-retention", Context.MODE_PRIVATE)
    fun keep(c: Context) = prefs(c).getBoolean("keep_mode", true)
    fun seconds(c: Context) = prefs(c).getInt("seconds", 20).coerceIn(0, 60)
    private fun boot() = File("/proc/sys/kernel/random/boot_id").readText().trim()
        .also { check(it.matches(Regex("[0-9a-f-]{36}"))) }
    private fun state(c: Context): JSONObject {
        val saved = JSONObject(prefs(c).getString("state", "{}") ?: "{}")
        return if (saved.optString("boot") == boot()) saved else JSONObject()
    }
    private fun save(c: Context, value: JSONObject) {
        check(prefs(c).edit().putString("state", value.toString()).commit()) { "无法保存热点保留状态" }
    }
    private fun log(c: Context, message: String) = ChannelProbeLog.log(c, "AP_RETENTION $message")
    fun idleThisBoot(c: Context) = runCatching {
        val value = state(c)
        value.optBoolean("idle") && !value.optBoolean("retryAllowed")
    }.getOrDefault(false)
    // An idle AP changed by the system is not a reason to fight it back to AP.
    fun backgroundAllowed(c: Context) = keep(c) && !idleThisBoot(c)

    private fun pending(c: Context, token: String) = PendingIntent.getBroadcast(c, 35,
        Intent(c, ProbeHotspotRetentionReceiver::class.java).setAction("probe.AP_RETENTION")
            .putExtra("token", token), PendingIntent.FLAG_UPDATE_CURRENT)
    private fun cancelAlarm(c: Context) {
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(c, "cancelled"))
    }
    private fun arm(c: Context, value: JSONObject, delay: Long? = null) {
        val at = delay?.let { SystemClock.elapsedRealtime() + it } ?: value.getLong("deadline")
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setExact(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(c, value.getString("token")))
    }
    // No credentials are logged or persisted; identity protects another component's replacement AP.
    private fun identity(c: Context): String? {
        if (HotspotArbitrationProbe.apState(c) != 13) return null
        val wifi = c.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val config = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
            as? android.net.wifi.WifiConfiguration ?: return null
        val iface = NetworkInterface.getByName("bcm1")?.takeIf { it.isUp } ?: return null
        val bytes = "${iface.index}|${config.SSID}|${config.preSharedKey}".toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** Called on the connection worker, never on the UI thread. Accepted cleanup finishes first. */
    fun connectionStarted(c: Context) = synchronized(operations) {
        check(!active) { "已有连接流程持有热点" }
        val old = state(c)
        check(!ChannelProbes.recoveryState(c).optBoolean("uncertain")) { "此前热点模式请求结果未知，禁止盲目重放" }
        check(old.optString("phase") !in setOf("stopping", "policy_pending", "sta_pending", "uncertain")) {
            "此前热点切回结果未确认，先只读核对，不盲目重放"
        }
        cancelAlarm(c)
        save(c, JSONObject().put("boot", boot()).put("token", UUID.randomUUID().toString())
            .put("idle", false).put("phase", "connection"))
        active = true
    }

    fun modePrepared(c: Context) = synchronized(operations) {
        if (!active) return@synchronized
        val saved = state(c).put("modeManaged", true)
        save(c, saved)
    }
    fun networkPrepared(c: Context) = synchronized(operations) {
        if (!active) return@synchronized
        val saved = state(c)
        saved.put("networkManaged", true).put("identity", identity(c) ?: "")
        save(c, saved)
    }
    /** Restore only unsubmitted idle work; an interrupted mutation is never replayed. */
    fun recover(c: Context) {
        val app = c.applicationContext
        worker.execute { synchronized(operations) {
            runCatching {
                if (active) return@synchronized
                val saved = state(app)
                if (saved.optString("phase") == "connection" && saved.optBoolean("networkManaged") &&
                    !ChannelProbes.recoveryState(app).optBoolean("uncertain")) {
                    saved.put("idle", true).put("phase", "idle")
                        .put("deadline", SystemClock.elapsedRealtime() + seconds(app) * 1000L)
                    save(app, saved)
                }
                if (saved.optString("phase") == "idle" && !keep(app) && ProbeHotspotControl.enabled(app))
                    arm(app, saved)
            }.onFailure { log(app, "recovery_deferred reason=${it.javaClass.simpleName}") }
        } }
    }

    fun connectionFinished(c: Context, retryAllowed: Boolean = false) = synchronized(operations) {
        if (!active) return@synchronized
        active = false
        val saved = state(c)
        val observedId = runCatching { identity(c) }.getOrNull()
        val preparedId = saved.optString("identity").takeIf { it.isNotEmpty() }
        val replacement = observedId != null && observedId != preparedId
        saved.put("idle", true).put("phase", if (replacement) "released" else "idle")
            .put("retryAllowed", retryAllowed && keep(c) && !replacement).put("identity", preparedId ?: "")
            .put("token", UUID.randomUUID().toString())
            .put("deadline", SystemClock.elapsedRealtime() + seconds(c) * 1000L).put("explicit", false)
        save(c, saved)
        if (!keep(c) && ProbeHotspotControl.enabled(c) &&
            !replacement && (saved.optBoolean("networkManaged") || saved.optBoolean("modeManaged")) &&
            !ChannelProbes.recoveryState(c).optBoolean("uncertain")) arm(c, saved)
        log(c, "disconnected keep=${keep(c)} delaySeconds=${seconds(c)} managed=${preparedId != null} replacement=$replacement retry=$retryAllowed")
    }

    fun setKeep(c: Context, on: Boolean) {
        val app = c.applicationContext
        val connectedAtRequest = active
        check(prefs(app).edit().putBoolean("keep_mode", on).commit())
        // The worker also checks the latest preference before every mutation.
        worker.execute { synchronized(operations) {
            runCatching {
                // Rapid toggles are coalesced; an older OFF must not cancel a newer timer.
                if (keep(app) != on) return@synchronized
                cancelAlarm(app)
                if (!active && !on && connectedAtRequest) {
                    // The user switched OFF while connected. If disconnect raced this queued
                    // setting update, preserve that disconnect's deadline rather than force OFF.
                    val saved = state(app)
                    if (saved.optString("phase") == "idle" && ProbeHotspotControl.enabled(app)) arm(app, saved)
                } else if (!active && !on) {
                    val saved = state(app)
                    check(saved.optString("phase") !in setOf("stopping", "policy_pending", "sta_pending", "uncertain")) {
                        "此前切换结果未确认，保留记录，不重新提交"
                    }
                    val id = identity(app)
                    saved.put("retryAllowed", false)
                    saved.put("boot", boot()).put("idle", true).put("identity", id ?: "")
                        .put("token", UUID.randomUUID().toString()).put("deadline", SystemClock.elapsedRealtime())
                        .put("explicit", true).put("phase", "idle")
                    save(app, saved)
                    // Busy boot preparation is allowed to finish before the immediate idle OFF.
                    expireLocked(app, saved.getString("token"))
                }
                log(app, "setting keep=$on active=$active")
            }.onFailure { log(app, "setting_saved operation_unconfirmed reason=${it.javaClass.simpleName}") }
        } }
    }
    fun setSeconds(c: Context, value: Int) {
        check(value in 0..60)
        check(prefs(c).edit().putInt("seconds", value).commit())
        // Applies to the next disconnect; changing a duration cannot disrupt a retained AP.
    }
    fun manualOverride(c: Context) = synchronized(operations) {
        cancelAlarm(c)
        val saved = state(c)
        check(saved.optString("phase") !in setOf("stopping", "policy_pending", "sta_pending", "uncertain")) {
            "此前保留策略切换结果未确认，禁止覆盖恢复记录"
        }
        save(c, JSONObject().put("boot", boot()).put("token", UUID.randomUUID().toString())
            .put("idle", true).put("phase", "manual"))
    }
    fun expire(c: Context, token: String) = worker.submit {
        synchronized(operations) { expireLocked(c.applicationContext, token) }
    }
    private fun expireLocked(c: Context, token: String) {
        val saved = state(c)
        val explicit = saved.optBoolean("explicit")
        val explicitRequest = explicit || saved.optBoolean("explicit")
        if (saved.optString("token") != token || !saved.optBoolean("idle") || active || keep(c)) return
        if (saved.optString("phase") != "idle") {
            log(c, "skipped reason=unresolved_or_terminal phase=${saved.optString("phase")}"); return
        }
        if (!explicitRequest && !saved.optBoolean("networkManaged") && !saved.optBoolean("modeManaged")) {
            log(c, "skipped reason=no_acknowledged_management"); return
        }
        if (!explicitRequest && SystemClock.elapsedRealtime() < saved.optLong("deadline")) { arm(c, saved); return }
        if (ProbeHotspotControl.busy() || HotspotArbitrationProbe.bootSequenceRunning()) { arm(c, saved, 1000); return }
        if (!ProbeHotspotControl.enabled(c) && !explicitRequest) return
        if (ChannelProbes.recoveryState(c).optBoolean("uncertain")) {
            log(c, "deferred reason=earlier_mutation_unknown no_auto_replay=true"); return
        }
        if (!HotspotArbitrationProbe.tryAcquireBootSequence()) { arm(c, saved, 1000); return }
        try {
            val apBefore = HotspotArbitrationProbe.apState(c)
            val observedId = identity(c)
            val expectedId = saved.optString("identity").takeIf { it.isNotEmpty() }
            if (!explicitRequest && apBefore == 13 && (observedId == null || expectedId == null)) {
                saved.put("phase", "released").put("retryAllowed", false); save(c, saved)
                log(c, "released reason=AP_identity_unconfirmed"); return
            }
            // AP already gone still requires STA return. A replacement AP must be left alone.
            if (!explicitRequest && observedId != null && observedId != expectedId) {
                saved.put("phase", "released").put("retryAllowed", false); save(c, saved)
                log(c, "released reason=system_changed_AP"); return
            }
            val wifi = c.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (!explicitRequest && wifi.wifiState != WifiManager.WIFI_STATE_DISABLED) {
                saved.put("phase", "released").put("retryAllowed", false); save(c, saved); return
            }
            // An explicit idle OFF can request STA even when no AP currently exists.
            if (HotspotArbitrationProbe.apState(c) !in setOf(11, 13)) {
                log(c, "deferred reason=system_transition"); arm(c, saved, 1000); return
            }
            val apAtMutation = HotspotArbitrationProbe.apState(c)
            if (!explicitRequest && (apAtMutation != apBefore ||
                    (apAtMutation == 13 && identity(c) != expectedId))) {
                saved.put("phase", "released").put("retryAllowed", false); save(c, saved)
                log(c, "released reason=AP_changed_before_mutation"); return
            }
            if (apAtMutation == 13) {
                saved.put("phase", "stopping"); save(c, saved)
                DiPlayRoot.withRescue { DiPlayRoot.stop(c, { log(c, "stop $it") }) }
                check(HotspotArbitrationProbe.apState(c) == 11) { "AP 未确认关闭，禁止启动 STA" }
            }
            HotspotArbitrationProbe.lastSequenceReady = false
            if (keep(c)) { saved.put("phase", "released").put("retryAllowed", false); save(c, saved); return }
            saved.put("phase", "policy_pending"); save(c, saved)
            PioneerRootSession.request(c, "PROBE", JSONObject().put("action", "WIFI_POLICY").put("arg", "1"), 15_000)
            if (keep(c)) { saved.put("phase", "released").put("retryAllowed", false); save(c, saved); return }
            saved.put("phase", "sta_pending"); save(c, saved)
            PioneerRootSession.request(c, "PROBE", JSONObject().put("action", "WIFI_STA_ON"), 30_000)
            saved.put("phase", "sta"); save(c, saved)
            log(c, "result=STA_READY")
        } catch (failure: Exception) {
            saved.put("phase", "uncertain"); save(c, saved)
            log(c, "result=unconfirmed reason=${failure.javaClass.simpleName}; no_auto_replay")
        } finally { HotspotArbitrationProbe.releaseBootSequence() }
    }
}

class ProbeHotspotRetentionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.startService(Intent(context, ProbeHotspotRetentionService::class.java)
            .putExtra("token", intent.getStringExtra("token")))
    }
}

/** Android 7 started service keeps root work out of the broadcast timeout. */
class ProbeHotspotRetentionService : android.app.Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val task = ProbeHotspotRetention.expire(applicationContext, intent?.getStringExtra("token").orEmpty())
        Thread({
            try { task.get() }
            catch (failure: Exception) { ChannelProbeLog.log(applicationContext, "AP_RETENTION task_unconfirmed reason=${failure.javaClass.simpleName}") }
            finally { stopSelf(startId) }
        }, "probe-ap-retention-await").start()
        return START_NOT_STICKY
    }
}
