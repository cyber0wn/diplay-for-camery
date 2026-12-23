package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.system.Os
import com.shilapi.xcertplay.pioneer.PioneerDebugRuntime
import com.shilapi.xcertplay.pioneer.PioneerRootIpc
import com.shilapi.xcertplay.pioneer.PioneerRootSession
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.OverlappingFileLockException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Gives the OEM AP's first frequency selection a chance to finish before connection setup. */
object PioneerBootApFrequency {
    internal const val HOTSPOT_LOCK = "pioneer-wireless-hotspot.lock"
    private const val ATTEMPT_BOOT = "firstSelectionBoot"
    private val preparing = AtomicBoolean(false)

    fun prepare(context: Context, source: String) {
        val app = context.applicationContext
        if (!PioneerHotspotRetention.keepMode(app) || !preparing.compareAndSet(false, true)) return
        Thread({
            try {
                observe(app, source)
            } catch (_: PioneerRootIpc.CompletionUnknown) {
                log(app, "UNKNOWN", source)
            } catch (failure: Exception) {
                log(app, "FAILED", source, failure.javaClass.simpleName)
            } finally {
                preparing.set(false)
            }
        }, "pioneer-boot-ap-frequency").start()
    }

    private fun observe(context: Context, source: String) {
        val boot = File("/proc/sys/kernel/random/boot_id").readText().trim()
        if (boot.isEmpty()) return
        val attempts = context.getSharedPreferences("camry-boot-hotspot", Context.MODE_PRIVATE)
        if (attempts.getString(ATTEMPT_BOOT, null) == boot) return
        val retained = context.getSharedPreferences("diplay_car_hotspot", Context.MODE_PRIVATE)
            .getString("camry_managed_boot_ap", null)?.let(::JSONObject) ?: return
        if (!retained.optBoolean("bootBandManaged") || retained.optString("boot") == boot ||
            retained.optString("ssid").isEmpty() || retained.optString("mac").isEmpty()) return

        val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val getState = wifi.javaClass.getMethod("getWifiApState")
        fun apState() = getState.invoke(wifi) as Int
        fun active() = PioneerHotspotRetention.keepMode(context)
        val initialState = apState()
        if (initialState == 13) {
            handleLateEnabledAp(context, source, boot, attempts, retained, wifi, ::apState, ::active)
            return
        }
        if (initialState !in 11..12) {
            log(context, "MISSED", source, initialState.toString())
            return
        }

        log(context, "PREPARE", source)
        // The Pioneer boot-time clock can temporarily report an epoch-sized value.
        // Root IPC deadlines use that clock, so wait on uptime before submitting anything.
        val prepDeadline = SystemClock.uptimeMillis() + 90_000
        while (SystemClock.elapsedRealtime() - SystemClock.uptimeMillis() > 86_400_000L && active()) {
            if (SystemClock.uptimeMillis() >= prepDeadline) {
                log(context, "CLOCK_NOT_READY", source)
                return
            }
            Thread.sleep(100)
        }
        if (!active()) return
        val mode = PioneerRootSession.request(context, "PROBE", JSONObject().put("action", "WIFI_POLICY"),
            15_000, ::active).getInt("mode")
        if (mode != 2) {
            log(context, "SKIP_MODE", source, mode.toString())
            return
        }

        if (apState() == 11) {
            // Prepare the existing root helper while its hotspot lane has no work from us.
            runCatching { PioneerRootSession.request(context, "HOTSPOT_WARM", JSONObject(), 10_000, ::active) }
        }

        val deadline = SystemClock.elapsedRealtime() + 90_000
        var state = apState()
        while (state == 11 && active() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
            state = apState()
        }
        if (state != 12 || !active()) {
            log(context, "MISSED", source, state.toString())
            return
        }

        // Connection setup wins if it already owns the radio lease. Waiting for ENABLING before
        // taking the lease leaves the ordinary cold-start path free to start its own AP.
        FileOutputStream(File(context.filesDir, HOTSPOT_LOCK), true).channel.use { channel ->
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lock == null) {
                log(context, "SKIP_CONNECTION_OWNS_AP", source)
                return
            }
            lock.use {
                val config = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi) as? WifiConfiguration
                if (config?.SSID != retained.optString("ssid")) {
                    log(context, "SKIP_CONFIGURATION", source)
                    return
                }
                if (apState() != 12 || !active()) return
                check(attempts.edit().putString(ATTEMPT_BOOT, boot).commit())
                log(context, "SUBMIT", source)
                val result = RootCommand(context, UUID.randomUUID().toString().replace("-", ""), { false }, {})
                    .run(HotspotProbeAction.OBSERVE_FIRST_5GHZ, requireOemApEnabling = true)
                val outcome = Regex("(?m)^localOnly=systemFirstSelectGate state=([A-Z_]+)")
                    .find(result)?.groupValues?.get(1) ?: "MISSED"
                log(context, outcome, source)
            }
        }
    }

    /**
     * On cold boot, Android 7.1 often delivers BOOT_COMPLETED after the OEM AP has already started
     * on 2.4 GHz. Switch it to 5 GHz in the background instead of deferring the restart until the
     * user's connection flow reaches WirelessModule.AP.
     */
    private fun handleLateEnabledAp(
        context: Context,
        source: String,
        boot: String,
        attempts: android.content.SharedPreferences,
        retained: JSONObject,
        wifi: WifiManager,
        apState: () -> Int,
        active: () -> Boolean,
    ) {
        if (attempts.getString("bandSwitchBoot", null) == boot) {
            log(context, "SKIP_ALREADY_SWITCHED", source)
            return
        }
        val prepDeadline = SystemClock.uptimeMillis() + 90_000
        while (SystemClock.elapsedRealtime() - SystemClock.uptimeMillis() > 86_400_000L && active()) {
            if (SystemClock.uptimeMillis() >= prepDeadline) {
                log(context, "CLOCK_NOT_READY", source)
                return
            }
            Thread.sleep(100)
        }
        if (!active()) return
        val mode = PioneerRootSession.request(context, "PROBE", JSONObject().put("action", "WIFI_POLICY"),
            15_000, active).getInt("mode")
        if (mode != 2) {
            log(context, "SKIP_MODE", source, mode.toString())
            return
        }
        FileOutputStream(File(context.filesDir, HOTSPOT_LOCK), true).channel.use { channel ->
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lock == null) {
                log(context, "SKIP_CONNECTION_OWNS_AP", source)
                return
            }
            lock.use {
                val config = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi) as? WifiConfiguration
                if (config?.SSID != retained.optString("ssid")) {
                    log(context, "SKIP_CONFIGURATION", source)
                    return
                }
                if (apState() != 13 || !active()) return
                val frequency = readBcm1Frequency(context, active)
                if (frequency != null && frequency in 5000..5924) {
                    attempts.edit().putString(ATTEMPT_BOOT, boot).apply()
                    log(context, "ALREADY_5GHZ", source, frequency.toString())
                    return
                }
                check(attempts.edit().putString(ATTEMPT_BOOT, boot).putString("bandSwitchBoot", boot).commit())
                log(context, "SUBMIT_LATE_5GHZ", source, frequency?.toString() ?: "unknown")
                RootCommand(context, UUID.randomUUID().toString().replace("-", ""), { !active() }, {})
                    .run(HotspotProbeAction.FIVE_GHZ)
                log(context, "SWITCHED_5GHZ", source)
            }
        }
    }

    private fun readBcm1Frequency(context: Context, active: () -> Boolean): Int? {
        val binary = File(context.codeCacheDir, "pioneer-wifi-audit")
        if (!binary.isFile) {
            val temp = File(context.codeCacheDir, "wifi-audit-${UUID.randomUUID()}")
            try {
                context.assets.open("pioneer-wifi-audit").use { input -> temp.outputStream().use { input.copyTo(it) } }
                Os.chmod(temp.path, 448)
                if (!temp.renameTo(binary)) return null
            } finally { temp.delete() }
        }
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (active() && SystemClock.elapsedRealtime() < deadline) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val process = ProcessBuilder(binary.path).redirectErrorStream(true).start()
            val text = runCatching { BoundedProcessOutput.read(process, remaining, { !active() }) }.getOrNull()
            val frequency = text?.let { Regex("(?m)^frequency_mhz=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            if (frequency != null) return frequency
            val pause = (deadline - SystemClock.elapsedRealtime()).coerceAtMost(100)
            if (pause > 0) Thread.sleep(pause)
        }
        return null
    }

    private fun log(context: Context, outcome: String, source: String, detail: String = "-") {
        PioneerDebugRuntime.log(context, "CAMRY_WIRELESS phase=BOOT_AP_FIRST_SELECTION monoMs=" +
            "${SystemClock.elapsedRealtime()} outcome=$outcome source=$source detail=$detail")
    }
}
