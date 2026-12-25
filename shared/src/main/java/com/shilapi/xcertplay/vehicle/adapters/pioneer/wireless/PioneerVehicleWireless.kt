package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import android.content.Context
import android.os.Process
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream

/** This backend never replaces a standard Bluetooth path unless explicitly selected. */
object PioneerVehicleWireless {
    data class Phone(val name: String, val address: String)
    fun supported(): Boolean = com.shilapi.xcertplay.pioneer.CamryAdaptation.enabled()
    /** Passive diagnostic snapshot: no adapter initialization, native callbacks or recovery. */
    fun diagnosticSnapshot(target: String?): String {
        if (!supported()) return "Camry adaptation disabled"
        return PioneerBluetoothSnapshot.diagnosticReport(target)
    }
    fun phones(): List<Phone> {
        PioneerBlueforceNative.verifyRuntime()
        check(supported()) { "Camry A-navigation adaptation is disabled" }
        return PioneerBluetoothSnapshot().phones()
    }
    fun preflight(context: Context, target: String?, cancelled: AtomicBoolean, log: (String) -> Unit, waiting: () -> Unit = {}, initialState: (Boolean) -> Unit = {}) {
        check(supported()) { "Camry A-navigation adaptation is disabled" }
        com.shilapi.xcertplay.media.PioneerNativeOpusEncoder.configure(context)
        PioneerBlueforceNative.verifyRuntime()
        synchronized(lock) { leases.prepare { it.close() } }
        // VALIDATION BUILD: profile recovery is intentionally disabled.
        // val recovery=PioneerBootProfileRecovery(context,cancelled,log)
        // val reconnect=PioneerAudioReconnect(context,cancelled,log)
        // Register before querying, and remain passive until the OEM has connected
        // the selected phone. Broadcasts only wake the read-only snapshot query.
        val snapshot=PioneerBluetoothSnapshot(log)
        val bluetoothDeadline = android.os.SystemClock.elapsedRealtime() + PioneerBluetoothWait.TIMEOUT_MILLIS
        var selectedAddress: String?=null
        var firstRead=true
        fun awaitOemConnection() {
            PioneerBluetoothWait.await(context,{
                selectedAddress=snapshot.connectedAddress(target)
                if(firstRead) { firstRead=false;runCatching { initialState(selectedAddress!=null) } }
                selectedAddress!=null
            },cancelled::get,waiting,log,deadlineMillis=bluetoothDeadline)
        }
        awaitOemConnection()
        // A journal is not permission to interfere with boot auto-connect. Restore
        // only after ordinary HFP/A2DP is present; retain it on any recovery failure.
        // VALIDATION BUILD: do not replay or validate any old rollback journal.
        // if(!reconnect.recoverIfNeeded(snapshot) || !recovery.recoverIfNeeded(snapshot))
        //     throw com.shilapi.xcertplay.network.WirelessStartupException(
        //         com.shilapi.xcertplay.network.WirelessStartupFailure.BLUETOOTH_NOT_CONNECTED,
        //         "蓝牙连接已变化，请连接后重试")
        // connectProfile can change the connection state even during rollback.
        awaitOemConnection()
        val adapter=PioneerAdapter().apply { initialize() }
        // Single readiness definition: Binder snapshot + vendor SDK must agree. Waits out the
        // HFP-first/A2DP-later transition instead of failing with "Bluetooth not connected".
        val selected=PioneerBluetoothReadiness.await(
            adapter,checkNotNull(selectedAddress),cancelled::get,log)
        PioneerBlueforceNative.verifyRuntime()
        val baseline=PioneerCallbackRepair(context,cancelled,log).audit()
        val active=baseline.ports.filter { it.connected || it.lowerStatus!=0 }
        if(active.isNotEmpty()) {
            check(active.size==1 && active.single().index==0 && active.single().connected &&
                active.single().lowerStatus==0 && PioneerBlueforceNative.sameAddress(active.single().address,selected.address) &&
                PioneerCallbackRepair.ownsPreviousPort(context,selected.address,active.single().uuid)) {
                "Vehicle serial port is already in use by an unconfirmed owner"
            }
            // Actual disconnect is performed by prepareBaseline, after all ownership checks.
        }
    }
    internal fun localBluetoothAddress(): String {
        check(supported()) { "Camry adaptation is disabled" }
        val adapter = PioneerAdapter().apply { initialize() }
        return requireLocalAddress(adapter)
    }

    private fun requireLocalAddress(adapter: PioneerAdapter): String {
        val address = (adapter.query("getAddress") as? String).orEmpty()
        check(address.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) &&
            address != "02:00:00:00:00:00" && address != "00:00:00:00:00:00") {
            "Invalid vehicle Bluetooth address"
        }
        return address
    }

    private val lock=Any()
    private val leases=RetryableLeaseOwner<Connection>()
    fun connect(context: Context, target: String?, cancelled: AtomicBoolean, log: (String) -> Unit): Connection = synchronized(lock) {
        check(supported()) { "Camry A-navigation adaptation is disabled" }
        // A failed close retains ownership. Retrying first retries that same lease,
        // rather than stealing it or permanently blocking every future connection.
        leases.prepare { it.close() }
        val adapter=PioneerAdapter().apply { initialize() }
        val phones=adapter.paired()
        val resolvedTarget=target?.takeIf { it.isNotBlank() }
            ?: PioneerBluetoothSnapshot(log).connectedAddress(null)
        val device=phones.singleOrNull {
            resolvedTarget!=null && PioneerBlueforceNative.sameAddress(it.address,resolvedTarget)
        }
        checkNotNull(device) { "Select an iPhone paired in the original vehicle Bluetooth settings" }
        val verified=PioneerBluetoothReadiness.await(adapter,device.address,cancelled::get,log,reuseRecentSettlement=true)
        val connection=PioneerSerialConnection(context,adapter,cancelled,log,verified)
        val lease=Connection(connection,requireLocalAddress(adapter),verified.address,log)
        leases.claim(lease)
        try { lease.attach(connection.connect());lease }
        catch(failure: Throwable) {
            try { leases.release(lease) { connection.close() } } catch(cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    class Connection internal constructor(private val serial: PioneerSerialConnection,
        val bluetoothAddress: String, val phoneAddress: String, private val log: (String) -> Unit) : Closeable {
        private val bootstrapClosed=AtomicBoolean(false)
        private lateinit var source: BlockingDuplexByteStream
        internal fun attach(stream: BlockingDuplexByteStream) { source=stream }
        val stream: BlockingDuplexByteStream = object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) = source.send(data)
            override fun recv(maxBytes: Int,timeoutMillis: Long)=source.recv(maxBytes,timeoutMillis)
            override fun close() {
                if(bootstrapClosed.compareAndSet(false,true)) {
                    source.close()
                    // Never wait for vendor Binder callbacks under the controller's session lock.
                    Thread({ runCatching { serial.closeBootstrap() }.onFailure {
                        log("Pioneer bootstrap release pending: ${it.javaClass.simpleName}")
                    } },"pioneer-wireless-bootstrap-release").apply { isDaemon=true;start() }
                }
            }
        }
        override fun close() = synchronized(lock) {
            leases.release(this) { serial.close() }
        }
    }
}
