package com.shilapi.xcertplay.btprobe

/** Unknown completion of a read-only request cannot have changed the radio. */
internal class HotspotReadOnlyFailure(operation: String, cause: Throwable) :
    IllegalStateException("热点只读请求不可用：$operation", cause)

/** Preserve the experiment result before a separate, bounded legacy rescue attempt. */
internal class SystemApRecovery(
    private val observe: () -> String,
    private val rescue: () -> Result,
    private val saveFailure: (Throwable, Boolean) -> Unit,
    private val saveSuccess: () -> Unit,
    private val saveRescue: (Boolean) -> Unit,
    private val cancelled: () -> Boolean,
    private val uncertain: (Throwable) -> Boolean,
    private val log: (String) -> Unit,
    private val deferred: (Throwable) -> Boolean = { false },
) {
    data class Result(val text: String, val ready: Boolean)

    fun run(recoveryPending: Boolean): Result {
        if (!recoveryPending) {
            try {
                val text = observe()
                checkActive()
                saveSuccess()
                return Result(text, true)
            } catch (failure: Exception) {
                if (uncertain(failure)) {
                    saveFailure(failure, true)
                    log("SYSTEM_AP_VALIDATION_RESULT pass=false recoveryRequired=true uncertain=true")
                    throw failure
                }
                if (deferred(failure)) {
                    log("SYSTEM_AP_VALIDATION_RESULT pass=false deferred=true recoveryRequired=false reason=radio_or_policy_no_takeover")
                    throw failure
                }
                checkActive()
                if (failure is InterruptedException) throw failure
                saveFailure(failure, false)
                log("SYSTEM_AP_VALIDATION_RESULT pass=false recoveryRequired=true uncertain=false reason=${failure.javaClass.simpleName}")
            }
        } else log("SYSTEM_AP_VALIDATION_RESULT pass=false reusedFailure=true recoveryRequired=true")
        checkActive()
        log("HOTSPOT_RESCUE_BEGIN validationPass=false")
        try {
            val result = rescue()
            saveRescue(result.ready)
            log("HOTSPOT_RESCUE_RESULT ready=${result.ready} validationPass=false")
            return result
        } catch (failure: Exception) {
            if (uncertain(failure)) {
                saveFailure(failure, true)
                saveRescue(false)
                log("HOTSPOT_RESCUE_RESULT ready=false uncertain=true validationPass=false")
                throw failure
            }
            if (deferred(failure)) {
                log("HOTSPOT_RESCUE_RESULT ready=false deferred=true reason=radio_or_policy_no_takeover")
                throw failure
            }
            checkActive()
            if (failure is InterruptedException) throw failure
            saveRescue(false)
            log("HOTSPOT_RESCUE_RESULT ready=false validationPass=false reason=${failure.javaClass.simpleName}")
            throw failure
        }
    }

    private fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { "热点准备已取消" }
}
