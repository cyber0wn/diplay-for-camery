package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Capture event time on the caller; one bounded, batched writer owns report files. */
internal class ProbeReport(
    context: Context,
    fileName: String = "reports/bluetooth-negotiation.txt",
    externalName: String = "bluetooth-negotiation.txt",
) {
    val file = File(context.filesDir, fileName)
    private val state = synchronized(states) {
        states[file.absolutePath] ?: State(file,
            context.getExternalFilesDir(null)?.let { File(it, externalName) }).also { states[file.absolutePath] = it }
    }
    private val timestamps = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    }

    fun read(): String = state.read()
    fun clear() = state.clear()

    // Sharing uses an immutable memory snapshot, never a file being appended or reset.
    fun exportSnapshot(): File {
        val snapshot = read()
        val directory = checkNotNull(file.parentFile).apply { mkdirs() }
        return File.createTempFile("bluetooth-negotiation-", ".txt", directory).also {
            it.writeText(snapshot)
        }
    }

    fun append(message: String): String {
        val mono = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val entry = "\n[${timestamps.get()!!.format(Date(wall))} monoMs=$mono] $message\n"
        val content = state.append(entry)
        // Test completion is outside the measured connection establishment path.
        if ((message.startsWith("TEST_RESULT ") || message.startsWith("TEST_ERROR ")) &&
            Looper.myLooper() != Looper.getMainLooper()) state.flush(1_000)
        return content
    }

    private class State(file: File, externalFile: File?) {
        private val lock = Object()
        private val store = ProbeReportStore(file)
        private val external = externalFile?.let { ProbeReportStore(it) }
        private var content = store.read()
        private val pending = ArrayDeque<String>()
        private var pendingChars = 0
        private var replacement: String? = null
        private var revision = 0L
        private var persisted = 0L
        private var scheduled = false
        private var failures = 0
        private var mirrorPending: String? = null
        private var mirrorScheduled = false

        fun read(): String = synchronized(lock) { content }

        fun clear() = synchronized(lock) {
            content = ""
            replacement = ""
            pending.clear(); pendingChars = 0
            revision++
            scheduleLocked()
        }

        fun append(entry: String): String = synchronized(lock) {
            content = (content + entry).takeLast(DISPLAY_CHARACTERS)
            revision++
            if (replacement != null) replacement = content
            else if (pendingChars + entry.length > MAX_PENDING_CHARACTERS) {
                // A stalled disk must not accumulate unbounded tasks or block iAP2.
                content = (content + "\nREPORT_QUEUE_COMPACTED pendingLimit=$MAX_PENDING_CHARACTERS\n")
                    .takeLast(DISPLAY_CHARACTERS)
                replacement = content
                pending.clear(); pendingChars = 0
            } else {
                pending.addLast(entry); pendingChars += entry.length
            }
            scheduleLocked()
            content
        }

        private fun scheduleLocked(delayMs: Long = 25) {
            if (scheduled) return
            scheduled = true
            writer.schedule({ drain() }, delayMs, TimeUnit.MILLISECONDS)
        }

        private fun drain() {
            val text: String
            val replace: Boolean
            val through: Long
            synchronized(lock) {
                through = revision
                replace = replacement != null
                text = replacement ?: buildString { while (pending.isNotEmpty()) append(pending.removeFirst()) }
                replacement = null; pendingChars = 0
            }
            var failed = false
            try {
                if (replace) store.replaceContent(text) else if (text.isNotEmpty()) store.append(text)
                mirror(store.read())
                synchronized(lock) { persisted = maxOf(persisted, through); failures = 0 }
            } catch (_: Exception) {
                failed = true
                synchronized(lock) {
                    // Recover a possibly partial write with an atomic snapshot, not append replay.
                    replacement = content
                    pending.clear(); pendingChars = 0
                    failures++
                }
            } finally {
                synchronized(lock) {
                    scheduled = false
                    lock.notifyAll()
                    if ((replacement != null || pending.isNotEmpty()) && (!failed || failures <= 3))
                        scheduleLocked(if (failed) 250L * failures else 25)
                }
            }
        }

        private fun mirror(snapshot: String) = synchronized(lock) {
            if (external == null) return@synchronized
            mirrorPending = snapshot
            scheduleMirrorLocked()
        }

        private fun scheduleMirrorLocked() {
            if (mirrorScheduled) return
            mirrorScheduled = true
            // A slow/unmounted external volume must not hold up internal evidence.
            mirrorWriter.schedule({
                val snapshot = synchronized(lock) { mirrorPending.also { mirrorPending = null } }
                try { if (snapshot != null) external?.replaceContent(snapshot) }
                catch (_: Exception) { /* Internal report remains the authoritative copy. */ }
                finally {
                    synchronized(lock) {
                        mirrorScheduled = false
                        if (mirrorPending != null) scheduleMirrorLocked()
                    }
                }
            }, 1_000, TimeUnit.MILLISECONDS)
        }

        fun flush(timeoutMs: Long): Boolean = synchronized(lock) {
            val target = revision
            if (persisted >= target) return@synchronized true
            scheduleLocked(0)
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (persisted < target) {
                val left = until - System.nanoTime()
                if (left <= 0) return@synchronized false
                try { lock.wait(maxOf(1, TimeUnit.NANOSECONDS.toMillis(left))) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); return@synchronized false }
            }
            true
        }
    }

    companion object {
        private const val DISPLAY_CHARACTERS = 131_072
        private const val MAX_PENDING_CHARACTERS = 262_144
        // At most one queued task per report, rather than one per protocol frame.
        private val writer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "probe-report-writer").apply { isDaemon = true }
        }
        private val mirrorWriter = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "probe-report-mirror").apply { isDaemon = true }
        }
        private val states = ConcurrentHashMap<String, State>()
    }
}
