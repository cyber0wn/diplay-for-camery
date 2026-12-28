package com.shilapi.xcertplay.vehicle.adapters.pioneer

import com.shilapi.xcertplay.hud.MeterPatch
import com.shilapi.xcertplay.vehicle.api.InstrumentMediaSink
import com.shilapi.xcertplay.vehicle.api.NowPlayingSnapshot
import java.lang.reflect.InvocationTargetException

/** Direct CEAM candidate. No source map changes or invented playlist/progress fields. */
internal class CeamInstrumentMediaSink(private val report: (String) -> Unit) : InstrumentMediaSink {
    private var failed = false
    private var consecutiveFailures = 0
    private var nextRetryAtMillis = 0L
    private var lastText: List<String>? = null

    override fun publish(snapshot: NowPlayingSnapshot): Boolean = synchronized(lock) { publishLocked(snapshot) }

    private fun publishLocked(snapshot: NowPlayingSnapshot): Boolean {
        MeterPatch.onMeterWritten()
        if (failed) return false
        if (System.currentTimeMillis() < nextRetryAtMillis) return false
        if (snapshot.title.isEmpty()) latestSnapshot = null
        else {
            latestSink = this
            latestSnapshot = snapshot
        }
        val text = listOf(snapshot.title, snapshot.artist, snapshot.album)
        if (text == lastText) return true
        return try {
            val controllerType = Class.forName("jp.pioneer.ceam.MeterService.MeterServiceController")
            val infoType = Class.forName("jp.pioneer.ceam.MeterService.MeterAudioIQTInfo")
            val info = infoType.getConstructor().newInstance()
            infoType.getMethod("setTrackName", String::class.java).invoke(info, snapshot.title)
            infoType.getMethod("setArtistName", String::class.java).invoke(info, snapshot.artist)
            infoType.getMethod("setAlbumName", String::class.java).invoke(info, snapshot.album)
            if (!MeterPatch.skipSourceName()) {
                runCatching {
                    infoType.getMethod("setSourceName", String::class.java).invoke(info, MeterPatch.sourceName())
                }
            }
            runCatching {
                infoType.getMethod("setTrackNum", Int::class.javaPrimitiveType).invoke(info, -1)
            }
            val controller = controllerType.getMethod("getInstance").invoke(null)
            val accepted = controllerType.getMethod("setAudioIQTInfo", infoType).invoke(controller, info) == true
            if (accepted) {
                lastText = text
                consecutiveFailures = 0
                nextRetryAtMillis = 0L
            } else {
                consecutiveFailures++
                nextRetryAtMillis = System.currentTimeMillis() + retryDelayMillis(consecutiveFailures)
            }
            if (!accepted && consecutiveFailures > 1) return false
            report("Vehicle: CEAM song text accepted=$accepted title=${snapshot.title}; display unverified")
            accepted
        } catch (error: Exception) {
            val cause = (error as? InvocationTargetException)?.cause ?: error
            if (cause is ClassNotFoundException || cause is NoSuchMethodException) failed = true
            consecutiveFailures++
            nextRetryAtMillis = System.currentTimeMillis() + retryDelayMillis(consecutiveFailures)
            if (consecutiveFailures <= 1) {
                report("Vehicle: CEAM instrument unavailable ${cause.javaClass.simpleName}: ${cause.message}")
            }
            false
        }
    }

    private fun retryDelayMillis(failures: Int): Long =
        minOf(60_000L, 1_000L * (1L shl minOf(failures, 6)))

    override fun close() = synchronized(lock) {
        if (lastText != null) {
            failed = false
            nextRetryAtMillis = 0L
            publishLocked(NowPlayingSnapshot())
        }
        if (latestSink === this) {
            latestSink = null
            latestSnapshot = null
        }
        lastText = null
        consecutiveFailures = 0
        nextRetryAtMillis = 0L
    }

    companion object {
        private val lock = Any()
        private var latestSink: CeamInstrumentMediaSink? = null
        private var latestSnapshot: NowPlayingSnapshot? = null

        /** Re-publish the retained song so the meter redraws after the native channel clears. */
        fun forceRepublish() = synchronized(lock) {
            val sink = latestSink ?: return@synchronized
            val snapshot = latestSnapshot ?: return@synchronized
            if (snapshot.title.isEmpty()) return@synchronized
            sink.lastText = null
            sink.publishLocked(snapshot)
        }

        /** Clear a failed latch after a meter patch change, then force the meter to redraw. */
        fun resetFailedAndForceRepublish() = synchronized(lock) {
            latestSink?.failed = false
            latestSink?.consecutiveFailures = 0
            latestSink?.nextRetryAtMillis = 0L
            val sink = latestSink ?: return@synchronized
            val snapshot = latestSnapshot ?: return@synchronized
            if (snapshot.title.isEmpty()) return@synchronized
            sink.lastText = null
            sink.publishLocked(snapshot)
        }
    }
}
