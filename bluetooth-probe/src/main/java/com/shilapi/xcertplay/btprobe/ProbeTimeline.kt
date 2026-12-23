package com.shilapi.xcertplay.btprobe

import android.os.Process
import java.io.File
import java.util.ArrayDeque
import java.util.UUID

/** Read-only clock/boot evidence. No root calls, device operations or background sampling. */
internal object ProbeTimeline {
    private val bootId = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrNull()?.takeIf { it.matches(Regex("[0-9a-f-]{36}")) } ?: "unavailable"
    private val pid = Process.myPid()
    private val processSessionId = UUID.randomUUID().toString()
    private var processStart: String? = null
    private val deferredEntries = ArrayDeque<String>()

    fun marker(name: String, monoMs: Long, sessionId: String, activityId: String, detail: String): String =
        "$name monoMs=$monoMs bootId=$bootId pid=$pid activityId=$activityId " +
            "sessionId=$sessionId processSessionId=$processSessionId $detail"

    @Synchronized
    fun processStarted(monoMs: Long): String = marker(
        "APP_PROCESS_START", monoMs, processSessionId, "none", "source=application_onCreate"
    ).also { processStart = it }

    @Synchronized
    fun rememberDeferred(entry: String) {
        if (deferredEntries.size == 16) deferredEntries.removeFirst()
        deferredEntries.addLast(entry)
    }

    /** Replay the captured values verbatim, never substitute report creation/write time. */
    @Synchronized
    fun earlyMarkers(): List<String> = listOfNotNull(processStart) + deferredEntries.toList()
}
