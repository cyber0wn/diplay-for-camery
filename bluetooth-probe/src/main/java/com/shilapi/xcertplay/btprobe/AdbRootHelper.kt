package com.shilapi.xcertplay.btprobe

import android.os.Process
import java.io.File

/**
 * Root 兜底：以 uid 0 执行与调试页相同的 ADB 开关调用
 * （DebugModeServiceProxy.setADBonUSB + DataManager.SetDataInfo），
 * 以及 status 模式读取真实状态（sys.usb.state + DataManager 持久值）。
 * 经 RootCommand（pioneer.pfilesdoperator）以 app_process 启动。
 */
object AdbRootHelper {
    private const val ADB_KEY = "9##1#1#FAL#ADB_ON_USB_DEBUG"

    @JvmStatic
    fun main(args: Array<String>) {
        val lines = mutableListOf<String>()
        val log: (String) -> Unit = { lines += it }
        val output = args.getOrNull(2)?.let(::File)
        try {
            check(Process.myUid() == 0) { "helper is not root: uid=${Process.myUid()}" }
            check(output != null) { "missing output file" }
            when (args.getOrNull(0)) {
                "on", "off" -> {
                    val on = args[0] == "on"
                    log("uid=${Process.myUid()} pid=${Process.myPid()} action=ADB_${if (on) "ON" else "OFF"}")
                    runCatching { PlatformCalls.setADBonUSB(on) }
                        .fold(
                            onSuccess = { log("setADBonUSB(${if (on) 1 else 0}) -> 成功") },
                            onFailure = { log("setADBonUSB -> 失败: ${it.javaClass.simpleName}: ${it.message}") },
                        )
                    runCatching { dataManagerSetAdb(on) }
                        .fold(
                            onSuccess = { log("DataManager.SetDataInfo -> 成功") },
                            onFailure = { log("DataManager.SetDataInfo -> 失败: ${it.javaClass.simpleName}: ${it.message}") },
                        )
                    lines += "RESULT: root ADB ${if (on) "ON" else "OFF"} 完成"
                }
                "status" -> {
                    val usbState = runCatching {
                        Class.forName("android.os.SystemProperties")
                            .getMethod("get", String::class.java)
                            .invoke(null, "sys.usb.state") as String
                    }.getOrElse { "unreadable" }
                    val persisted = runCatching { dataManagerGetAdb() }.getOrNull()
                    lines += "RESULT: usbState=$usbState persistedAdb=${persisted ?: "unreadable"}"
                }
                else -> error("usage: AdbRootHelper on|off|status <package> <output>")
            }
        } catch (failure: Throwable) {
            lines += "RESULT: root ADB helper 失败: ${failure.javaClass.simpleName}: ${failure.message}"
        } finally {
            output?.writeText(lines.joinToString("\n"))
        }
    }

    private fun dataManagerSetAdb(on: Boolean) {
        val dm = Class.forName("jp.pioneer.ceam.DataManager.DataManager")
            .getMethod("getInstance").invoke(null)
        val bytes = byteArrayOf(if (on) 1 else 0)
        dm.javaClass.getMethod("SetDataInfo", String::class.java, ByteArray::class.java, Int::class.java)
            .invoke(dm, ADB_KEY, bytes, 1)
    }

    private fun dataManagerGetAdb(): Boolean? {
        val dm = Class.forName("jp.pioneer.ceam.DataManager.DataManager")
            .getMethod("getInstance").invoke(null)
        val bytes = byteArrayOf(0)
        val get = dm.javaClass.getMethod("GetDataInfo", String::class.java, ByteArray::class.java, Int::class.java)
        val result = get.invoke(dm, ADB_KEY, bytes, 1) as Int
        return if (result != 0) null else bytes[0] != 0.toByte()
    }
}
