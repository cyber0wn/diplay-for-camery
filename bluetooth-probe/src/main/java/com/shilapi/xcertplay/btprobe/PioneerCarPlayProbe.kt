package com.shilapi.xcertplay.btprobe

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.network.CarPlayBonjour
import com.shilapi.xcertplay.network.ExistingWifiManager
import com.shilapi.xcertplay.transport.*
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class CarPlayProbeSettings(val ssid: String, val password: String, val localHotspot: Boolean = false)

/** Real receiver endpoint + DiPlay's existing Bluetooth/bootstrap and Wi-Fi tunnel control clients.
 * No payload hex logging: Wi-Fi credentials and authentication material pass through this stream.
 */
internal class PioneerCarPlayProbe(
    private val context: Context,
    private val settings: CarPlayProbeSettings,
    private val cancelled: AtomicBoolean,
    private val log: (String) -> Unit,
) : Closeable {
    var workVerified = false
        private set
    private val closed = AtomicBoolean(false)
    private val runtimeReady = AtomicBoolean(false)
    private val receiverFailed = AtomicBoolean(false)
    private val verifying = AtomicBoolean(false)
    private val subscribed = AtomicBoolean(false)
    private val sessions = CopyOnWriteArrayList<AirPlaySession>()
    private val controls = CopyOnWriteArrayList<Iap2Session>()
    private val executor = Executors.newCachedThreadPool()
    private val media = CarPlayMediaEngine(object : MediaSink {})
    @Volatile private var server: ServerSocket? = null
    @Volatile private var bonjour: CarPlayBonjour? = null
    private var hotspot: com.shilapi.xcertplay.network.WirelessHotspotManager? = null
    @Volatile private lateinit var endpoint: Iap2WirelessCarPlayEndpoint
    private lateinit var identification: Iap2IdentificationConfig
    private lateinit var mfi: com.shilapi.xcertplay.mfi.MfiAuthenticator
    @Volatile private var endNanos = Long.MAX_VALUE
    private val receiverLock = Any()
    private var receiverPreparation: Future<*>? = null
    private var networkPreparation: Future<*>? = null
    private var identificationPreparedEarly = false
    private var preparedApConfiguration: android.net.wifi.WifiConfiguration? = null

    fun prepare(adapter: PioneerAdapter, prepareNetwork: ((() -> Boolean) -> Unit)? = null) {
        check(settings.localHotspot || settings.ssid.isNotBlank()) { "请填写车机当前连接的 Wi-Fi 名称和密码" }
        mfi = ProbeAuthentication.load(context, log)
        val identity = ProbeAuthentication.identity(context)
        val pairings = ProbeAuthentication.pairings(context)
        val bluetoothMac = adapter.query("getAddress")?.toString() ?: error("无法读取车机蓝牙地址")
        check(bluetoothMac != "02:00:00:00:00:00" && bluetoothMac != "00:00:00:00:00:00") { "车机蓝牙地址无效" }
        // Identification needs the configured SSID, not an already-running AP. Keep this exact
        // identity for the later authenticated control loop; never replace it after authentication.
        val savedNetwork = context.getSharedPreferences("carplay-probe-network", Context.MODE_PRIVATE)
        val expectedSsid = if (settings.localHotspot) {
            val wifi = context.getSystemService(Context.WIFI_SERVICE)
            val configuration = runCatching { wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
                as? android.net.wifi.WifiConfiguration }.getOrNull()
            configuration?.SSID?.takeIf { it.isNotBlank() }
                ?: savedNetwork.getString("verified_ssid", null)?.takeIf { it.isNotBlank() }
        } else settings.ssid
        identificationPreparedEarly = expectedSsid != null
        if (expectedSsid != null) identification = identityConfig(identity, bluetoothMac, expectedSsid)
        else log("热点配置尚不可读且无已验证 SSID：蓝牙先建链，识别等待接收端配置")
        val preparationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(360)
        val launchMonoMs = SystemClock.elapsedRealtime()
        val network = prepareNetwork?.let { prepare -> executor.submit {
            prepare { closed.get() || cancelled.get() }
            val finishedMonoMs = SystemClock.elapsedRealtime()
            log("NETWORK_PREPARATION_FINISHED monoMs=$finishedMonoMs")
        } }
        networkPreparation = network
        val prepareEndpoint = {
            var stageState: HotspotArbitrationProbe.ReceiverPreparationState? = null
            var early = false
            if (network != null) {
                while (!network.isDone) {
                    checkReceiverActive()
                    check(System.nanoTime() < preparationDeadline) { "等待热点准备超时" }
                    val snapshot = HotspotArbitrationProbe.receiverPreparationSnapshot()
                    if (snapshot.token != null) {
                        stageState = snapshot
                        early = true
                        break
                    }
                    Thread.sleep(50)
                }
                // Without independent direct-5GHz proof, preserve the serial path.
                if (!early) awaitNetwork(network, preparationDeadline)
            }
            val receiverState = if (settings.localHotspot) stageState
                ?: HotspotArbitrationProbe.receiverPreparationSnapshot() else null
            val apUnchanged = AtomicBoolean(true)
            val observer = if (early) object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getIntExtra("wifi_state", -1) != 13) apUnchanged.set(false)
                }
            } else null
            fun stageCurrent(requireReady: Boolean): Boolean = apUnchanged.get() &&
                (receiverState == null || HotspotArbitrationProbe.receiverPreparationCurrent(receiverState, requireReady))
            var registered = false
            try {
                if (observer != null) {
                    context.registerReceiver(observer, IntentFilter("android.net.wifi.WIFI_AP_STATE_CHANGED"))
                    registered = true
                }
                val publish = synchronized(receiverLock) {
                    checkReceiverActive()
                    check(stageCurrent(requireReady = !early)) { "热点序列已变化，停止接收端准备" }
                    prepareReceiver(identity, pairings, bluetoothMac, expectedSsid) { stageCurrent(requireReady = !early) }
                }
                val stagedMonoMs = SystemClock.elapsedRealtime()
                log("RECEIVER_PASSIVE_PREP_READY early=$early monoMs=$stagedMonoMs")
                // No receiver lock is held across the potentially long hotspot join.
                if (network != null) awaitNetwork(network, preparationDeadline) { stageCurrent(requireReady = false) }
                val networkJoinedMonoMs = SystemClock.elapsedRealtime()
                log("RECEIVER_POSTCONFIG_JOIN monoMs=$networkJoinedMonoMs waitAfterPassivePrepMs=${networkJoinedMonoMs-stagedMonoMs}")
                synchronized(receiverLock) {
                    checkReceiverActive()
                    fun validateStage() {
                        checkReceiverActive()
                        check(stageCurrent(requireReady = true)) {
                            "并行准备期间热点序列已变化，丢弃旧接收端，本轮停止"
                        }
                        hotspot!!.validateReady()
                        validateReceiverCredentials()
                    }
                    validateStage()
                    // Early proof can age while firewall runs. Confirm the radio again before
                    // advertising; a failed proof discards this attempt, never starts a band switch.
                    if (early) {
                        check(ProbeApChannelAudit.read(context, { closed.get() || cancelled.get() }, log) != null) {
                            "并行准备后的5GHz状态无法复核，停止发布"
                        }
                        validateStage()
                    }
                    val publicationMonoMs = SystemClock.elapsedRealtime()
                    log("RECEIVER_PUBLICATION_BEGIN monoMs=$publicationMonoMs")
                    publish()
                    validateStage()
                }
            } catch (failure: Throwable) {
                receiverFailed.set(true)
                closeProtocolResources()
                synchronized(receiverLock) { closeReceiver() }
                throw failure
            } finally {
                if (registered) runCatching { context.unregisterReceiver(observer) }
            }
        }
        if (network == null) prepareEndpoint() else {
            receiverPreparation = executor.submit { prepareEndpoint() }
            log("PARALLEL_PREP_STARTED 蓝牙与热点接收端准备并行 monoMs=$launchMonoMs")
        }
    }

    private fun checkReceiverActive() {
        check(!closed.get() && !cancelled.get() && !receiverFailed.get() && !Thread.currentThread().isInterrupted) { "测试已停止或接收端准备失败" }
        check(!settings.localHotspot || ProbeHotspotControl.enabled(context)) { "用户已关闭车机热点" }
    }

    private fun awaitNetwork(network: Future<*>, deadlineNanos: Long, stageCurrent: () -> Boolean = { true }) {
        awaitProbeReceiver(network, deadlineNanos) {
            !closed.get() && !cancelled.get() &&
                (!settings.localHotspot || ProbeHotspotControl.enabled(context)) && stageCurrent()
        }
    }

    private fun validateReceiverCredentials() {
        if (!settings.localHotspot) return
        val wifi = context.getSystemService(Context.WIFI_SERVICE)
        val configuration = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
            as? android.net.wifi.WifiConfiguration ?: error("热点配置不可读，停止发布")
        val prepared = checkNotNull(preparedApConfiguration)
        check(configuration.SSID == endpoint.ssid && configuration.preSharedKey == endpoint.passphrase &&
            configuration.allowedKeyManagement == prepared.allowedKeyManagement &&
            configuration.allowedAuthAlgorithms == prepared.allowedAuthAlgorithms &&
            configuration.allowedProtocols == prepared.allowedProtocols) {
            "并行准备期间热点凭据已变化，停止发布"
        }
    }

    private fun prepareReceiver(identity: AirPlayIdentity, pairings: PairingStore,
                                bluetoothMac: String, expectedSsid: String?, stageCurrent: () -> Boolean): () -> Unit {
        val prepBeginMonoMs = SystemClock.elapsedRealtime()
        log("RECEIVER_PREP_BEGIN monoMs=$prepBeginMonoMs")
        var receiverSsid = expectedSsid
        val manager: com.shilapi.xcertplay.network.WirelessHotspotManager = if (settings.localHotspot) {
            val wifi = context.getSystemService(Context.WIFI_SERVICE)
            val configuration = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
                as? android.net.wifi.WifiConfiguration ?: error("无法读取车机热点配置")
            preparedApConfiguration = android.net.wifi.WifiConfiguration(configuration)
            receiverSsid = configuration.SSID
            check(!receiverSsid.isNullOrBlank()) { "热点名称不可用" }
            check(expectedSsid == null || receiverSsid == expectedSsid) { "热点配置在蓝牙识别期间发生变化，停止本轮；请重试以读取新配置" }
            check((wifi.javaClass.getMethod("getWifiApState").invoke(wifi) as Int) == 13) { "请先启动并验证车机5GHz热点" }
            log("使用车机自身热点接口 bcm1；凭据只用于协议交换")
            com.shilapi.xcertplay.network.ManualHotspotManager(context,
                configuration.SSID, configuration.preSharedKey,
                com.shilapi.xcertplay.orchestration.ManualHotspotBand.AUTO, 0,
                com.shilapi.xcertplay.orchestration.ManualHotspotSecurity.WPA2,
                onDiagnostic={ log("车机热点：$it") }, isCancelled={ closed.get() || cancelled.get() || !stageCurrent() },
                preferredInterface="bcm1", camryProbeFastValidation=true)
        } else ExistingWifiManager(context, settings.ssid, settings.password,
            onDiagnostic = { log("现有 Wi-Fi：$it") },
            onNetworkChanged = { log("现有 Wi-Fi 已变化，本轮连接将停止"); cancelled.set(true) })
        hotspot = manager
        val network = manager.start(15000)
        val interfaceReadyMonoMs = SystemClock.elapsedRealtime()
        log("RECEIVER_INTERFACE_READY iface=${network.interfaceName} monoMs=$interfaceReadyMonoMs")
        check(network.ssid == receiverSsid) { "接收端 SSID 与蓝牙识别不一致" }
        if (!identificationPreparedEarly) identification = identityConfig(identity, bluetoothMac, network.ssid)
        if (settings.localHotspot) context.getSharedPreferences("carplay-probe-network", Context.MODE_PRIVATE)
            .edit().putString("verified_ssid", network.ssid).apply()
        val host = checkNotNull(network.hostAddress) { "现有 Wi-Fi 没有可用本地地址" }
        checkReceiverActive()
        check(stageCurrent()) { "热点序列已变化，停止绑定接收端" }
        val deviceBytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        deviceBytes[0] = ((deviceBytes[0].toInt() and 0xfc) or 2).toByte()
        val deviceId = deviceBytes.joinToString(":") { "%02X".format(it.toInt() and 255) }
        // Existing LAN requires the Pioneer forwarded port. Dedicated AP has explicit firewall rules
        // and advertises its real dynamic port, avoiding the navigation service on 8721.
        val listener = ServerSocket().also {
            server = it
            // Registration precedes the closed check: close() either sees this resource,
            // or this worker observes closure and disposes it before bind/logging.
            if (closed.get() || cancelled.get() || receiverFailed.get()) {
                it.close()
                checkReceiverActive()
            }
            it.reuseAddress=true
            it.bind(InetSocketAddress(host, if (settings.localHotspot) 0 else 8721))
            val socketBoundMonoMs = SystemClock.elapsedRealtime()
            it.soTimeout=500
            log("RECEIVER_SOCKET_BOUND address=${host.hostAddress} port=${it.localPort} monoMs=$socketBoundMonoMs") }
        val config = AirPlayConfig(deviceName="DiPlay Bluetooth Probe", deviceId=deviceId,
            btMac=bluetoothMac, sourceVersion="950.7.1", main=AirPlayDisplayConfig(1280,720),
            port=listener.localPort, pinInboundPorts=!settings.localHotspot, disableAudioOutput=true, microphone=false)
        endpoint = Iap2WirelessCarPlayEndpoint(network.ssid,network.passphrase,network.channel,network.security,
            listOf(checkNotNull(host.hostAddress)),listener.localPort,deviceId,identity.publicKeyHex,
            config.sourceVersion, network.accessPointBssid)
        // Bind only above; accepting protocol traffic and mDNS publication start after the join.
        return {
            media.setIapTunnelHandler { stream ->
                if (closed.get() || cancelled.get() || !verifying.get()) false else {
                    executor.execute { runTunnel(stream) }; true
                }
            }
            executor.execute {
                while (!closed.get() && !receiverFailed.get()) try {
                    val socket = listener.accept()
                    val acceptedMonoMs = SystemClock.elapsedRealtime()
                    if (!socket.inetAddress.isLoopbackAddress && socket.inetAddress != socket.localAddress)
                        log("Wi-Fi TCP 已接入 peer=${socket.inetAddress.hostAddress} monoMs=$acceptedMonoMs")
                    val session = AirPlaySession(socket,config,identity,pairings,mfi,
                        object : AirPlaySessionListener {
                            override fun onSessionActive(session: AirPlaySession) {
                                val activeMonoMs = SystemClock.elapsedRealtime()
                                log("Wi-Fi AirPlay 会话已激活（非画面验收） monoMs=$activeMonoMs")
                            }
                            override fun onSessionEnded(session: AirPlaySession) { sessions.remove(session) }
                            override fun onTransportError(message: String) { log("Wi-Fi transport error=$message") }
                            // Existing session logs may contain decoded request data: only emit stage labels.
                            override fun onDebugLog(message: String) {
                                if (message.startsWith("AirPlay iAP SETUP")) {
                                    val setupMonoMs = SystemClock.elapsedRealtime()
                                    log("Wi-Fi 收到 type130 iAP tunnel SETUP monoMs=$setupMonoMs")
                                }
                            }
                        },media)
                    sessions.add(session)
                    if (closed.get() || receiverFailed.get()) session.close() else session.start()
                } catch (_: SocketTimeoutException) { /* bounded poll */ }
                catch (failure: Exception) { if (!closed.get()) { log("Wi-Fi listener failure=${failure.javaClass.simpleName}"); break } }
            }
            bonjour = CarPlayBonjour(context,config,identity,host.hostAddress,
                useInterfaceMdns=true, avoidIpv4ReverseLookup=settings.localHotspot).also {
                    it.timingLog = { message ->
                        val timingMonoMs = SystemClock.elapsedRealtime()
                        log("RECEIVER_MDNS_TIMING $message monoMs=$timingMonoMs")
                    }
                }
            // Keep ownership before start(), so a partial mDNS failure is cleaned up too.
            checkReceiverActive()
            bonjour!!.start()
            // start() completed publication setup; discovery/runtime authentication remain asynchronous.
            val mdnsReadyMonoMs = SystemClock.elapsedRealtime()
            log("RECEIVER_MDNS_READY monoMs=$mdnsReadyMonoMs")
            log("真实接收端已监听 address=${host.hostAddress} port=${listener.localPort} " +
                "channel=${network.channel} monoMs=$mdnsReadyMonoMs；请关闭其他 DiPlay 会话，并保持车机和 iPhone 在同一 Wi-Fi")
        }
    }

    private fun identityConfig(identity: AirPlayIdentity, bluetoothMac: String, ssid: String) =
        Iap2IdentificationConfig(name="DiPlay Bluetooth Probe", modelIdentifier="DiPlay",
            manufacturer="xcertplay", serialNumber=identity.pairingId, firmwareVersion="0.9.0",
            hardwareVersion="Pioneer", wireless=Iap2WirelessIdentification(bluetoothMac, ssid))

    fun verify(stream: BlockingDuplexByteStream) {
        // Startup can include OEM hotspot initialization. The runtime handover budget starts
        // only after the receiver barrier, rather than being consumed while the AP initializes.
        endNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(360)
        verifying.set(true)
        val channel = Iap2Session.openWireless(stream,"pioneer-bluetooth",::safeTrace)
        controls.add(channel)
        // Cancellation also interrupts identification/MFi recv, rather than waiting for its timeout.
        executor.execute {
            try {
                while (verifying.get() && !closed.get() && !cancelled.get() && !receiverFailed.get() && System.nanoTime()<endNanos) Thread.sleep(100)
                channel.close()
                controls.filter { it !== channel }.forEach { it.close() }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        var ready = false
        var result: Iap2WirelessControlResult? = null
        try {
            ready = channel.awaitReady(15000)
            check(ready) { "iAP2 链路未就绪" }
            if (!identificationPreparedEarly) awaitReceiver(channel)
            val client = Iap2WirelessControlClient(channel,Iap2MfiAuthenticationClient(mfi))
            val authentication = client.authenticate(identification, onProgress={ log(it) })
            val authReadyMonoMs = SystemClock.elapsedRealtime()
            subscribed.set(true)
            log("BT_AUTH_READY 蓝牙身份识别、MFi AA05、订阅均已完成 monoMs=$authReadyMonoMs")
            val waitStarted = System.nanoTime()
            awaitReceiver(channel)
            check(!closed.get() && !cancelled.get() && !channel.isClosed) { "测试已停止或蓝牙链路已关闭" }
            hotspot!!.validateReady()
            validateReceiverCredentials()
            check(!settings.localHotspot || ProbeHotspotControl.enabled(context)) { "用户已关闭车机热点，停止参数下发" }
            if (settings.localHotspot) {
                val hint = ProbeApChannelAudit.read(context, { closed.get() || cancelled.get() }, log)
                val prior = endpoint
                endpoint = Iap2WirelessCarPlayEndpoint(prior.ssid, prior.passphrase, hint?.channel ?: 0,
                    prior.security, prior.ipAddresses, prior.airPlayPort, prior.deviceIdentifier,
                    prior.publicKey, prior.sourceVersion, prior.accessPointBssid)
            }
            val gateOpenMonoMs = SystemClock.elapsedRealtime()
            val gateWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-waitStarted)
            log("WIFI_PUBLISH_GATE_OPEN waitMs=$gateWaitMs monoMs=$gateOpenMonoMs")
            endNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            result = client.run(
                identification, endpoint, timeoutMillis=90000,
                preparedAuthentication=authentication,
                beforeStartSession={
                    check(!settings.localHotspot || ProbeHotspotControl.enabled(context)) { "用户已关闭热点，停止StartSession" }
                    hotspot!!.validateReady()
                    validateReceiverCredentials()
                },
                onStartSessionSent={
                    val sentMonoMs = SystemClock.elapsedRealtime()
                    log("蓝牙 CarPlay StartSession 已发送 monoMs=$sentMonoMs")
                },
                onProgress={ log(it) })
            // Give a successful Bluetooth delivery a bounded window to produce an authenticated
            // Wi-Fi runtime tunnel; a TCP accept alone is insufficient.
            while (!runtimeReady.get() && !cancelled.get() && System.nanoTime()<endNanos) Thread.sleep(200)
        } finally {
            val evidence = BluetoothBootstrapEvidence(ready,subscribed.get(),
                result?.wifiConfigurationsSent ?: 0,result?.carPlayStartSessionsSent ?: 0,
                result?.transportNotificationSeen ?: false,result?.postTransportWiFiConfigurationsSent ?: 0,
                result?.wirelessCarPlayAvailableSeen ?: false,runtimeReady.get())
            if (cancelled.get()) log("用户取消测试：本次结果只代表取消前已观察到的阶段")
            workVerified = evidence.bluetoothWorkVerified
            val resultMonoMs = SystemClock.elapsedRealtime()
            log("TEST_RESULT bluetoothControlComplete=${evidence.bluetoothControlComplete} wifiRuntimeAuthenticated=${evidence.wifiRuntimeAuthenticated} bluetoothWorkVerified=$workVerified monoMs=$resultMonoMs")
            log("蓝牙阶段结果 $evidence")
            log("bluetoothControlComplete=${evidence.bluetoothControlComplete} " +
                "wifiRuntimeAuthenticated=${evidence.wifiRuntimeAuthenticated} " +
                "bluetoothWorkVerified=${evidence.bluetoothWorkVerified}")
            log("仅当 bluetoothWorkVerified=true 才确认蓝牙控制步骤及真实 Wi-Fi 接管均通过；画面/音频另行验收")
            verifying.set(false)
            channel.close(); controls.remove(channel)
        }
    }
    private fun awaitReceiver(channel: Iap2Session) {
        val preparation = receiverPreparation ?: return
        val gateWaitMonoMs = SystemClock.elapsedRealtime()
        log("WIFI_PUBLISH_GATE_WAIT 等待热点、频段、防火墙及接收端就绪 monoMs=$gateWaitMonoMs")
        awaitProbeReceiver(preparation, endNanos) {
            !closed.get() && !cancelled.get() && !channel.isClosed
        }
    }
    private fun runTunnel(stream: BlockingDuplexByteStream) {
        if (closed.get() || cancelled.get() || receiverFailed.get()) { stream.close(); return }
        val channel = Iap2Session.openTunnel(stream,"probe-wifi-tunnel",::safeTrace)
        controls.add(channel)
        try {
            checkReceiverActive()
            check(channel.awaitReady(15000)) { "Wi-Fi tunnel link not ready" }
            Iap2WirelessControlClient(channel,Iap2MfiAuthenticationClient(mfi)).run(
                identification,endpoint,timeoutMillis=90000,
                onReady={
                    val runtimeReadyMonoMs = SystemClock.elapsedRealtime()
                    runtimeReady.set(true)
                    log("Wi-Fi tunnel 身份识别及 MFi AA05 完成：真实交接已确认 monoMs=$runtimeReadyMonoMs")
                },
                onProgress={ log("Wi-Fi tunnel $it") })
        } catch (failure: Exception) { if (!closed.get() && !cancelled.get()) log("Wi-Fi tunnel 未完成：${failure.javaClass.simpleName}: ${failure.message}") }
        finally { channel.close(); controls.remove(channel) }
    }
    private fun safeTrace(text: String) {
        // Frame header only, never TLVs/raw body (Wi-Fi password, certificates/signatures).
        log(text.substringBefore('\n').substringBefore(" FAILED:") )
    }
    private fun closeProtocolResources() {
        runCatching { server?.close() }
        controls.forEach { runCatching { it.close() } }
        sessions.forEach { runCatching { it.close() } }
    }
    private fun closeReceiver() {
        runCatching { server?.close() }; runCatching { bonjour?.close() }
        media.setIapTunnelHandler(null)
        runCatching { hotspot?.close() }
    }
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        receiverPreparation?.cancel(true)
        networkPreparation?.cancel(true)
        // Close protocol resources before waiting for slow mDNS teardown/the preparation lock.
        closeProtocolResources()
        synchronized(receiverLock) { closeReceiver() }
        executor.shutdownNow()
    }
}
