package com.shilapi.xcertplay.btprobe

/** Keep user intent durable before waiting for active work or touching OEM/AP state. */
internal class HotspotSwitchSequence(
    private val persist: (Boolean) -> Unit,
    private val quiesce: () -> Unit,
    private val policy: (Boolean) -> Unit,
    private val start: () -> Unit,
    private val stop: () -> Unit,
    private val unknown: (Throwable) -> Boolean,
    private val rememberUnknown: () -> Unit,
) {
    companion object {
        // OFF queues STOP behind the current mutation; it must not abandon that accepted RPC.
        // Ordinary test cancellation while enabled retains the original cancellation contract.
        fun cancelAcceptedOperation(hotspotEnabled: Boolean, callerCancelled: Boolean) = hotspotEnabled && callerCancelled
    }
    fun run(enabled: Boolean) {
        persist(enabled)
        try {
            quiesce()
            policy(enabled)
            if (enabled) start() else stop()
        } catch (failure: Exception) {
            if (unknown(failure)) rememberUnknown()
            throw failure
        }
    }
}
