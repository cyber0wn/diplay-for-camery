package com.shilapi.xcertplay.pioneer

/** Playback defaults are independent of the optional debug service and its main-thread handler. */
object PioneerPlaybackPolicy {
    // All adapted transports use the same iPhone appearance compatibility on this head unit.
    // Other firmware and the original wireless modes retain upstream declarations.
    val appearanceDeclarationsEnabled: Boolean
        get() = !PioneerWiredSession.adaptationActive

    @Volatile private var freescaleNoReorderOverride: Boolean? = null
    @Volatile private var freescaleNoReorderDisabledFor: PioneerWiredSession.Session? = null
    // Decoder configuration additionally gates this to the verified firmware, main AVC stream
    // and OMX.Freescale codec. Keep diagnostics optional for the production default.
    var freescaleNoReorderEnabled: Boolean
        get() = if (freescaleNoReorderDisabledFor != null &&
            freescaleNoReorderDisabledFor === PioneerWiredSession.current) false
        else freescaleNoReorderOverride ?: (PioneerWiredSession.current?.backend in setOf(PioneerWiredSession.Backend.VPN, PioneerWiredSession.Backend.WIRELESS))
        set(value) { freescaleNoReorderOverride = value }

    /** Disable the comparison for this session only; the next session may try it again. */
    fun disableFreescaleNoReorderForSession() {
        freescaleNoReorderDisabledFor = PioneerWiredSession.current
    }

    // Read on each media write so a diagnostic override can still change a running session.
    @Volatile var audioClockTrimOverride: Boolean? = null
        private set
    var audioClockTrimEnabled: Boolean
        get() = audioClockTrimOverride ?: !PioneerWiredSession.adaptationActive
        set(value) { audioClockTrimOverride = value }
}
