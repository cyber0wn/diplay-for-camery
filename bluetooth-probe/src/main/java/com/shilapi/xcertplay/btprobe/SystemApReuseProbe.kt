package com.shilapi.xcertplay.btprobe

import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.ExecutionException

/** Observe system-owned AP creation. This probe has no start/stop/recovery capability. */
internal class SystemApReuseProbe(
    private val sample: () -> Sample,
    private val readMode: () -> Int,
    private val firewall: () -> String,
    private val fiveGhz: () -> String,
    private val cancelled: () -> Boolean,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val systemOwned: Boolean = true,
    // Read-only work only. Radio mutations remain in fiveGhz(), after firewall and join.
    private val readOnlyPostcheck: (() -> Unit)? = null,
) {
    data class Sample(val apState: Int?, val interfaceReady: Boolean)

    fun run(timeoutMillis: Long = 90_000): String {
        require(timeoutMillis > 0)
        val started = now()
        val timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var previous: Sample? = null
        val origin = if (systemOwned) "system" else "early_request_or_reuse"
        val startCalls = if (systemOwned) "0" else "see_EARLY_AP_receipt"
        log("SYSTEM_AP_OBSERVE_BEGIN phase=observation origin=$origin frameworkStartCalls=$startCalls frameworkStopCalls=0")
        while (true) {
            checkActive()
            check(now() - started < timeout) { "SYSTEM_AP_OBSERVE_TIMEOUT：系统未完成热点准备，验证未通过" }
            val current = sample()
            if (current != previous) {
                log("SYSTEM_AP_OBSERVE_STATE ap=${current.apState} interfaceReady=${current.interfaceReady}")
                previous = current
            }
            // ENABLED alone can precede IP assignment. Wait without touching the radio.
            if (current.apState == 13 && current.interfaceReady) break
            pause(200)
        }
        checkActive()
        val observedElapsed = TimeUnit.NANOSECONDS.toMillis(now()-started)
        log("SYSTEM_AP_OBSERVED_UP elapsedMs=$observedElapsed（AP已启用且接口地址可用，尚未执行后配置）")
        val modeStarted = now()
        check(readMode() == 2) { "SYSTEM_AP_MODE_MISMATCH：OEM模式不是AP，不执行后续修改" }
        log("SYSTEM_AP_MODE_CONFIRMED mode=2 readMs=${TimeUnit.NANOSECONDS.toMillis(now()-modeStarted)}")
        log("SYSTEM_AP_SELF_READY observedElapsedMs=$observedElapsed frameworkStartCalls=$startCalls frameworkStopCalls=0")
        checkReady()
        val audit = readOnlyPostcheck?.let { work -> FutureTask<Unit> { work() } }
        val worker = audit?.let { task -> Thread(task, "probe-ap-readonly-postcheck").apply {
            isDaemon = true
            start()
        } }
        try {
            val firewallResult = firewall()
            log("SYSTEM_AP_POSTCONFIG firewall=complete")
            checkReady()
            if (audit != null) {
                try { audit.get(2_000, TimeUnit.MILLISECONDS) } catch (failure: ExecutionException) { throw failure.cause ?: failure }
                log("SYSTEM_AP_POSTCONFIG readonlyJoin=complete")
            }
            checkReady()
            val radioResult = fiveGhz()
            log("SYSTEM_AP_POSTCONFIG fiveGhz=complete（直启核验或既有切频完成，详见本轮证据）")
            checkReady()
            log("SYSTEM_AP_REUSE_READY frameworkStartCalls=$startCalls frameworkStopCalls=0")
            return "$firewallResult\n$radioResult"
        } finally {
            audit?.cancel(true)
            // The read-only native helper has its own bounded wait and child cleanup.
            try { worker?.join(1_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    private fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { "系统AP观察已取消" }
    private fun checkReady() {
        checkActive()
        val current = sample()
        check(current.apState == 13 && current.interfaceReady) { "系统热点已变化，验证未通过" }
    }
}
