package com.shilapi.xcertplay.hud

import android.util.Log

/** Diagnostics for the IMeter song channel; the host may attach the session log sink. */
object MeterSongDiag {
    private const val TAG = "DiPlay-MeterSong"

    @Volatile
    var sink: ((String) -> Unit)? = null

    fun emit(message: String) {
        runCatching { Log.i(TAG, message) }
        sink?.let { target -> runCatching { target(message) } }
    }

    fun emit(prefix: String, detail: String?) {
        emit("$prefix ${detail.orEmpty()}")
    }

    fun emitBool(prefix: String, value: Boolean) = emit("$prefix$value")

    fun emitInt(prefix: String, value: Int) = emit("$prefix$value")
}
