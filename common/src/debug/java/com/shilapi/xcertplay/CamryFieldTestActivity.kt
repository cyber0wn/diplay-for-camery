package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.shilapi.xcertplay.pioneer.CamryAdaptation
import com.shilapi.xcertplay.pioneer.PioneerDebugRuntime
import com.shilapi.xcertplay.pioneer.PioneerDebugService
import com.shilapi.xcertplay.pioneer.PioneerRootSession
import com.shilapi.xcertplay.pioneer.PioneerWiredSession
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.HotspotProbeAction
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.RootCommand
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CamryFieldTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!CamryAdaptation.enabled(this)) { finish(); return }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val output = TextView(this)
        column.addView(Switch(this).apply {
            text = "启用凯美瑞实车调试与热点恢复"
            isChecked = CamryFieldTest.enabled(applicationContext)
            setOnCheckedChangeListener { _, enabled -> CamryFieldTest.setEnabled(applicationContext, enabled) }
        })
        for ((label, command) in listOf(
            "蓝牙连接状态" to "bluetooth",
            "原车蓝牙串口回调审计" to "serial-callbacks",
            "MFi 认证芯片探测" to "mfi-chip",
            "音源和音频通道" to "audio",
            "HMI 状态和接口" to "hmi",
            "HMI 场景注册验证" to "hmi-transition",
        )) {
            column.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    isEnabled = false
                    CamryFieldTest.worker.execute {
                        val result = runCatching { CamryFieldTest.command(applicationContext, command) }
                        runOnUiThread {
                            isEnabled = true
                            output.text = result.fold({ it.toString(2) }, { it.message ?: it.javaClass.simpleName })
                        }
                    }
                }
            })
        }
        column.addView(output)
        setContentView(ScrollView(this).apply { addView(column) })
    }
}

class CamryFieldTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!CamryFieldTest.enabled(context)) return
        val app = context.applicationContext
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> CamryFieldTest.start(app)
            CamryFieldTest.CHECK -> {
                // Start the management listener even when the hotspot is still down.
                CamryFieldTest.start(app)
                CamryFieldTest.worker.execute {
                    CamryFieldTest.restoreChannel(app)
                    CamryFieldTest.restoreWifiAdb(app)
                }
            }
        }
    }
}

private object CamryFieldTest {
    const val CHECK = "com.shilapi.xcertplay.CAMRY_FIELD_TEST_CHECK"
    private const val WIFI_ADB_PORT = 5555
    private const val WIFI_ADB_REQUEST_BOOT = "wifi_adb_request_boot"
    val worker = Executors.newSingleThreadScheduledExecutor()
    private fun prefs(context: Context) = context.getSharedPreferences("camry-field-test", Context.MODE_PRIVATE)
    fun enabled(context: Context) = CamryAdaptation.enabled(context) && prefs(context).getBoolean("enabled", false)
    private fun bootId() = File("/proc/sys/kernel/random/boot_id").readText().trim()
    private fun alarm(context: Context) = PendingIntent.getBroadcast(context, 0,
        Intent(context, CamryFieldTestReceiver::class.java).setAction(CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        if (enabled) start(context) else {
            context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
            PioneerDebugRuntime.probeCommand = null
            PioneerDebugRuntime.camryWirelessEvidence = null
            context.stopService(Intent(context, PioneerDebugService::class.java))
        }
    }

    fun start(context: Context) {
        if (!enabled(context)) return
        CamryAdaptation.initialize(context)
        PioneerDebugRuntime.probeCommand = { name, request -> command(context, name, request) }
        PioneerDebugRuntime.camryWirelessEvidence = { boot, stage ->
            if (enabled(context)) {
                when (stage) {
                    "HOTSPOT_READY" -> prefs(context).edit().putString("hotspot_ready_boot", boot).apply()
                    "WIFI_RUNTIME_AUTHENTICATED" -> worker.schedule(
                        { restoreWifiAdb(context) }, 10, TimeUnit.SECONDS,
                    )
                }
            }
        }
        runCatching { PioneerDebugRuntime.start(context) }.onFailure {
            PioneerDebugRuntime.log(context, "CAMRY_FIELD_TEST listener_failed type=${it.javaClass.simpleName}")
        }
        context.getSystemService(AlarmManager::class.java).set(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 90_000, alarm(context))
    }

    private fun apState(context: Context): Int {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        return wifi.javaClass.getMethod("getWifiApState").invoke(wifi) as Int
    }

    fun restoreWifiAdb(context: Context) {
        runCatching {
            if (!enabled(context) || !BootReceiver.gateReady() || apState(context) != 13) return
            val boot = bootId()
            val state = prefs(context)
            if (state.getString(WIFI_ADB_REQUEST_BOOT, null) == boot || wifiAdbListening()) return
            // The alarm and authentication callback share one worker. Persist before IPC
            // so a lost acknowledgement or a restarted app cannot restart adbd twice.
            check(state.edit().putString(WIFI_ADB_REQUEST_BOOT, boot).commit())
            PioneerRootSession.request(context, "PROBE", JSONObject().put("action", "ADB_TCP"), 15_000) {
                enabled(context)
            }
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (enabled(context)) {
                if (wifiAdbListening()) {
                    PioneerDebugRuntime.log(context, "CAMRY_FIELD_TEST wifi_adb_listening port=$WIFI_ADB_PORT")
                    return
                }
                check(SystemClock.elapsedRealtime() < deadline) { "Wi-Fi ADB listener unavailable" }
                Thread.sleep(200)
            }
        }.onFailure {
            PioneerDebugRuntime.log(context, "CAMRY_FIELD_TEST wifi_adb_unconfirmed type=${it.javaClass.simpleName}")
        }
    }

    private fun wifiAdbListening(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", WIFI_ADB_PORT), 300) }
        true
    }.getOrDefault(false)

    fun restoreChannel(context: Context) {
        runCatching {
            if (!enabled(context) || !AirPlayPersistence.loadAutoStartOnBoot(context) ||
                !DiPlayPreferences.autoConnect(context) || !DiPlayPreferences.autoConnectWireless(context) ||
                AirPlayPersistence.loadWirelessHotspotMode(context) !=
                    com.shilapi.xcertplay.orchestration.WirelessHotspotMode.PIONEER_VEHICLE ||
                PioneerWiredSession.active || apState(context) !in setOf(11, 14)) return
            val boot = bootId()
            val prefs = prefs(context)
            if (prefs.getString("recovery_boot", null) == boot || prefs.getString("hotspot_ready_boot", null) == boot) return
            val lockFile = File(context.filesDir, "pioneer-wireless-hotspot.lock")
            FileOutputStream(lockFile, true).channel.use { channel ->
                val lock = channel.tryLock() ?: return
                lock.use {
                    if (!enabled(context) || PioneerWiredSession.active || apState(context) !in setOf(11, 14)) return
                    // Leave unfinished product mutations to the normal ownership recovery.
                    if (File(context.filesDir, "pioneer-wireless-hotspot.json").isFile) return
                    check(prefs.edit().putString("recovery_boot", boot).commit())
                    val root = RootCommand(context, UUID.randomUUID().toString().replace("-", ""),
                        { !enabled(context) || PioneerWiredSession.active },
                        { PioneerDebugRuntime.log(context, it) })
                    if (apState(context) == 14) {
                        root.run(HotspotProbeAction.START)
                    } else {
                        val early = try {
                            root.run(HotspotProbeAction.EARLY_AP_5GHZ)
                            true
                        } catch (failure: IllegalStateException) {
                            val detail = failure.message.orEmpty()
                            if (listOf("EARLY_AP_DEFERRED_POLICY", "EARLY_AP_DEFERRED_STA_ACTIVE",
                                    "EARLY_AP_CONFIG_UNAVAILABLE", "First-select gate not ARMED").none(detail::contains)) throw failure
                            check(apState(context) == 11)
                            false
                        }
                        if (early) {
                        val deadline = SystemClock.elapsedRealtime() + 10_000
                        while (true) {
                            check(enabled(context) && apState(context) == 13)
                            val iface = java.net.NetworkInterface.getByName("bcm1")
                            if (iface?.isUp == true && java.util.Collections.list(iface.inetAddresses)
                                    .any { it is java.net.Inet4Address && !it.isLinkLocalAddress }) break
                            check(SystemClock.elapsedRealtime() < deadline) { "Recovery AP is missing an IPv4 address" }
                            Thread.sleep(100)
                        }
                        root.run(HotspotProbeAction.FIREWALL)
                    } else root.run(HotspotProbeAction.START)
                    }
                    PioneerDebugRuntime.log(context, "CAMRY_FIELD_TEST hotspot_restored bootId=$boot")
                }
            }
        }.onFailure {
            PioneerDebugRuntime.log(context, "CAMRY_FIELD_TEST hotspot_recovery_unconfirmed type=${it.javaClass.simpleName}")
        }
    }

    fun command(context: Context, name: String, request: JSONObject = JSONObject()): JSONObject {
        check(enabled(context)) { "Enable Camry field test mode on the head unit first" }
        val reply = JSONObject().put("ok", true).put("bootId", bootId())
            .put("monoMs", SystemClock.elapsedRealtime())
        return when (name) {
            "status" -> reply.put("apState", apState(context))
                .put("signedRebootAvailable", true)
                .put("signedWifiModeRebootAvailable", true)
                .put("packageLastUpdateTimeMs", context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime)
                .put("versionCode", context.packageManager.getPackageInfo(context.packageName, 0).versionCode)
                .put("sessionActive", PioneerWiredSession.active)
            "reboot-field-test" -> {
                val boot = reply.getString("bootId")
                requestReboot(context, boot, request)
                reply.put("reboot", "scheduled")
            }
            "bluetooth" -> reply.put("output", DiagnosticRedactor.redact(PioneerVehicleWireless.diagnosticSnapshot(null)))
            "serial-callbacks" -> {
                checkIdle()
                reply.put("output", com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerFieldSerialDiagnostics.read(context, java.util.concurrent.atomic.AtomicBoolean()))
            }
            "audio" -> reply.put("output", audioInventory())
            "mfi-chip" -> { checkIdle(); reply.put("output", chip(context)) }
            "hmi" -> reply.put("output", hmi(context, false))
            "hmi-transition" -> { checkIdle(); reply.put("output", hmi(context, true)) }
            "trigger-carplay" -> {
                checkIdle()
                check(AirPlayPersistence.loadWirelessEnabled(context)) { "Select wireless CarPlay first" }
                context.startActivity(Intent(context, CarPlayHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                reply.put("triggered", true)
            }
            else -> error("Unknown Camry field test command")
        }
    }

    @Suppress("DEPRECATION")
    private fun requestReboot(context: Context, boot: String, request: JSONObject) {
        require(request.getString("expectedBootId") == boot) { "Boot identity changed" }
        val requestedMode = if (request.has("nextWifiMode")) request.getInt("nextWifiMode") else null
        require(requestedMode == null || requestedMode in 1..2) { "Unsupported field Wi-Fi mode" }
        if (requestedMode != null) {
            check(AirPlayPersistence.loadAutoStartOnBoot(context) && DiPlayPreferences.autoConnect(context) &&
                DiPlayPreferences.autoConnectWireless(context) && AirPlayPersistence.loadWirelessHotspotMode(context) ==
                com.shilapi.xcertplay.orchestration.WirelessHotspotMode.PIONEER_VEHICLE) {
                "Enable boot launch and vehicle-hotspot wireless auto-connect first"
            }
        }
        // The host must hold the APK signing key. A peer with only the readable
        // boot ID or TCP debug access must not be able to reboot the head unit.
        val signatures = context.packageManager.getPackageInfo(context.packageName,
            android.content.pm.PackageManager.GET_SIGNATURES).signatures
        val cert = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(checkNotNull(signatures).single().toByteArray().inputStream())
        val verifier = java.security.Signature.getInstance("SHA256withRSA")
        verifier.initVerify(cert)
        val payload = "DiPlay-Camry-field-reboot-v1\n$boot" +
            (requestedMode?.let { "\nnextWifiMode=$it" } ?: "")
        verifier.update(payload.toByteArray(Charsets.UTF_8))
        val proof = request.getString("signature")
        require(proof.length <= 1024 && verifier.verify(android.util.Base64.decode(proof, android.util.Base64.NO_WRAP))) {
            "Invalid field reboot authorization"
        }
        synchronized(this) {
            check(enabled(context) && bootId() == boot)
            val prefs = prefs(context)
            check(prefs.getString("reboot_requested_boot", null) != boot) { "Reboot already submitted for this boot" }
            check(prefs.edit().putString("reboot_requested_boot", boot).commit())
        }
        if (requestedMode != null) {
            val mode = PioneerRootSession.request(context, "PROBE",
                JSONObject().put("action", "WIFI_POLICY").put("arg", requestedMode.toString()), 15_000)
            check(mode.getInt("mode") == requestedMode) { "Field Wi-Fi mode was not confirmed" }
            PioneerDebugRuntime.log(context,
                "CAMRY_FIELD_TEST reboot_wifi_mode from=${mode.getInt("before")} to=$requestedMode")
        }
        val result = PioneerRootSession.request(context, "PROBE", JSONObject().put("action", "REBOOT"), 15_000)
        check(result.optString("reboot") == "scheduled")
    }

    private fun checkIdle() {
        check(!PioneerWiredSession.active && !CarPlayBackgroundSession.hasSession()) { "Stop CarPlay first" }
    }

    private fun audioInventory(): String = buildString {
        val type = Class.forName("jp.pioneer.ceam.MediaManager.MediaController")
        val controller = type.getMethod("getInstance").invoke(null)
        appendLine("current=${type.getMethod("getCurSource", Integer.TYPE).invoke(controller, 1)}")
        val status = type.getMethod("getSourceStatus", Integer.TYPE)
        for (field in type.fields.filter { it.name.startsWith("SOURCE_ID_") && it.type == Integer.TYPE }) {
            val id = field.getInt(null)
            appendLine("${field.name}=$id status=${runCatching { status.invoke(controller, id) }.getOrNull()}")
        }
        val audioSystem = Class.forName("android.media.AudioSystem")
        for (field in android.media.AudioManager::class.java.fields.filter {
            it.name.startsWith("STREAM_") && it.type == Integer.TYPE
        }) {
            val stream = field.getInt(null)
            val token = runCatching { audioSystem.getMethod("getTokenName", Integer.TYPE).invoke(null, stream) }.getOrNull()
            appendLine("${field.name}=$stream token=$token")
        }
    }

    @Suppress("DEPRECATION")
    private fun hmi(context: Context, transition: Boolean): String = buildString {
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        appendLine("top=${manager.getRunningTasks(1).firstOrNull()?.topActivity?.flattenToShortString()}")
        val type = Class.forName("jp.pioneer.ceam.uibase.carmodemanager.CarModeManager")
        for (method in type.methods.filter { it.name.contains("carplay", true) || it.name.contains("transition", true) }) {
            appendLine(method.toGenericString())
            if (transition && java.lang.reflect.Modifier.isStatic(method.modifiers) &&
                (method.name.contains("CarplayTransition", true) || method.name.contains("registerCarplay", true)) &&
                method.parameterTypes.none { it.isPrimitive }) {
                val result = runCatching { method.invoke(null, *arrayOfNulls<Any>(method.parameterTypes.size)) }
                appendLine(result.fold({ "registration call returned" }, { "registration failed: ${it.javaClass.simpleName}" }))
            }
        }
    }

    private fun chip(context: Context): String {
        val binary = File(context.codeCacheDir, "iap-auth-chip-host")
        context.assets.open(binary.name).use { input -> binary.outputStream().use { input.copyTo(it) } }
        check(binary.setExecutable(true))
        val path = binary.canonicalPath
        check(path.matches(Regex("/[A-Za-z0-9_./=-]+")))
        val request = JSONObject().put("action", "SHELL").put("command", path)
        val output = PioneerRootSession.request(context, "PROBE", request, 20_000)
            .getString("output")
        return output.lineSequence().filterNot {
            it.startsWith("serial=") || it.startsWith("sign_symbols") || it.startsWith("dlsym failed")
        }.joinToString("\n")
    }
}
