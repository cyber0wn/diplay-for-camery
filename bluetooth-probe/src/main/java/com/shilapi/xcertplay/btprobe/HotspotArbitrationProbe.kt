package com.shilapi.xcertplay.btprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException

/**
 * Phase 3 热点仲裁验证：
 * 1) 锁持有者诊断（pioneer-hotspot-*.lock 为 DiPlay 内部锁文件，固件 grep 零引用——仅诊断用，不参与仲裁）；
 * 2) AP 状态机监听（标准 WIFI_AP_STATE_CHANGED + Pioneer AP_STA_CONNECT_CHANGED/EXTEND_ACTION_*，
 *    广播制才是系统侧真正的协调协议）；
 * 3) 框架入口（WifiManager.setWifiApEnabled）与 root 直启的对比。
 */
object HotspotArbitrationProbe {

    const val ACTION_AP_STA_CONNECT_CHANGED = "jp.pioneer.ceam.AP_STA_CONNECT_CHANGED"
    const val ACTION_EXTEND_SUSPEND = "jp.pioneer.ceam.EXTEND_ACTION_SUSPEND"
    const val ACTION_EXTEND_RESUME = "jp.pioneer.ceam.EXTEND_ACTION_RESUME"

    @Volatile var lastSequenceReady = false
        set(value) {
            field = value
            if (!value) revokeReceiverPreparation()
        }

    // A process-local permission to prepare a passive receiver, never a hotspot controller.
    // Only a completed native gate plus independent 5GHz proof can issue it. A new
    // sequence or recovery revokes it so old receiver resources cannot be published.
    internal data class ReceiverPreparationState(val generation: Any = Any(), val token: Any? = null)
    private var receiverPreparationState = ReceiverPreparationState()

    @Synchronized internal fun receiverPreparationSnapshot(): ReceiverPreparationState = receiverPreparationState

    @Synchronized internal fun allowReceiverPreparation(generation: Any): Boolean {
        if (!bootSequenceRunning.get() || receiverPreparationState.generation !== generation) return false
        receiverPreparationState = receiverPreparationState.copy(token = Any())
        return true
    }

    @Synchronized internal fun revokeReceiverPreparation() {
        // Rotate even without a token: an already-running audit may otherwise grant one late.
        receiverPreparationState = ReceiverPreparationState()
    }

    @Synchronized internal fun receiverPreparationCurrent(state: ReceiverPreparationState, requireReady: Boolean): Boolean =
        receiverPreparationState.generation === state.generation &&
            (state.token == null || receiverPreparationState.token === state.token) &&
            (!requireReady || (lastSequenceReady && !bootSequenceRunning.get()))

    private val bootSequenceRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 进程级单飞：热点启动序列同一时刻只允许一个执行者（boot 循环 / Activity 自动连接 / 远程触发）。 */
    fun tryAcquireBootSequence(): Boolean {
        if (!bootSequenceRunning.compareAndSet(false, true)) return false
        lastSequenceReady = false
        return true
    }

    fun bootSequenceRunning(): Boolean = bootSequenceRunning.get()

    fun releaseBootSequence() {
        if (!lastSequenceReady) revokeReceiverPreparation()
        bootSequenceRunning.set(false)
    }

    private val lockNames = listOf(
        "pioneer-hotspot-helper.lock",
        "pioneer-hotspot-command.lock",
        "pioneer-wireless-hotspot.lock",
    )

    /** 检查 filesDir 下 OEM 热点锁文件的持有状态，以及周边 running/cancel 标识。 */
    fun lockHolders(context: Context): String = buildString {
        appendLine("== 热点锁持有者（filesDir） ==")
        val dir = context.filesDir
        lockNames.forEach { name ->
            val file = File(dir, name)
            if (!file.exists()) {
                appendLine("$name: 不存在")
                return@forEach
            }
            val status = tryLockStatus(file)
            appendLine("$name: 存在，$status")
        }
        val related = dir.listFiles().orEmpty()
            .filter { it.name.contains("hotspot") && (it.name.endsWith(".running") || it.name.endsWith(".cancel") || it.name.endsWith(".ready") || it.name.endsWith(".go")) }
        if (related.isEmpty()) {
            appendLine("周边标识文件：无")
        } else {
            related.forEach {
                val content = runCatching { it.readText().trim().take(200) }.getOrElse { "不可读" }
                appendLine("${it.name}: $content")
            }
        }
    }

    private fun tryLockStatus(file: File): String {
        return runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                val channel = raf.channel
                try {
                    val lock = channel.tryLock()
                    if (lock == null) {
                        "被其他进程持有"
                    } else {
                        lock.release()
                        "空闲"
                    }
                } catch (overlap: OverlappingFileLockException) {
                    "本进程持有"
                } finally {
                    channel.close()
                }
            }
        }.getOrElse { "状态读取失败: ${it.javaClass.simpleName}" }
    }

    /** 当前 AP 状态（反射 getWifiApState）。 */
    fun apState(context: Context): Int? = runCatching {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val method = wifi.javaClass.getMethod("getWifiApState")
        method.invoke(wifi) as Int
    }.getOrNull()

    /** 竞争取证快照：AP 状态 + WiFi 开关状态 + STA 当前连接（判断是否有人在切模式）。 */
    fun wifiMoment(context: Context): String {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiState = when (wifi.wifiState) {
            0 -> "DISABLING"
            1 -> "DISABLED"
            2 -> "ENABLING"
            3 -> "ENABLED"
            else -> "value=${wifi.wifiState}"
        }
        val sta = runCatching { wifi.connectionInfo?.ssid ?: "无连接" }.getOrElse { "读取失败" }
        return "AP=${apStateName(apState(context))} | WiFi=$wifiState | STA=$sta"
    }

    /** 轮询等待 AP 进入 ENABLED(13)，记录状态迁移；超时返回 false（以状态机为准，非盲等）。 */
    fun waitApEnabled(context: Context, timeoutMs: Long, log: (String) -> Unit): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var last: Int? = -1
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val s = apState(context)
            if (s != last) {
                log("等待 AP 就绪：${apStateName(s)}")
                last = s
            }
            if (s == 13) return true
            Thread.sleep(2000)
        }
        log("等待 AP 就绪超时（最后状态=${apStateName(apState(context))}）")
        return false
    }

    /**
     * 等待 AP 状态机落定：DISABLING(10)/ENABLING(12) 中间态期间不返回。
     * 落定态 = DISABLED(11) / ENABLED(13) / FAILED(14)（14 为终态，由 START 内部做 STOP→START 恢复）。
     * 超时返回 null。
     */
    fun awaitApSettled(context: Context, timeoutMs: Long, log: (String) -> Unit): Int? {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var last: Int? = -1
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val s = apState(context)
            if (s != last) {
                log("AP 状态机：${apStateName(s)}")
                last = s
            }
            if (s == 11 || s == 13 || s == 14) return s
            Thread.sleep(2000)
        }
        log("AP 状态机落定超时（最后状态=${apStateName(apState(context))}）")
        return null
    }

    /**
     * 等待"静默期"：状态连续 quietSamples 次采样（每次 2s）无迁移。
     * 用途：开机早期系统自己也会尝试起 AP（实测 11→12→14 失败序列），
     * 探针若同时 startTethering 会与系统并发竞争导致失败——先等系统尝试跑完再动作。
     */
    fun awaitApQuiet(context: Context, timeoutMs: Long, quietSamples: Int = 3, log: (String) -> Unit): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var last: Int? = -1
        var quiet = 0
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val s = apState(context)
            if (s != last) {
                if (last != -1) log("AP 状态机：${apStateName(s)}（静默中断）")
                last = s
                quiet = 0
            } else {
                quiet++
                if (quiet >= quietSamples) {
                    log("AP 状态机静默期达成（${apStateName(s)} × $quiet 次采样）")
                    return true
                }
            }
            Thread.sleep(2000)
        }
        log("AP 静默期超时（最后状态=${apStateName(apState(context))}）")
        return false
    }

    fun apStateName(state: Int?): String = when (state) {
        10 -> "DISABLING(10)"
        11 -> "DISABLED(11)"
        12 -> "ENABLING(12)"
        13 -> "ENABLED(13)"
        14 -> "FAILED(14)"
        null -> "不可读"
        else -> "value=$state"
    }

    /** 注册 AP 状态机监听，返回注销句柄；事件回调到 onEvent。 */
    fun startMonitor(context: Context, onEvent: (String) -> Unit): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val extras = runCatching {
                    intent.extras?.keySet()?.joinToString { "$it=${intent.extras?.get(it)}" } ?: "无"
                }.getOrElse { "extras 解码失败" }
                onEvent("AP_EVENT ${intent.action} apState=${apStateName(apState(ctx))} extras=$extras")
            }
        }
        val filter = IntentFilter().apply {
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            addAction("android.net.wifi.WIFI_STATE_CHANGED")
            addAction(ACTION_AP_STA_CONNECT_CHANGED)
            addAction(ACTION_EXTEND_SUSPEND)
            addAction(ACTION_EXTEND_RESUME)
        }
        context.registerReceiver(receiver, filter)
        onEvent("AP 状态监听已开启（${filter.countActions()} 种 action）")
        return AutoCloseable { runCatching { context.unregisterReceiver(receiver) } }
    }

    /** 框架入口启动/停止 AP（反射 setWifiApEnabled）。 */
    fun frameworkAp(context: Context, enable: Boolean, log: (String) -> Unit): String {
        check(!ChannelProbes.isSystemApStrategy(ChannelProbes.bootStrategy(context))) {
            "系统自启AP验证中，禁止框架起停热点；请先切回旧策略"
        }
        val started = android.os.SystemClock.elapsedRealtime()
        return runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val configClass = Class.forName("android.net.wifi.WifiConfiguration")
            val method = wifi.javaClass.getMethod("setWifiApEnabled", configClass, java.lang.Boolean.TYPE)
            val config = configClass.getConstructor().newInstance()
            log("框架入口 setWifiApEnabled(SSID=自动, enable=$enable)")
            val result = method.invoke(wifi, config, enable)
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            "框架入口 ${if (enable) "启动" else "停止"} AP -> 返回=$result 耗时=${elapsed}ms"
        }.getOrElse {
            "框架入口 ${if (enable) "启动" else "停止"} AP 失败: ${it.javaClass.simpleName}: ${it.message}"
        }
    }

    /** root 直启/直停（走 DiPlay root 进程，与 DiPlay 使用模式对齐）。 */
    fun rootAp(context: Context, start: Boolean, log: (String) -> Unit): String {
        val started = android.os.SystemClock.elapsedRealtime()
        val result = runCatching {
            if (start) DiPlayRoot.start(context, log) else DiPlayRoot.stop(context, log)
        }.getOrElse { "root ${if (start) "启动" else "停止"} AP 失败: ${it.javaClass.simpleName}: ${it.message}" }
        val elapsed = android.os.SystemClock.elapsedRealtime() - started
        return "root ${if (start) "启动" else "停止"} AP -> 耗时=${elapsed}ms\n$result"
    }

    /**
     * 对比测试：框架启动 → 状态 → 框架停止 → root 启动 → 状态 → root 停止。
     * 两种方式各采样 AP 状态，观察排队/冲突行为差异。
     */
    fun compareStart(context: Context, log: (String) -> Unit): String = buildString {
        appendLine("== AP 启动方式对比（先框架后 root） ==")
        appendLine("初始 AP 状态 = ${apStateName(apState(context))}")
        appendLine(frameworkAp(context, true, log))
        Thread.sleep(3000)
        appendLine("框架启动后 AP 状态 = ${apStateName(apState(context))}")
        appendLine(frameworkAp(context, false, log))
        Thread.sleep(3000)
        appendLine("框架停止后 AP 状态 = ${apStateName(apState(context))}")
        appendLine(rootAp(context, true, log))
        Thread.sleep(3000)
        appendLine("root 启动后 AP 状态 = ${apStateName(apState(context))}")
        appendLine(rootAp(context, false, log))
        Thread.sleep(3000)
        appendLine("root 停止后 AP 状态 = ${apStateName(apState(context))}")
    }
}
