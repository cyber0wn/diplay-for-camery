package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import android.os.SystemClock
import com.shilapi.xcertplay.network.WirelessStartupException
import com.shilapi.xcertplay.network.WirelessStartupFailure
import java.io.InterruptedIOException

/**
 * Single readiness definition for the vehicle Bluetooth link.
 *
 * The Binder snapshot decides when the phone is connected (the OEM connects one phone
 * profile first, usually HFP, and another later). The vendor SDK must also report the
 * device as STATE_CONNECTED before its handle is used for RFCOMM/profile writes.
 * Both views are required, and a transient disagreement is waited out instead of
 * failing the connection with "Bluetooth not connected".
 */
internal object PioneerBluetoothReadiness {
    private const val SETTLE_TIMEOUT_MILLIS = 20_000L
    private const val POLL_MILLIS = 100L
    private const val PROFILE_STABLE_MILLIS = 1_000L
    private const val PROFILE_STABLE_BOTH_MILLIS = 500L
    private const val PREFER_BOTH_MILLIS = 1_500L
    private const val PRECONNECTED_STABLE_MILLIS = 400L
    private const val RECENT_SETTLEMENT_MILLIS = 30 * 60 * 1_000L

    internal fun phoneProfiles(profiles: Int): Int = profiles and 0x03

    internal fun stabilityTargetMillis(preConnected: Boolean, profiles: Int): Long = when {
        preConnected -> PRECONNECTED_STABLE_MILLIS
        phoneProfiles(profiles) == 3 -> PROFILE_STABLE_BOTH_MILLIS
        else -> PREFER_BOTH_MILLIS
    }

    private data class RecentSettlement(val address: String, val profiles: Int, val settledAtMs: Long)
    private val settlementLock = Any()
    private var recentSettlement: RecentSettlement? = null

    fun invalidateSettlement() {
        synchronized(settlementLock) { recentSettlement = null }
    }

    internal fun recordSettlement(address: String, profiles: Int, settledAtMs: Long) {
        synchronized(settlementLock) {
            recentSettlement = RecentSettlement(address, phoneProfiles(profiles), settledAtMs)
        }
    }

    internal fun canReuseSettlement(address: String, profiles: Int, nowMs: Long): Boolean {
        val saved = synchronized(settlementLock) { recentSettlement } ?: return false
        return PioneerBlueforceNative.sameAddress(saved.address, address) &&
            saved.profiles == phoneProfiles(profiles) &&
            (nowMs - saved.settledAtMs) in 0..RECENT_SETTLEMENT_MILLIS
    }

    enum class ProfileKind { HFP_ONLY, A2DP_ONLY, BOTH }

    data class ReadyDevice(val device: PairedDevice, val profiles: Int, val kind: ProfileKind)

    /** True only when the Binder snapshot and the vendor SDK agree. */
    fun isReady(adapter: PioneerAdapter, device: PairedDevice): Boolean =
        PioneerBluetoothSnapshot().connectedAddress(device.address) != null &&
            runCatching { adapter.isConnected(device) }.getOrDefault(false)

    /**
     * Waits for the selected phone to become ready. The paired device is re-resolved on
     * every poll because the OEM can recreate its SDK handle during the handshake.
     */
    fun await(
        adapter: PioneerAdapter,
        address: String,
        cancelled: () -> Boolean,
        log: (String) -> Unit,
        timeoutMillis: Long = SETTLE_TIMEOUT_MILLIS,
        reuseRecentSettlement: Boolean = false,
        preConnected: Boolean = false,
    ): PairedDevice = awaitStable(adapter, address, cancelled, log, timeoutMillis, reuseRecentSettlement, preConnected).device

    /**
     * Accept HFP-only, A2DP-only or both, but only after the connected profile
     * mask has been stable for a short window. Prefer the normal HFP+A2DP state
     * for up to [PREFER_BOTH_MILLIS], then accept a stable single profile.
     */
    fun awaitStable(
        adapter: PioneerAdapter,
        address: String,
        cancelled: () -> Boolean,
        log: (String) -> Unit,
        timeoutMillis: Long = SETTLE_TIMEOUT_MILLIS,
        reuseRecentSettlement: Boolean = false,
        preConnected: Boolean = false,
    ): ReadyDevice {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        val binder = PioneerBinder(log)
        var announced = false
        var firstQualifiedAt = 0L
        var stableMask = -1
        var stableSince = 0L
        while (true) {
            if (cancelled() || Thread.currentThread().isInterrupted)
                throw InterruptedIOException("Vehicle Bluetooth readiness cancelled")
            val now = SystemClock.elapsedRealtime()
            val device = runCatching { adapter.paired() }.getOrNull()
                ?.firstOrNull { PioneerBlueforceNative.sameAddress(it.address, address) }
            val connected = PioneerBluetoothSnapshot().connectedAddress(address) != null
            val profiles = if (device == null) 0 else
                runCatching { binder.output(80, device.handle) }.getOrNull() ?: 0
            val vendorConnected = device != null &&
                runCatching { adapter.isConnected(device) }.getOrDefault(false)
            val connecting = runCatching { adapter.query("isConnecting") }.getOrNull() == true
            val qualified = connected && vendorConnected && !connecting && profiles and 0x03 != 0
            if (!qualified) {
                firstQualifiedAt = 0L
                stableMask = -1
                stableSince = 0L
            } else {
                val phoneMask = phoneProfiles(profiles)
                if (reuseRecentSettlement && canReuseSettlement(address, profiles, now)) {
                    val kind = when (phoneMask) {
                        1 -> ProfileKind.HFP_ONLY
                        2 -> ProfileKind.A2DP_ONLY
                        else -> ProfileKind.BOTH
                    }
                    recordSettlement(address, profiles, now)
                    log("Vehicle Bluetooth profile reused=${kind.name} profiles=$profiles")
                    return ReadyDevice(device!!, profiles, kind)
                }
                if (firstQualifiedAt == 0L) firstQualifiedAt = now
                if (phoneMask != stableMask) {
                    stableMask = phoneMask
                    stableSince = now
                    log("Vehicle Bluetooth profile observed=$profiles; waiting for stability")
                }
                val both = phoneMask == 3
                val minStable = when {
                    preConnected -> PRECONNECTED_STABLE_MILLIS
                    both -> PROFILE_STABLE_BOTH_MILLIS
                    else -> PROFILE_STABLE_MILLIS
                }
                val preferBoth = if (preConnected) PRECONNECTED_STABLE_MILLIS else PREFER_BOTH_MILLIS
                val stable = now - stableSince >= minStable
                if (stable) {
                    val configuredLacksHfp = !preConnected && !both && runCatching {
                        binder.output(81, checkNotNull(device).handle)
                    }.getOrNull()?.let { it and 0x01 == 0 } == true
                    if (both || configuredLacksHfp || now - firstQualifiedAt >= preferBoth) {
                        val kind = when (phoneMask) {
                            1 -> ProfileKind.HFP_ONLY
                            2 -> ProfileKind.A2DP_ONLY
                            else -> ProfileKind.BOTH
                        }
                        recordSettlement(address, profiles, now)
                        log("Vehicle Bluetooth profile ready=${kind.name} profiles=$profiles stableMs=${now - stableSince}")
                        return ReadyDevice(device!!, profiles, kind)
                    }
                }
            }
            if (now >= deadline) throw failure()
            if (!announced) {
                announced = true
                log("Vehicle Bluetooth connected; waiting for profile stability (max ${timeoutMillis}ms)")
            }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Retained for callers/tests that already hold a raw vendor state. */
    fun requireConnected(state: Int, connected: Int) {
        if(state!=connected)throw failure()
    }

    private fun failure()=WirelessStartupException(WirelessStartupFailure.BLUETOOTH_NOT_CONNECTED,
        "蓝牙未连接，请连接后重试")
}
