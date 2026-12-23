package com.shilapi.xcertplay.btprobe

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 车载 MFi 认证芯片（I2C 协处理器）探测：
 * 通过固件自身 libiPodAuth_dio.so 的公开 API 读取芯片信息。
 * 先在应用进程内直跑 C 宿主；失败（如 SELinux 拒绝 /dev/i2c-1）自动转 root 重跑。
 */
object IapAuthChipProbe {
    private const val ASSET = "iap-auth-chip-host"

    fun run(context: Context, log: (String) -> Unit): String = buildString {
        appendLine("== 车机 MFi 认证芯片测试（I2C） ==")
        val binary = File(context.filesDir, ASSET)
        runCatching {
            if (!binary.isFile) {
                context.assets.open(ASSET).use { input -> binary.outputStream().use { input.copyTo(it) } }
                binary.setExecutable(true)
            }
        }.onFailure {
            appendLine("宿主解压失败: ${it.message}")
            return@buildString
        }
        appendLine("--- 应用进程内直跑 ---")
        val direct = runBinary(binary)
        appendLine(direct)
        if (!direct.contains("CHIP_OK")) {
            appendLine("--- root 兜底 ---")
            if (RootCommand(context, log).available()) {
                val result = runCatching {
                    RootCommand(context, log).runShell(quote(binary.path), 60_000)
                }.getOrElse { "root 执行失败: ${it.message}" }
                appendLine(result)
            } else {
                appendLine("root 通路不可用（pioneer.pfilesdoperator 不存在）")
            }
        }
        appendLine("判定：CHIP_OK=芯片在 I2C 上可读；CHIP_FAIL=不可达（SELinux/驱动/硬件）；sign_symbols=签名 API 符号齐全度")
    }

    /** 最近一次芯片探测结果（供 UI / probe-cmd 查询）。 */
    fun lastResult(context: Context): String =
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .getString("last_chip_result", "") ?: ""

    fun saveResult(context: Context, text: String) {
        context.getSharedPreferences("carplay-channel-probe", Context.MODE_PRIVATE)
            .edit().putString("last_chip_result", text).apply()
    }

    /** 芯片是否可读（CHIP_OK）。 */
    fun chipOk(result: String): Boolean = result.contains("CHIP_OK")

    private fun runBinary(binary: File): String = runCatching {
        val process = ProcessBuilder(binary.path).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        // API 25 无 waitFor(timeout)：退出轮询 + 超时强杀。
        val deadline = System.currentTimeMillis() + 10_000
        var exited = false
        while (System.currentTimeMillis() < deadline) {
            try {
                process.exitValue()
                exited = true
                break
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(100)
            }
        }
        if (!exited) {
            process.destroy()
            text + "\n(宿主超时被终止)"
        } else text
    }.getOrElse { "宿主执行失败: ${it.javaClass.simpleName}: ${it.message}" }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
