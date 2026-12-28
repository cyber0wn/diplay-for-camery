package com.shilapi.xcertplay.hud

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.vehicle.adapters.pioneer.CeamInstrumentMediaSink
import java.nio.charset.StandardCharsets

/**
 * Writes CarPlay Now Playing metadata into the head unit's native IMeter song channel.
 *
 * The wire protocol and timing mirror the verified Camry 0152 path: a five-second window while
 * CarPlay is visible, optional persistent refresh, and one-shot retries after a window has closed.
 * Failure is isolated to this optional channel; it never blocks CarPlay or the normal IQT writer.
 */
object ToyotaMeterSong {
    private const val PREFS = "toyota_hud"
    private const val KEY_ENABLED = "music_enabled"
    private const val KEY_PERSIST = "music_persist"
    private const val TAG = "DiPlay-MeterSong"
    private const val WINDOW_MS = 5_000L
    private const val PERSIST_TICK_MS = 2_500L
    private const val KEY_PENDING_MS = 15_000L
    private const val FAST_RETRY_DELAY_MS = 250L
    private const val FAST_RETRY_LIMIT = 5
    private const val PERSIST_DEDUP_MS = 15_000L
    private const val CARPLAY_SOURCE_ID = 300

    @Volatile private var appContext: Context? = null
    @Volatile private var meterBinder: IBinder? = null

    private val handler: Handler? by lazy {
        runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    }

    private val clearTask = Runnable { clearNow() }
    private val fastRetryTask = Runnable { retryDirect() }
    private val keyShowTask = Runnable { showNow() }
    private val persistTask = Runnable { persistTick() }

    private var closedGuard = false
    private var displayReady = false
    private var fastRetryAttempts = 0
    private var keyArtist: String? = null
    private var keyPendingUntilMs = 0L
    private var keyTitle: String? = null
    private var lastActivatedState = 0
    private var lastAlbum: String? = null
    private var lastArtist: String? = null
    private var lastDurationMs = 0L
    private var lastElapsedMs = 0L
    private var lastPlayingState = 0
    private var lastSendAt = 0L
    private var lastSentAlbum: String? = null
    private var lastSentArtist: String? = null
    private var lastSentTitle: String? = null
    private var lastTitle: String? = null
    private var npDurationMs = -1L
    private var npElapsedMs = -1L
    private var prevAlbum: String? = null
    private var prevArtist: String? = null
    private var prevDurationMs = 0L
    private var showUntilMs = 0L
    private var suppressed = false
    private var tickRunning = false
    private var warned = false

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun persistOn(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PERSIST, false)

    @Synchronized
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext ?: context
            if (lastTitle == null) {
                suppressed = true
                lastPlayingState = 0
                lastActivatedState = -1
                showUntilMs = 0
                keyPendingUntilMs = 0
                lastDurationMs = 0
                lastElapsedMs = -1
            }
            app()?.let { if (persistOn(it)) startPersistTick() }
        }
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        init(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            stopPersistTick()
            clearForce()
        } else if (persistOn(context)) {
            closedGuard = false
            suppressed = false
            showUntilMs = 0
            keyPendingUntilMs = 0
            handler?.removeCallbacks(clearTask)
            pushDirect()
            startPersistTick()
        } else {
            openWindow("setEnabled")
        }
    }

    @Synchronized
    fun setPersist(context: Context, persist: Boolean) {
        init(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PERSIST, persist).apply()
        if (!persist) {
            stopPersistTick()
            val sent = lastSentTitle
            if (sent.isNullOrEmpty()) {
                showUntilMs = 0
                keyPendingUntilMs = 0
                closedGuard = true
                suppressed = false
                return
            }
            showUntilMs = SystemClock.uptimeMillis() + WINDOW_MS
            closedGuard = true
            suppressed = false
            scheduleClear()
            return
        }
        if (enabled(context)) {
            closedGuard = false
            suppressed = false
            showUntilMs = 0
            keyPendingUntilMs = 0
            handler?.removeCallbacks(clearTask)
            pushDirect()
            startPersistTick()
        }
    }

    @Synchronized
    fun onCarPlayShown() {
        if (displayReady) return
        displayReady = true
        closedGuard = false
        val context = app() ?: return
        if (!enabled(context)) return
        if (lastTitle.isNullOrEmpty()) return
        if (persistOn(context)) {
            suppressed = false
            showUntilMs = 0
            keyPendingUntilMs = 0
            pushDirect()
            startPersistTick()
            MeterSongDiag.emit("carplay shown: persist")
            return
        }
        showUntilMs = SystemClock.uptimeMillis() + WINDOW_MS
        suppressed = false
        keyPendingUntilMs = 0
        pushDirect()
        scheduleClear()
        MeterSongDiag.emit("carplay shown: window")
    }

    @Synchronized
    fun onCarPlayHidden() {
        displayReady = false
        closedGuard = false
        MeterSongDiag.emit("carplay hidden: gate armed")
    }

    @Synchronized
    fun onNowPlaying(nowPlaying: CarPlayNowPlaying?) {
        if (nowPlaying != null) {
            val title = nowPlaying.title.orEmpty()
            val artist = nowPlaying.artist.orEmpty()
            val album = nowPlaying.album.orEmpty()
            lastPlayingState = if (nowPlaying.playing) 1 else 0
            if (title.isNotEmpty()) {
                npDurationMs = nowPlaying.durationMillis ?: -1L
                npElapsedMs = nowPlaying.elapsedMillis ?: -1L
                var newTrack = computeNewTrack(title, artist)
                if (newTrack) keyPendingUntilMs = 0
                prevDurationMs = lastDurationMs
                prevArtist = lastArtist
                prevAlbum = lastAlbum
                if (title != lastTitle) MeterSongDiag.emit("np title=", title)
                lastTitle = title
                lastArtist = artist
                lastAlbum = album
                if (npDurationMs > 0) lastDurationMs = npDurationMs else if (newTrack) lastDurationMs = 0
                if (npElapsedMs >= 0) lastElapsedMs = npElapsedMs else if (!newTrack) lastElapsedMs = -1

                if (displayReady) {
                    val context = app() ?: return
                    if (!enabled(context)) {
                        MeterSongDiag.emit("gated: music_enabled=false")
                        return
                    }
                    if (persistOn(context)) {
                        closedGuard = false
                        suppressed = false
                        showUntilMs = 0
                        keyPendingUntilMs = 0
                        MeterSongDiag.emit("onNowPlaying sending persist")
                        sendLast()
                        startPersistTick()
                        return
                    }
                    if (closedGuard) {
                        if (strongNewTrack(artist, album)) {
                            closedGuard = false
                            suppressed = false
                            newTrack = true
                        } else {
                            lastDurationMs = prevDurationMs
                            lastArtist = prevArtist
                            lastAlbum = prevAlbum
                            suppressed = true
                            MeterSongDiag.emit("gated: closed guard")
                            return
                        }
                    }
                    if (newTrack) {
                        showUntilMs = SystemClock.uptimeMillis() + WINDOW_MS
                        suppressed = false
                        MeterSongDiag.emit("window open reason=new track")
                        sendLast()
                        return
                    }
                    if (!suppressed) {
                        if (showUntilMs <= SystemClock.uptimeMillis()) {
                            showUntilMs = 0
                            suppressed = true
                            return
                        }
                        MeterSongDiag.emit("window refresh title")
                        sendLast()
                    }
                    return
                }
                MeterSongDiag.emit("gated: waiting carplay display")
                return
            }
        }
        resetSession()
    }

    @Synchronized
    fun keyShow() {
        val context = app() ?: return
        if (!enabled(context)) return
        val title = lastTitle
        if (title.isNullOrEmpty()) return
        suppressed = false
        closedGuard = false
        keyTitle = lastTitle
        keyArtist = lastArtist
        MeterSongDiag.emit("keyShow armed")
        if (persistOn(context)) {
            showUntilMs = 0
            keyPendingUntilMs = 0
            pushDirect()
            startPersistTick()
            return
        }
        val now = SystemClock.uptimeMillis()
        keyPendingUntilMs = now + KEY_PENDING_MS
        showUntilMs = now + WINDOW_MS
        pushDirect()
        scheduleClear()
    }

    @Synchronized
    fun togglePersist() {
        val context = app() ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = !prefs.getBoolean(KEY_PERSIST, false)
        prefs.edit().putBoolean(KEY_PERSIST, next).apply()
        if (next) prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        handler?.removeCallbacks(fastRetryTask)
        fastRetryAttempts = 0
        MeterSongDiag.emit("persist_cancel_retry")
        if (!next) {
            stopPersistTick()
            if (!lastSentTitle.isNullOrEmpty()) {
                showUntilMs = SystemClock.uptimeMillis() + WINDOW_MS
                closedGuard = true
                suppressed = false
                scheduleClear()
            } else {
                showUntilMs = 0
                keyPendingUntilMs = 0
                closedGuard = true
                suppressed = false
            }
        } else {
            closedGuard = false
            suppressed = false
            showUntilMs = 0
            keyPendingUntilMs = 0
            handler?.removeCallbacks(clearTask)
            pushDirect()
            startPersistTick()
        }
        MeterSongDiag.emitBool("persist toggled=", next)
    }

    @Synchronized
    fun clearNow() {
        val context = app() ?: return
        if (persistOn(context)) return
        handler?.removeCallbacks(clearTask)
        handler?.removeCallbacks(keyShowTask)
        showUntilMs = 0
        suppressed = true
        closedGuard = true
        MeterSongDiag.emit("clear card (5s window)")
        lastSentTitle = null
        lastSentArtist = null
        lastSentAlbum = null
        sendRaw("", "", "")
        CeamInstrumentMediaSink.forceRepublish()
    }

    @Synchronized
    fun showNow() {
        val context = app() ?: return
        if (!enabled(context)) return
        val title = lastTitle
        if (title.isNullOrEmpty()) return
        val remembered = keyTitle
        if (remembered == null || remembered != title) pushDirect()
    }

    @Synchronized
    private fun clearForce() {
        handler?.removeCallbacks(clearTask)
        handler?.removeCallbacks(keyShowTask)
        stopPersistTick()
        suppressed = true
        showUntilMs = 0
        keyPendingUntilMs = 0
        lastSentTitle = null
        lastSentArtist = null
        lastSentAlbum = null
        sendRaw("", "", "")
    }

    private fun computeNewTrack(title: String, artist: String): Boolean {
        val previousTitle = lastTitle
        if (previousTitle.isNullOrEmpty()) return true
        if (lastDurationMs > 0) {
            if (npDurationMs > 0 && npDurationMs != lastDurationMs) return true
            if (isElapsedJumpNewTrack(lastElapsedMs, npElapsedMs)) return true
        }
        val previousArtist = lastArtist
        if (!previousArtist.isNullOrEmpty() && artist.isNotEmpty() && artist == previousArtist) {
            return keyPendingUntilMs != 0L && SystemClock.uptimeMillis() <= keyPendingUntilMs && title != lastTitle
        }
        return true
    }

    internal fun isElapsedJumpNewTrack(previousElapsedMs: Long, newElapsedMs: Long): Boolean =
        previousElapsedMs >= 2_000L && newElapsedMs >= 0 && previousElapsedMs - newElapsedMs > 1_500L

    private fun strongNewTrack(artist: String, album: String): Boolean {
        if (prevDurationMs > 0 && npDurationMs > 0 && npDurationMs != prevDurationMs) return true
        if (!prevArtist.isNullOrEmpty() && artist.isNotEmpty() && artist != prevArtist) return true
        if (!prevAlbum.isNullOrEmpty() && album.isNotEmpty() && album != prevAlbum) return true
        return false
    }

    private fun sendLast() {
        val title = lastTitle
        if (title.isNullOrEmpty()) return
        val artist = lastArtist.orEmpty()
        val album = lastAlbum.orEmpty()
        MeterSongDiag.emit("song event len=${title.length} title=[$title] artist=[$artist]")
        sendRaw(title, artist, album)
    }

    private fun sendDirect() {
        val title = lastTitle
        if (title.isNullOrEmpty()) return
        lastSentTitle = null
        lastSentArtist = null
        lastSentAlbum = null
        sendRaw(title, lastArtist.orEmpty(), lastAlbum.orEmpty())
        if (lastSentTitle.isNullOrEmpty() && closedGuard && fastRetryAttempts < FAST_RETRY_LIMIT) {
            fastRetryAttempts++
            handler?.postDelayed(fastRetryTask, FAST_RETRY_DELAY_MS)
        }
    }

    private fun pushDirect() {
        fastRetryAttempts = 0
        sendDirect()
    }

    @Synchronized
    private fun retryDirect() {
        val context = app() ?: return
        if (enabled(context)) sendDirect()
    }

    private fun openWindow(reason: String) {
        showUntilMs = SystemClock.uptimeMillis() + WINDOW_MS
        closedGuard = false
        suppressed = false
        keyPendingUntilMs = 0
        MeterSongDiag.emit("window open: $reason")
        pushDirect()
        scheduleClear()
    }

    private fun scheduleClear() {
        val context = app()
        if (context != null && persistOn(context)) return
        val main = handler ?: return
        val now = SystemClock.uptimeMillis()
        if (showUntilMs <= 0) showUntilMs = now + WINDOW_MS
        val delay = (showUntilMs - now).coerceIn(0L, WINDOW_MS)
        main.removeCallbacks(clearTask)
        main.postDelayed(clearTask, delay)
    }

    private fun resetSession() {
        handler?.removeCallbacks(clearTask)
        handler?.removeCallbacks(keyShowTask)
        stopPersistTick()
        if (!lastSentTitle.isNullOrEmpty()) sendRaw("", "", "")
        closedGuard = false
        lastTitle = null
        lastArtist = null
        lastAlbum = null
        keyTitle = null
        keyArtist = null
        lastSentTitle = null
        lastSentArtist = null
        lastSentAlbum = null
        meterBinder = null
        lastPlayingState = 0
        lastActivatedState = -1
        showUntilMs = 0
        keyPendingUntilMs = 0
        lastDurationMs = 0
        prevDurationMs = 0
        prevArtist = null
        prevAlbum = null
        lastElapsedMs = -1
        suppressed = true
    }

    private fun startPersistTick() {
        val main = handler ?: return
        if (tickRunning) return
        tickRunning = true
        main.removeCallbacks(persistTask)
        main.post(persistTask)
    }

    private fun stopPersistTick() {
        tickRunning = false
        handler?.removeCallbacks(persistTask)
    }

    @Synchronized
    private fun persistTick() {
        val context = app()
        if (context == null || !enabled(context) || !persistOn(context)) {
            stopPersistTick()
            return
        }
        pushDirect()
        handler?.postDelayed(persistTask, PERSIST_TICK_MS)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun app(): Context? {
        appContext?.let { return it }
        return runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun meter(): IBinder? = runCatching {
        Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
            .invoke(null, "MeterServer") as? IBinder
    }.getOrNull()

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun sourceState(): Int {
        val service = runCatching {
            Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
                .invoke(null, "MediaManager") as? IBinder
        }.getOrNull()
        if (service == null) {
            MeterSongDiag.emit("MediaManager service not found")
            return -1
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken("jp.pioneer.ceam.MediaManager.IMediaManager")
            data.writeInt(0)
            if (service.transact(6, data, reply, 0)) {
                reply.readException()
                if (reply.dataAvail() == 4) {
                    val state = reply.readInt()
                    MeterSongDiag.emit("sourceState=$state")
                    return state
                }
            }
            MeterSongDiag.emit("sourceState query failed (transact or format)")
            return -1
        } catch (error: Throwable) {
            MeterSongDiag.emit("sourceState exception", error.toString())
            return -1
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun open(server: IBinder): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.IMeterService")
            data.writeInt(Process.myPid())
            data.writeStrongBinder(Binder())
            if (server.transact(1, data, reply, 0)) reply.readStrongBinder() else null
        } catch (error: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun prepare(meter: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.IMeter")
            data.writeInt(CARPLAY_SOURCE_ID)
            meter.transact(2, data, reply, 0) && reply.dataAvail() == 8 &&
                reply.readInt() == CARPLAY_SOURCE_ID && reply.readInt() == 1
        } catch (error: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun notifySource(meter: IBinder, source: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.IMeter")
            data.writeInt(source)
            if (meter.transact(13, data, reply, 0) && reply.dataAvail() == 8) {
                val echoed = reply.readInt()
                val state = reply.readInt()
                echoed == source && state in 0..1
            } else false
        } catch (error: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun syncPlaying() {
        val meter = meterBinder ?: return
        if (lastPlayingState == lastActivatedState) return
        val first = if (lastPlayingState != 0) 3 else 5
        runCatching {
            val firstResult = notifySource(meter, first)
            val secondResult = notifySource(meter, first + 1)
            MeterSongDiag.emit("sourceNotify first=$firstResult second=$secondResult")
            lastActivatedState = lastPlayingState
        }
    }

    private fun sendRaw(rawTitle: String?, rawArtist: String?, rawAlbum: String?) {
        val title = rawTitle.orEmpty()
        val artist = rawArtist.orEmpty()
        val album = rawAlbum.orEmpty()
        if (closedGuard && title.isNotEmpty()) return
        if (title == lastSentTitle && artist == lastSentArtist && album == lastSentAlbum) {
            val context = app()
            if (context != null && persistOn(context) &&
                SystemClock.uptimeMillis() - lastSendAt < PERSIST_DEDUP_MS) return
        }
        MeterSongDiag.emit("sendRaw enter")
        try {
            val server = meter()
            if (server == null) {
                if (!warned) {
                    warned = true
                    runCatching { Log.w(TAG, "原厂仪表媒体服务未运行") }
                    MeterSongDiag.emit("MeterServer not found on this head unit")
                }
                return
            }
            var meter = meterBinder
            if (meter == null) {
                meter = open(server)
                if (meter == null) {
                    MeterSongDiag.emit("open=null (IMeter transact 1 rejected)")
                    return
                }
                meterBinder = meter
                lastActivatedState = -1
            }
            val prepared = prepare(meter)
            MeterSongDiag.emitBool("prepare=", prepared)
            if (!prepared) {
                MeterSongDiag.emit("prepare 0x12c capability check failed")
                return
            }
            val source = sourceState()
            MeterSongDiag.emitInt("source=", source)
            if (source != CARPLAY_SOURCE_ID) MeterSongDiag.emit("sourceState=$source force send anyway")
            if (title.isNotEmpty()) {
                lastActivatedState = -1
                syncPlaying()
            }
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("android.IMeter")
                writeString(data, "CarPlay")
                data.writeInt(0)
                writeString(data, title)
                writeString(data, artist)
                writeString(data, album)
                val transacted = meter.transact(12, data, reply, 0)
                MeterSongDiag.emitBool("transact=", transacted)
                val available = reply.dataAvail()
                MeterSongDiag.emitInt("avail=", available)
                if (transacted && available == 4) {
                    val result = reply.readInt()
                    MeterSongDiag.emitInt("reply=", result)
                    if (result == 1) {
                        lastSentTitle = title
                        lastSentArtist = artist
                        lastSentAlbum = album
                        MeterSongDiag.emit("sent ok title=$title artist=$artist album=$album")
                        warned = false
                        lastSendAt = SystemClock.uptimeMillis()
                        if (title.isNotEmpty()) {
                            val context = app()
                            if (context != null && !persistOn(context)) scheduleClear()
                        }
                    } else {
                        MeterSongDiag.emit("meter replied 0 (transaction ok but song not accepted)")
                    }
                } else {
                    meterBinder = null
                    MeterSongDiag.emit("transact 0xc failed or bad reply")
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        } catch (error: Throwable) {
            runCatching { Log.w(TAG, "send failed", error) }
            MeterSongDiag.emit("sendRaw exception", error.toString())
        }
    }

    internal fun encodeMeterString(value: String?): IntArray {
        val bytes = value.orEmpty().toByteArray(StandardCharsets.UTF_8)
        val length = minOf(bytes.size, 1024)
        val words = (length + 4) and -4
        val encoded = IntArray(words / 4)
        var word = 0
        while (word < words) {
            var valueInt = 0
            for (byteIndex in 0 until 4) {
                val index = word + byteIndex
                if (index < length) valueInt = valueInt or ((bytes[index].toInt() and 0xff) shl (byteIndex * 8))
            }
            encoded[word / 4] = valueInt
            word += 4
        }
        return encoded
    }

    private fun writeString(parcel: Parcel, value: String?) {
        encodeMeterString(value).forEach(parcel::writeInt)
    }
}
