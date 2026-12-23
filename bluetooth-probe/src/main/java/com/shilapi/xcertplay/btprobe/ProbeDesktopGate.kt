package com.shilapi.xcertplay.btprobe

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.pioneer.PioneerRootSession
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object ProbeDesktopGate {
    @Volatile private var memoryReadyBootId: String? = null
    // Firmware may restore old elapsedRealtime snapshots. A monotonic timestamp or a persisted
    // boolean alone is not a boot identity. An unreadable boot ID must never open the gate.
    private fun bootId() = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }
        .getOrNull()?.takeIf { it.matches(Regex("[0-9a-f-]{36}")) }

    fun readyThisBoot(context: Context): Boolean {
        val boot = bootId() ?: return false
        if (ProbeDesktopPolicy.sameBoot(memoryReadyBootId, boot)) return true
        val ready = ProbeDesktopPolicy.sameBoot(context.getSharedPreferences("probe-desktop-gate", Context.MODE_PRIVATE)
            .getString("ready_boot_id_boot_flags_v3", null), boot)
        if (ready) memoryReadyBootId = boot
        return ready
    }

    fun openThisBoot(): String? {
        val boot = bootId() ?: return null
        memoryReadyBootId = boot
        return boot
    }

    fun persistReady(context: Context, boot: String) {
        if (!ProbeDesktopPolicy.sameBoot(boot, bootId()) || memoryReadyBootId != boot) return
        // Only the desktop proof is best-effort. Root mutation/recovery journals are unchanged.
        // A process killed before this reaches disk must observe boot flags again, never assume ready.
        context.getSharedPreferences("probe-desktop-gate", Context.MODE_PRIVATE)
            .edit().putString("ready_boot_id_boot_flags_v3", boot).apply()
    }

    fun request(context: Context, launch: Intent) {
        context.startService(Intent(context, ProbeDesktopWaitService::class.java)
            .putExtra("launch", Intent(launch)))
    }
}

/** No windows, wake locks or Bluetooth/Wi-Fi work while waiting for the two boot flags. */
class ProbeDesktopWaitService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val diagnostics = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(32),
        { task -> Thread(task, "probe-desktop-log").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy())
    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private var pending: Intent? = null // Main thread only; explicit commands survive duplicate launches.

    override fun onBind(intent: Intent?) = null

    private fun logEvent(message: String, at: Long = SystemClock.elapsedRealtime()) = logEvent(at) { message }

    private fun logEvent(at: Long, message: () -> String) {
        val app = applicationContext
        // Build diagnostic strings on the writer too: walking the window dump can
        // otherwise postpone opening even when file IO itself is asynchronous.
        runCatching { diagnostics.execute { ChannelProbeLog.log(app, "${message()} monoMs=$at") } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        logEvent("DESKTOP_GATE_SERVICE_STARTED")
        val incoming = intent?.getParcelableExtra<Intent>("launch")
        if (incoming != null && (pending == null || incoming.hasExtra("probe_action"))) pending = Intent(incoming)
        if (pending == null && intent?.getBooleanExtra("observe_only", false) != true) {
            stopSelf(); return START_NOT_STICKY
        }
        // Reuse only the same-boot proof. A changed or unreadable boot ID must
        // observe the boot flags again, independent of the current foreground app.
        if (ProbeDesktopGate.readyThisBoot(this)) {
            val launch = pending
            pending = null
            logEvent("DESKTOP_GATE_REUSED 本次开机启动状态已验证，结束重复采样")
            if (launch != null) startActivity(Intent(launch)
                .setClass(this, ProbeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            stopSelf()
            return START_NOT_STICKY
        }
        if (active.compareAndSet(false, true)) executor.execute { awaitDesktop() }
        return START_REDELIVER_INTENT
    }

    private fun desktopSnapshot(reader: ProbeDesktopLocalSnapshot): JSONObject {
        check(active.get() && !Thread.currentThread().isInterrupted) { "启动状态检测已取消" }
        val result = runCatching { reader.read { active.get() } }
        result.getOrNull()?.let { return it }
        val failure = result.exceptionOrNull()
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        check(active.get() && !Thread.currentThread().isInterrupted) { "启动状态检测已取消" }
        logEvent("DESKTOP_GATE_ROOT_FALLBACK localStage=system_flags kind=${failure?.javaClass?.simpleName}")
        return PioneerRootSession.request(this, "PROBE",
            JSONObject().put("action", "BOOT_STATE"), 10_000) { active.get() }.put("source", "root_properties")
    }

    private fun awaitDesktop() {
        var previousState = ""
        var firstSample = true
        try {
            val localSnapshot = ProbeDesktopLocalSnapshot()
            // Property reads normally avoid both window services and root bootstrap.
            logEvent("DESKTOP_GATE_SAMPLER_STARTED")
            while (active.get()) {
                try {
                    val sampleStarted = System.nanoTime()
                    val snapshot = desktopSnapshot(localSnapshot)
                    if (firstSample) {
                        firstSample = false
                        val sampledAt = SystemClock.elapsedRealtime()
                        val sampleMillis = (System.nanoTime()-sampleStarted)/1_000_000
                        logEvent(sampledAt) {
                            "DESKTOP_GATE_FIRST_SAMPLE policy=boot_flags_v3 source=${snapshot.optString("source")} durationMs=$sampleMillis"
                        }
                    }
                    val reason = ProbeDesktopPolicy.reason(snapshot.getBoolean("bootCompleted"),
                        snapshot.getBoolean("animationStopped"))
                    val ready = reason == "ready"
                    val evaluatedAt = SystemClock.elapsedRealtime()
                    // Bluetooth/Wi-Fi readiness remains the connection flow's responsibility.
                    val provenBoot = if (ready) ProbeDesktopGate.openThisBoot() else null
                    if (provenBoot != null) {
                        val openedAt = SystemClock.elapsedRealtime()
                        // Queue the captured proof before the main thread can destroy this
                        // service and shut down diagnostics. This performs no file IO here.
                        logEvent(openedAt) {
                            "DESKTOP_GATE_READY policy=boot_flags_v3 reason=ready evaluatedMonoMs=$evaluatedAt bootCompleted=${snapshot.getBoolean("bootCompleted")} animationStopped=${snapshot.getBoolean("animationStopped")}"
                        }
                        main.post {
                            if (active.get()) {
                                val launch = pending
                                pending = null
                                if (launch != null) {
                                    logEvent("DESKTOP_GATE_LAUNCH_SUBMITTED evaluatedMonoMs=$evaluatedAt openedMonoMs=$openedAt")
                                    startActivity(Intent(launch)
                                        .setClass(this, ProbeActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                                stopSelf()
                            }
                        }
                        runCatching { ProbeDesktopGate.persistReady(this, provenBoot) }
                        return
                    }
                    val state = "${snapshot.optString("source")}|$reason|${snapshot.getBoolean("bootCompleted")}|${snapshot.getBoolean("animationStopped")}"
                    if (state != previousState) {
                        previousState = state
                        logEvent(evaluatedAt) {
                            "DESKTOP_GATE_WAIT policy=boot_flags_v3 source=${snapshot.optString("source")} reason=$reason bootCompleted=${snapshot.getBoolean("bootCompleted")} animationStopped=${snapshot.getBoolean("animationStopped")}"
                        }
                    }
                } catch (failure: Exception) {
                    if (!active.get() || Thread.currentThread().isInterrupted) return
                    val state = "unavailable=${failure.javaClass.simpleName}"
                    if (state != previousState) { logEvent("DESKTOP_GATE_WAIT $state"); previousState = state }
                }
                Thread.sleep(250)
            }
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    override fun onDestroy() {
        active.set(false)
        main.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        // Drain a bounded diagnostic tail without waiting on the main thread.
        diagnostics.shutdown()
        super.onDestroy()
    }
}
