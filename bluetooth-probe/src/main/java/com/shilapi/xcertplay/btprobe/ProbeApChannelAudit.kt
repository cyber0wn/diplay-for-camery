package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/** A fresh, optional channel hint from the same read-only nl80211 helper used by DiPlay. */
internal object ProbeApChannelAudit {
    data class Hint(val frequencyMhz: Int, val channel: Int)

    fun parse(text: String, expectedIndex: Int): Hint? {
        fun number(key: String): Int? {
            val matches = Regex("(?m)^$key=(\\d+)(?:[ \t][^\r\n]*)?\r?$").findAll(text).toList()
            return matches.singleOrNull()?.groupValues?.get(1)?.toIntOrNull()
        }
        if (expectedIndex <= 0 || number("bcm1_ifindex") != expectedIndex || number("iftype") != 3) return null
        val frequency = number("frequency_mhz") ?: return null
        if (frequency !in 5160..5895 || (frequency - 5000) % 5 != 0) return null
        return Hint(frequency, (frequency - 5000) / 5)
    }

    fun read(context: Context, cancelled: () -> Boolean, log: (String) -> Unit): Hint? {
        val started = System.nanoTime()
        fun active() = !cancelled() && !Thread.currentThread().isInterrupted
        check(active()) { "热点信道读取已取消" }
        return try {
            val iface = NetworkInterface.getByName("bcm1")?.takeIf { it.isUp } ?: return null
            val binary = File(context.codeCacheDir, "probe-ap-channel-audit")
            if (!binary.isFile) {
                val temp = File.createTempFile("probe-radio-", ".tmp", context.codeCacheDir)
                try {
                    context.assets.open("pioneer-wifi-audit").use { input -> temp.outputStream().use { input.copyTo(it) } }
                    Os.chmod(temp.path, 448)
                    check(temp.renameTo(binary)) { "Cannot publish read-only channel helper" }
                } finally { temp.delete() }
            }
            val hint = parse(output(binary, ::active), iface.index)
            log("AP_CHANNEL_HINT channel=${hint?.channel ?: 0} frequencyMHz=${hint?.frequencyMhz ?: 0} source=nl80211 elapsedMs=${(System.nanoTime()-started)/1_000_000}")
            hint
        } catch (failure: Exception) {
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw failure
            }
            check(active()) { "热点信道读取已取消" }
            log("AP_CHANNEL_HINT channel=0 source=unknown failure=${failure.javaClass.simpleName} elapsedMs=${(System.nanoTime()-started)/1_000_000}")
            null
        }
    }

    private fun output(binary: File, active: () -> Boolean): String {
        val process = ProcessBuilder(binary.path).redirectErrorStream(true).start()
        val bytes = ByteArrayOutputStream()
        val reader = Thread({
            runCatching { process.inputStream.use { input ->
                val buffer = ByteArray(512)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    synchronized(bytes) { if (bytes.size() < 4096) bytes.write(buffer, 0, minOf(count, 4096-bytes.size())) }
                }
            } }
        }, "probe-ap-channel-read").apply { isDaemon = true; start() }
        try {
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600)
            while (true) {
                check(active() && System.nanoTime() < end) { "热点只读信道取证超时或取消" }
                val exit = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (exit != null) { check(exit == 0); break }
                Thread.sleep(10)
            }
            reader.join(50)
            check(!reader.isAlive) { "热点信道输出未完成" }
            return synchronized(bytes) { bytes.toString("UTF-8") }
        } finally {
            process.destroy()
            runCatching { process.inputStream.close() }
            reader.interrupt()
            try { reader.join(100) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}
