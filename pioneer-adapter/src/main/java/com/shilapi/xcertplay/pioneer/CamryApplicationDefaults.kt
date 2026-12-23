package com.shilapi.xcertplay.pioneer

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot shipping default for factory apps.
 *
 * EOM (the electronic owner's manual) preloads its screens on boot and on the snapshot resume
 * broadcast, which is the longest single leg of the Camry resume chain. The default is applied
 * once; afterwards the visible switch is the only source of truth, so a user who re-enables the
 * app is not fought by the policy on the next start.
 */
object CamryApplicationDefaults {
    private const val PREFERENCES = "pioneer-adapter"
    private const val EOM_DISABLED = "camry_eom_default_disabled_v1"
    private const val ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 20_000L
    private val running = AtomicBoolean(false)

    /** Best-effort background application; safe to call from every process entry point. */
    fun applyOnce(context: Context) {
        val app = context.applicationContext
        if (!CamryAdaptation.enabled(app) || applied(app)) return
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                var remaining = ATTEMPTS
                while (remaining-- > 0 && !applied(app) && CamryAdaptation.enabled(app)) {
                    if (attempt(app)) break
                    if (remaining > 0) Thread.sleep(RETRY_DELAY_MS)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                running.set(false)
            }
        }, "camry-eom-default").apply { isDaemon = true }.start()
    }

    /** One synchronous attempt. Visible for tests; production callers use [applyOnce]. */
    internal fun attempt(context: Context): Boolean {
        val app = context.applicationContext
        if (applied(app) || !CamryAdaptation.enabled(app)) return applied(app)
        return runCatching {
            val state = PioneerApplicationControl.setDisabled(app, PioneerManagedApplication.EOM, true) {
                CamryAdaptation.enabled(app)
            }
            if (state == PioneerApplicationControl.State.DISABLED ||
                state == PioneerApplicationControl.State.NOT_INSTALLED) {
                markApplied(app)
                true
            } else false
        }.getOrDefault(false)
    }

    internal fun applied(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(EOM_DISABLED, false)

    private fun markApplied(context: Context) {
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(EOM_DISABLED, true).commit()
    }
}
