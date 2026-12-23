package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 通道探针日志：logcat + filesDir/carplay-channel-probe.log（1MB 轮转）。 */
object ChannelProbeLog {
    private const val TAG = "CarPlayChannelProbe"
    private const val MAX_BYTES = 1024 * 1024L
    private val time = { SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) }

    @Synchronized
    fun log(context: Context, message: String) {
        val line = "${time()} monoMs=${android.os.SystemClock.elapsedRealtime()} $message"
        Log.i(TAG, message)
        runCatching {
            val file = File(context.filesDir, "carplay-channel-probe.log")
            file.parentFile?.mkdirs()
            if (file.length() > MAX_BYTES) {
                File(context.filesDir, "carplay-channel-probe-previous.log").delete()
                file.renameTo(File(context.filesDir, "carplay-channel-probe-previous.log"))
            }
            file.appendText("$line\n")
        }
    }

    fun logFile(context: Context): File = File(context.filesDir, "carplay-channel-probe.log")
}
