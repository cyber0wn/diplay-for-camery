package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

internal enum class HotspotProbeAction {
    DIAG, START, FIVE_GHZ, FIREWALL, STATUS, STOP, AP_PSK
}

/** Fixed-purpose root dispatch; the action is an enum, never arbitrary user text. */
internal class RootCommand(private val context: Context, private val log: (String) -> Unit) {
    fun available(): Boolean = true

    fun run(action: HotspotProbeAction, timeoutMillis: Long = 180_000): String =
        runHelper(
            "com.shilapi.xcertplay.btprobe.HotspotProbeHelper",
            listOf(action.name, context.packageName),
            timeoutMillis,
        ) { "hotspot-probe-${System.nanoTime()}.txt" }

    /** 以 root 运行本包内任意 helper（app_process + 本 APK dex classpath），读取含 RESULT: 的输出文件。 */
    fun runHelper(
        helperClass: String,
        args: List<String>,
        timeoutMillis: Long = 180_000,
        outputName: () -> String = { "root-helper-${System.nanoTime()}.txt" },
    ): String {
        val output = File(context.filesDir, outputName())
        output.delete()
        val classpath = rootClasspath()
        val command = "CLASSPATH=${quote(classpath)} /system/bin/app_process /system/bin " +
            "$helperClass ${args.joinToString(" ") { quote(it) }} ${quote(output.path)} </dev/null >/dev/null 2>&1 &"
        log("root dispatch helper=$helperClass args=${args.joinToString()} output=${output.path}")
        dispatch(command)
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                if (output.isFile && output.length() > 0) {
                    val text = runCatching { output.readText() }.getOrNull()
                    if (text != null && text.contains("RESULT:")) return text
                }
                Thread.sleep(100)
            }
            error("root helper 超时：helper=$helperClass；检查 pioneer.pfilesdoperator / SELinux / app_process classpath")
        } finally {
            output.delete()
        }
    }

    /** 以 root 执行一条原始命令，输出重定向到文件并轮询（供 C 宿主二进制兜底使用）。 */
    fun runShell(command: String, timeoutMillis: Long = 60_000): String {
        val output = File(context.filesDir, "root-shell-${System.nanoTime()}.txt")
        output.delete()
        dispatch("$command > ${quote(output.path)} 2>&1")
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                if (output.isFile && output.length() > 0) {
                    val text = runCatching { output.readText() }.getOrNull()
                    if (text != null && text.contains("RESULT:")) return text
                }
                Thread.sleep(100)
            }
            error("root shell 超时：$command")
        } finally {
            output.delete()
        }
    }

    // 走 DiPlay 自己的 root 进程（PioneerRootSession），不再依赖 system_server 的 pfilesdoperator。
    private fun dispatch(command: String) {
        // request() 失败会抛异常；成功时返回 result 载荷（无需再校验 completion）。
        com.shilapi.xcertplay.pioneer.PioneerRootSession.request(
            context.applicationContext, "PROBE",
            org.json.JSONObject().put("action", "SHELL").put("command", command),
            60_000,
        )
    }

    /**
     * app_process only opens classes.dex from an APK path. The probe APK is multidex and the
     * helper may land in classes4.dex, so extract every dex and put all of them on CLASSPATH.
     */
    private fun rootClasspath(): String {
        val apk = File(context.applicationInfo.sourceDir)
        val directory = File(context.filesDir, "root-dex-${apk.lastModified()}-${apk.length()}").apply { mkdirs() }
        // 清理历史版本遗留的 dex 目录，避免 /data 被占满（根源修复）。
        runCatching {
            context.filesDir.listFiles().orEmpty()
                .filter { it.name.startsWith("root-dex-") && it.isDirectory && it.name != directory.name }
                .forEach { it.deleteRecursively() }
        }
        if (!context.assets.list("")!!.contains("hotspot-helper.dex")) {
            val dexFiles = mutableListOf<File>()
            ZipFile(apk).use { zip ->
                zip.entries().asSequence().filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                    .sortedBy { it.name }.forEach { entry ->
                        val dex = File(directory, entry.name)
                        if (!dex.isFile) zip.getInputStream(entry).use { input -> dex.outputStream().use { input.copyTo(it) } }
                        dexFiles += dex
                    }
            }
            return dexFiles.joinToString(":") { it.path }
        }
        val target = File(directory, "hotspot-helper.dex")
        if (!target.isFile) {
            val temporary = File(directory, "hotspot-helper.tmp")
            context.assets.open("hotspot-helper.dex").use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            check(temporary.renameTo(target)) { "helper dex publish failed" }
        }
        return target.path
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
