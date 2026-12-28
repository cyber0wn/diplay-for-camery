package com.shilapi.xcertplay.hud

import android.util.Log

/** Shared HUD diagnostics; the host may attach the session log sink. */
object DiPlayHudDiag {
    private const val TAG = "DiPlayHUD"

    @Volatile
    var sink: ((String) -> Unit)? = null

    fun emit(message: String?) {
        val text = message ?: "null"
        runCatching { Log.i(TAG, text) }
        sink?.let { target -> runCatching { target("DiPlayHUD $text") } }
    }
}
