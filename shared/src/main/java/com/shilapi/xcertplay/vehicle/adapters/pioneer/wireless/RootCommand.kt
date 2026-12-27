package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import android.content.Context
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.util.UUID

enum class HotspotProbeAction { PREPARE, PREPARE_LOCAL_ONLY, RESUME_LOCAL_ONLY, START, START_AP_ONLY, EARLY_AP, EARLY_AP_5GHZ, OBSERVE_FIRST_5GHZ, FIVE_GHZ, FIREWALL, STATUS, STOP, STOP_OWNED, RELEASE }

/** Fixed commands; prewarming cannot authorize any network mutation. */
class RootCommand(private val context: Context, private val token: String,
    private val cancelled: () -> Boolean, private val log: (String) -> Unit,
    private val onTiming: (String, Long, String) -> Unit = { _, _, _ -> }) {
    private val adaptationAuthorized=com.shilapi.xcertplay.pioneer.CamryAdaptation.enabled()
    fun prewarm(action: HotspotProbeAction) {
        require(action in setOf(HotspotProbeAction.PREPARE,HotspotProbeAction.PREPARE_LOCAL_ONLY))
        if (cancelled()) return
        Thread({
            runCatching {
                com.shilapi.xcertplay.pioneer.PioneerRootSession.request(context,"HOTSPOT_WARM",
                    org.json.JSONObject(),30_000) { !cancelled() }
            }.onFailure { log("Vehicle hotspot prewarm unavailable: ${it.message}") }
        },"pioneer-hotspot-prewarm").apply { isDaemon=true; start() }
    }
    fun cancelPrewarm() = Unit

    fun run(action: HotspotProbeAction, cleanup: Boolean=false, requireOemApEnabling: Boolean=false): String {
        check(cleanup || !cancelled()) { "Vehicle hotspot cancelled" }
        require(!requireOemApEnabling || action == HotspotProbeAction.OBSERVE_FIRST_5GHZ)
        val started=SystemClock.elapsedRealtime()
        val (gate, runner)=assets(action)
        val payload=org.json.JSONObject().put("action",action.name).put("token",token)
            .put("runner",runner.canonicalPath).put("adaptationAuthorized",adaptationAuthorized)
        if (requireOemApEnabling) payload.put("requireOemApEnabling", true)
        gate?.let { payload.put("gate",it.canonicalPath) }
        val result=HotspotRootWorker.execute(context,payload) { cleanup || !cancelled() }.getString("text")
        check(cleanup || !cancelled()) { "Vehicle hotspot cancelled" }
        if (!cleanup) HotspotHelperMetrics.parse(result).forEach { metric ->
            runCatching { onTiming("hotspot_${action.name.lowercase()}_${metric.phase}",metric.millis,metric.result) }
        }
        check(result.endsWith("RESULT: OK\n")) {
            "Vehicle hotspot $action failed: ${result.lineSequence().lastOrNull { it.startsWith("ERROR ") } ?: "helper did not report success"}"
        }
        result.lineSequence().filter { it.startsWith("localOnly=") }.forEach(log)
        log("Vehicle hotspot action=$action completed elapsedMs=${SystemClock.elapsedRealtime()-started}")
        return result
    }

    private companion object {
        @Volatile var commandRunnerPublished = false
        @Volatile var apGatePublished = false
    }

    private fun ensureAsset(
        assetName: String,
        fileName: String,
        tempPrefix: String,
        published: Boolean,
        markPublished: () -> Unit,
    ): File = synchronized(RootCommand::class.java) {
        val target = File(context.codeCacheDir, fileName)
        if (published && target.isFile && target.canExecute() && target.length() > 0) return target
        val temp = File(context.codeCacheDir, "$tempPrefix-${UUID.randomUUID()}")
        try {
            context.assets.open(assetName).use { source -> temp.outputStream().use { source.copyTo(it) } }
            Os.chmod(temp.path, 448)
            check(temp.renameTo(target)) { "Cannot publish $fileName" }
            markPublished()
        } finally { temp.delete() }
        target
    }

    private fun assets(action: HotspotProbeAction): Pair<File?,File> {
        val gate=if(action in setOf(HotspotProbeAction.PREPARE,HotspotProbeAction.PREPARE_LOCAL_ONLY,HotspotProbeAction.OBSERVE_FIRST_5GHZ,HotspotProbeAction.EARLY_AP_5GHZ)) {
            ensureAsset("pioneer-ap-frequency-gate", "pioneer-ap-frequency-gate", "ap-gate", apGatePublished) {
                apGatePublished = true
            }
        } else null
        val commandRunner = ensureAsset(
            "pioneer-command-runner", "pioneer-command-runner", "command-runner", commandRunnerPublished,
        ) { commandRunnerPublished = true }
        return gate to commandRunner
    }

}
