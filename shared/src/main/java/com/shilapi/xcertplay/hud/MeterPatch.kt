package com.shilapi.xcertplay.hud

import android.content.Context
import com.shilapi.xcertplay.pioneer.PioneerRootSession
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * In-memory 0152 meter enhancement.
 *
 * The bundled patcher rejects firmware outside its verified whitelist, so an unsupported unit fails
 * closed. Every apply is a no-persist ptrace change in MeterServer's process and is re-applied after
 * MeterServer restarts; navigation never triggers a revert.
 */
object MeterPatch {
    private const val PREFS = "camry_outputs"
    private const val KEY_ENABLED = "meter_carplay_enhanced"
    private const val KEY_ICON = "meter_carplay_mode_icon"
    private const val ASSET_BIN = "pioneer_meter_patch/pioneer-meter-patch"
    private const val BIN_NAME = "pioneer-meter-patch"
    private const val OUT_NAME = "meter_patch_out.txt"
    private const val LOG_NAME = "meter_patch_log.txt"
    private const val PID_NAME = "meter_patch_pid.txt"
    private const val MAX_FAILURES = 3
    private const val WAIT_ITERATIONS = 75
    private const val WAIT_SLEEP_MS = 80L
    private const val WRITE_LOG_THROTTLE_MS = 1_500L

    const val ICON_NONE = "none"
    const val ICON_IQT = "0x10"
    const val ICON_IPOD = "0x09"
    const val ICON_MUSIC = "music"
    val iconValues: List<String> = listOf(ICON_NONE, ICON_IQT, ICON_IPOD, ICON_MUSIC)

    private val lock = Any()
    @Volatile private var app: Context? = null
    @Volatile private var executor: ScheduledThreadPoolExecutor? = null
    @Volatile private var appliedIcon: String? = null
    @Volatile private var navActive = false
    @Volatile private var busy = false
    @Volatile private var failures = 0
    @Volatile private var giveUp = false
    @Volatile private var initialized = false
    @Volatile private var lastApplyAtMs = 0L
    @Volatile private var lastWrittenLog = ""
    @Volatile private var lastWrittenLogAtMs = 0L
    @Volatile private var pendingIcon: String? = null

    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        val first: Boolean
        synchronized(lock) {
            app = appContext
            if (executor == null) {
                executor = ScheduledThreadPoolExecutor(1) { task ->
                    Thread(task, "diplay-meter-patch").apply { isDaemon = true }
                }.apply { removeOnCancelPolicy = true }
            }
            first = !initialized
            initialized = true
        }
        if (!first) return
        val icon = readIconRaw(appContext)
        DiPlayHudDiag.emit(
            "meterpatch init enabled=${enabled(appContext)} icon=$icon token=${binaryToken(icon)} " +
                "expected_icon=${expectedIconHex(icon)} asset=${describeAsset(appContext)}",
        )
        DiPlayHudDiag.emit(
            "meterpatch icon_map=0x09->0x09,M->0x0d keep_on_nav=true source_name=CarPlay " +
                "icons=none,0x10,0x09,music(0x0d)",
        )
        if (enabled(appContext)) scheduleApply("init", 1_200)
    }

    fun enabled(context: Context?): Boolean {
        val ctx = context ?: return false
        return (ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun modeIcon(context: Context?): String {
        val ctx = context ?: return ICON_IQT
        return normalizeIcon(
            (ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ICON, ICON_IQT),
        )
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        init(context)
        val appContext = context.applicationContext ?: context
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        synchronized(lock) {
            app = appContext
            failures = 0
            giveUp = false
            lastApplyAtMs = 0
        }
        val icon = readIconRaw(appContext)
        DiPlayHudDiag.emit(
            "meterpatch set_enabled enabled=$enabled icon=$icon token=${binaryToken(icon)} " +
                "expected_icon=${expectedIconHex(icon)}",
        )
        if (enabled) scheduleApply("user_enable", 150) else scheduleRevert("user_disable", 100)
    }

    fun setModeIcon(context: Context, value: String?) {
        init(context)
        val appContext = context.applicationContext ?: context
        val icon = normalizeIcon(value)
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ICON, icon).apply()
        synchronized(lock) {
            app = appContext
            failures = 0
            giveUp = false
            lastApplyAtMs = 0
        }
        DiPlayHudDiag.emit(
            "meterpatch set_icon icon=$icon token=${binaryToken(icon)} " +
                "expected_icon=${expectedIconHex(icon)} enabled=${enabled(appContext)}",
        )
        if (enabled(appContext)) scheduleApply("user_icon", 150)
    }

    /** Called at the start of every IQT publish so an icon preference change or service restart heals. */
    fun onMeterWritten() {
        val context = app ?: return
        if (!enabled(context)) return
        val icon = readIconRaw(context)
        if (icon == appliedIcon) return
        val now = System.currentTimeMillis()
        if (now - lastApplyAtMs < 600) return
        if (icon != lastWrittenLog || now - lastWrittenLogAtMs > WRITE_LOG_THROTTLE_MS) {
            lastWrittenLog = icon
            lastWrittenLogAtMs = now
            DiPlayHudDiag.emit(
                "meterpatch on_meter_written enabled=true icon=$icon applied=$appliedIcon " +
                    "busy=$busy failures=$failures giveUp=$giveUp nav=$navActive",
            )
        }
        if (!giveUp) scheduleApply("meter_written", 120)
    }

    fun onNavigationActive() {
        if (navActive) return
        navActive = true
        val context = app
        DiPlayHudDiag.emit(
            "meterpatch nav_active keep_patch=true enabled=${context != null && enabled(context)} " +
                "applied=$appliedIcon",
        )
    }

    fun onNavigationInactive() {
        if (!navActive) return
        navActive = false
        val context = app
        val enabled = context != null && enabled(context)
        DiPlayHudDiag.emit("meterpatch nav_inactive keep_patch=true enabled=$enabled applied=$appliedIcon")
        if (enabled && appliedIcon == null) {
            synchronized(lock) {
                failures = 0
                giveUp = false
            }
            scheduleApply("nav_inactive_self_heal", 200)
        }
    }

    fun sourceName(): String = "CarPlay"

    fun skipSourceName(): Boolean = false

    private fun readIconRaw(context: Context): String = modeIcon(context)

    internal fun normalizeIcon(value: String?): String = when (value) {
        ICON_IPOD, "9" -> ICON_IPOD
        ICON_MUSIC, "0x0d", "13" -> ICON_MUSIC
        ICON_NONE, "0x00", "0" -> ICON_NONE
        else -> ICON_IQT
    }

    internal fun binaryToken(icon: String): String = when (icon) {
        ICON_IPOD -> ICON_IPOD
        ICON_MUSIC -> "M"
        ICON_NONE -> "0x00"
        else -> ICON_IQT
    }

    internal fun expectedIconHex(icon: String): String = when (icon) {
        ICON_IPOD -> ICON_IPOD
        ICON_MUSIC -> "0x0d"
        ICON_NONE -> "0x00"
        else -> ICON_IQT
    }

    private fun scheduleApply(reason: String, delayMs: Long) {
        val scheduler = executor ?: return
        runCatching {
            scheduler.schedule({ applyTask(reason) }, delayMs, TimeUnit.MILLISECONDS)
        }.onFailure { DiPlayHudDiag.emit("meterpatch schedule_apply_failed reason=$reason error=$it") }
    }

    private fun scheduleRevert(reason: String, delayMs: Long) {
        val scheduler = executor ?: return
        runCatching {
            scheduler.schedule({ revertTask(reason) }, delayMs, TimeUnit.MILLISECONDS)
        }.onFailure { DiPlayHudDiag.emit("meterpatch schedule_revert_failed reason=$reason error=$it") }
    }

    private fun applyTask(reason: String) {
        val context = app ?: return
        val icon = readIconRaw(context)
        if (!enabled(context)) {
            DiPlayHudDiag.emit("meterpatch apply_skip reason=$reason why=disabled icon=$icon")
            return
        }
        synchronized(lock) {
            if (busy) {
                pendingIcon = icon
                DiPlayHudDiag.emit("meterpatch apply_defer reason=$reason busy=true icon=$icon")
                scheduleApply("${reason}_busy_retry", 300)
                return
            }
            busy = true
            pendingIcon = null
            lastApplyAtMs = System.currentTimeMillis()
        }
        try {
            val token = binaryToken(icon)
            val executable = prepareExecutable(context)
            if (executable == null) {
                handleFailure(context, "apply", icon, "ERR reason=ASSET_MISSING")
            } else {
                val raw = runPatch(context, executable, "apply", token)
                DiPlayHudDiag.emit(
                    "meterpatch apply_result reason=$reason icon=$icon token=$token " +
                        "expected_icon=${expectedIconHex(icon)} status=${extractStatus(raw)} raw=[${oneLine(raw)}]",
                )
                if (isOk(raw)) {
                    appliedIcon = icon
                    synchronized(lock) {
                        failures = 0
                        giveUp = false
                    }
                    DiPlayHudDiag.emit(
                        "meterpatch applied icon=$icon expected_icon=${expectedIconHex(icon)} " +
                            "status=${extractStatus(raw)} nav=$navActive keep_on_nav=true",
                    )
                    refreshMeter("apply_$icon")
                } else {
                    handleFailure(context, "apply", icon, raw)
                }
            }
        } catch (error: Throwable) {
            DiPlayHudDiag.emit("meterpatch apply_exception icon=$icon ${describeThrowable(error)}")
            handleFailure(context, "apply", icon, "ERR reason=EXCEPTION ${describeThrowable(error)}")
        } finally {
            val again = synchronized(lock) {
                busy = false
                val pending = pendingIcon
                pendingIcon = null
                pending != null && pending != icon && enabled(context)
            }
            if (again) scheduleApply("pending_icon", 150)
        }
    }

    private fun revertTask(reason: String) {
        val context = app ?: return
        if (enabled(context)) {
            DiPlayHudDiag.emit("meterpatch revert_skip reason=$reason why=still_enabled")
            return
        }
        synchronized(lock) {
            if (busy) {
                DiPlayHudDiag.emit("meterpatch revert_defer reason=$reason busy=true")
                scheduleRevert("${reason}_busy_retry", 180)
                return
            }
            busy = true
        }
        try {
            val icon = readIconRaw(context)
            val executable = prepareExecutable(context)
            if (executable == null) {
                DiPlayHudDiag.emit("meterpatch revert_result reason=$reason status=ASSET_MISSING")
            } else {
                val raw = runPatch(context, executable, "revert", null)
                DiPlayHudDiag.emit(
                    "meterpatch revert_result reason=$reason status=${extractStatus(raw)} raw=[${oneLine(raw)}]",
                )
                if (isOk(raw)) {
                    appliedIcon = null
                    synchronized(lock) {
                        failures = 0
                        giveUp = false
                    }
                    DiPlayHudDiag.emit("meterpatch reverted reason=$reason status=${extractStatus(raw)}")
                    refreshMeter("revert_$reason")
                } else {
                    DiPlayHudDiag.emit("meterpatch revert_failed reason=$reason raw=[${oneLine(raw)}]")
                }
            }
        } catch (error: Throwable) {
            DiPlayHudDiag.emit("meterpatch revert_exception reason=$reason ${describeThrowable(error)}")
        } finally {
            val applyAgain = synchronized(lock) {
                busy = false
                val pending = pendingIcon
                pendingIcon = null
                pending != null && enabled(context)
            }
            if (applyAgain) scheduleApply("after_revert", 150)
        }
    }

    private fun handleFailure(context: Context, action: String, icon: String, raw: String?) {
        val count: Int
        val stopped: Boolean
        synchronized(lock) {
            failures++
            if (failures >= MAX_FAILURES) giveUp = true
            count = failures
            stopped = giveUp
        }
        DiPlayHudDiag.emit(
            "meterpatch ${action}_failed icon=$icon failures=$count giveUp=$stopped raw=[${oneLine(raw)}]",
        )
        if (!stopped && enabled(context)) scheduleApply("retry_$count", 2_000)
    }

    private fun runPatch(context: Context, executable: File, action: String, modeIcon: String?): String {
        val filesDir = context.filesDir
        val out = File(filesDir, OUT_NAME)
        val log = File(filesDir, LOG_NAME)
        val pid = File(filesDir, PID_NAME)
        runCatching { out.delete() }
        runCatching { log.delete() }
        runCatching { pid.delete() }
        DiPlayHudDiag.emit("meterpatch exec action=$action token=$modeIcon")
        val started = System.currentTimeMillis()
        try {
            PioneerRootSession.dispatchMeterPatch(context, executable, action, modeIcon, out, log, pid)
            var pidValue = -1
            var alive = false
            repeat(WAIT_ITERATIONS) {
                readNonEmpty(out)?.let { value ->
                    DiPlayHudDiag.emit(
                        "meterpatch exec_out action=$action elapsedMs=${System.currentTimeMillis() - started} " +
                            "out=[${oneLine(value)}]",
                    )
                    return value
                }
                val currentLog = readNonEmpty(log)
                if (currentLog != null && (currentLog.contains("OK ") || currentLog.contains("ERR "))) {
                    DiPlayHudDiag.emit(
                        "meterpatch exec_log action=$action elapsedMs=${System.currentTimeMillis() - started} " +
                            "log=[${oneLine(currentLog)}]",
                    )
                    return currentLog
                }
                pidValue = readPid(pid)
                alive = pidValue > 0 && File("/proc/$pidValue").exists()
                if (pidValue > 0 && !alive && currentLog == null) {
                    Thread.sleep(120)
                    readNonEmpty(out)?.let { return it }
                    readNonEmpty(log)?.let { return it }
                    return "ERR reason=NO_OUTPUT action=$action elapsedMs=${System.currentTimeMillis() - started} " +
                        "pid=$pidValue alive=false log=[null] out=[null]"
                }
                Thread.sleep(WAIT_SLEEP_MS)
            }
            alive = pidValue > 0 && File("/proc/$pidValue").exists()
            if (alive) runCatching { PioneerRootSession.killMeterPatchProcess(context, pidValue) }
            val result = "ERR reason=${if (alive) "TIMEOUT" else "NO_OUTPUT"} action=$action " +
                "elapsedMs=${System.currentTimeMillis() - started} pid=$pidValue alive=$alive " +
                "log=[${oneLine(readText(log))}] out=[${oneLine(readText(out))}]"
            DiPlayHudDiag.emit("meterpatch exec_result action=$action $result")
            return result
        } catch (error: Throwable) {
            val detail = describeThrowable(error)
            DiPlayHudDiag.emit("meterpatch exec_dispatch_failed action=$action $detail")
            return "ERR reason=ROOT_DISPATCH_FAILED $detail"
        }
    }

    private fun refreshMeter(reason: String) {
        runCatching { com.shilapi.xcertplay.vehicle.adapters.pioneer.CeamInstrumentMediaSink.resetFailedAndForceRepublish() }
            .onSuccess { DiPlayHudDiag.emit("meterpatch refresh_meter reason=$reason ok=true") }
            .onFailure { DiPlayHudDiag.emit("meterpatch refresh_meter reason=$reason ok=false error=$it") }
    }

    internal fun extractStatus(raw: String?): String {
        if (raw == null) return "EMPTY"
        if (raw.startsWith("OK status=")) {
            val end = raw.indexOf(' ', 10)
            return if (end > 0) raw.substring(10, end) else raw.substring(3).trim()
        }
        if (!raw.startsWith("ERR reason=")) return "UNKNOWN"
        val end = raw.indexOf(' ', 11).let { if (it <= 0) minOf(raw.length, 48) else it }
        return raw.substring(11, end)
    }

    internal fun oneLine(raw: String?): String {
        if (raw == null) return "null"
        val line = raw.replace('\r', ' ').replace('\n', ' ').trim()
        return if (line.length > 220) line.substring(0, 220) + "..." else line
    }

    internal fun isOk(raw: String?): Boolean = raw != null && raw.startsWith("OK ")

    private fun describeThrowable(error: Throwable?): String {
        if (error == null) return "error=null"
        val text = StringBuilder("error=").append(error)
        var cause = error.cause
        var depth = 0
        while (cause != null && depth < 3) {
            text.append(" cause=").append(cause.javaClass.simpleName)
            if (cause.message != null) text.append(':').append(oneLine(cause.message))
            cause = cause.cause
            depth++
        }
        return text.toString()
    }

    private fun describeAsset(context: Context): String = try {
        val bytes = context.assets.open(ASSET_BIN).use { it.readBytes() }
        "size=${bytes.size} sha256=${sha256(bytes)}"
    } catch (error: Throwable) {
        "missing error=$error"
    }

    private fun prepareExecutable(context: Context): File? {
        val target = File(context.filesDir, BIN_NAME)
        return try {
            val bytes = context.assets.open(ASSET_BIN).use { it.readBytes() }
            if (bytes.isEmpty()) {
                DiPlayHudDiag.emit("meterpatch prepare asset_empty path=$ASSET_BIN")
                return null
            }
            val digest = sha256(bytes)
            val existing = if (target.isFile) runCatching { sha256(target.readBytes()) }.getOrNull() ?: "missing" else "missing"
            val copied = digest != existing
            if (copied) {
                val temp = File(context.filesDir, "$BIN_NAME.tmp")
                FileOutputStream(temp).use { it.write(bytes) }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    DiPlayHudDiag.emit("meterpatch prepare rename_failed tmp=${temp.absolutePath} target=${target.absolutePath}")
                    return null
                }
                target.setExecutable(true, false)
                target.setReadable(true, false)
            }
            DiPlayHudDiag.emit(
                "meterpatch prepare bin=${target.absolutePath} size=${target.length()} sha256=$digest " +
                    "copied=$copied canExec=${target.canExecute()}",
            )
            target
        } catch (error: Throwable) {
            DiPlayHudDiag.emit("meterpatch prepare_exception error=$error")
            null
        }
    }

    private fun readPid(file: File): Int = runCatching {
        readText(file)?.trim()?.substringBefore('\n')?.trim()?.toIntOrNull() ?: -1
    }.getOrDefault(-1)

    private fun readNonEmpty(file: File): String? = readText(file)?.trim()?.takeIf { it.isNotEmpty() }

    private fun readText(file: File): String? = runCatching {
        if (file.isFile && file.length() > 0) file.readText(Charsets.UTF_8) else null
    }.getOrNull()

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val digits = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }
}
