package com.shilapi.xcertplay.n5relay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.IBinder
import android.util.Log
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * N5 中转服务：
 * 1) 加入车机热点（SSID/密码来自 SharedPreferences 或启动 extras）；
 * 2) 每个"本地端口=目标端口"配置开一个转发（accept → 连接 host:targetPort → 双向管道）。
 * Mac 侧用 `adb -s <N5> shell am start-foreground-service ... --es ssid ... --es pass ... --es forwards ...` 驱动。
 */
class RelayService : Service() {
    companion object {
        private const val TAG = "N5Relay"
        private const val DEFAULT_HOST = "192.168.43.1"
        private const val DEFAULT_FORWARDS = "15555=5555,18721=8721"
    }

    private val executor = Executors.newCachedThreadPool()
    private val servers = mutableListOf<ServerSocket>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 前台服务：避免 Android 6 Doze/后台清理杀掉中转（根因修复）。
        val notification = android.app.Notification.Builder(this)
            .setContentTitle("N5 中转运行中")
            .setContentText("CarPlay 调试通道转发")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build()
        startForeground(41, notification)
        val prefs = getSharedPreferences("relay", Context.MODE_PRIVATE)
        intent?.getStringExtra("ssid")?.let { prefs.edit().putString("ssid", it).apply() }
        intent?.getStringExtra("pass")?.let { prefs.edit().putString("pass", it).apply() }
        intent?.getStringExtra("host")?.let { prefs.edit().putString("host", it).apply() }
        intent?.getStringExtra("forwards")?.let { prefs.edit().putString("forwards", it).apply() }
        intent?.getStringExtra("static_ipv4")?.let { prefs.edit().putString("static_ipv4", it).apply() }
        val staticIpv4 = prefs.getString("static_ipv4", "").orEmpty()
        val ssid = prefs.getString("ssid", "") ?: ""
        val pass = prefs.getString("pass", "") ?: ""
        val host = prefs.getString("host", DEFAULT_HOST) ?: DEFAULT_HOST
        val forwards = prefs.getString("forwards", DEFAULT_FORWARDS) ?: DEFAULT_FORWARDS
        executor.execute {
            // 新配置到达时先关闭旧转发，避免端口占用。
            synchronized(servers) { servers.forEach { runCatching { it.close() } }; servers.clear() }
            if (ssid.isNotBlank()) joinNetwork(ssid, pass, staticIpv4)
            startRelays(host, forwards)
        }
        return START_NOT_STICKY
    }

    private fun joinNetwork(ssid: String, pass: String, staticIpv4: String) {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        Log.i(TAG, "join $ssid")
        runCatching {
            if (!wifi.isWifiEnabled) wifi.isWifiEnabled = true
            val config = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$pass\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
            }
            if (staticIpv4.isNotBlank()) {
                require(staticIpv4.matches(Regex("192\\.168\\.43\\.[0-9]{1,3}")))
                require(staticIpv4.substringAfterLast('.').toInt() in 2..254)
                val staticType = Class.forName("android.net.StaticIpConfiguration")
                val staticConfig = staticType.getConstructor().newInstance()
                staticType.getField("ipAddress").set(staticConfig,
                    Class.forName("android.net.LinkAddress").getConstructor(java.net.InetAddress::class.java, Int::class.javaPrimitiveType)
                        .newInstance(java.net.InetAddress.getByName(staticIpv4), 24))
                staticType.getField("gateway").set(staticConfig, java.net.InetAddress.getByName(hostAddress()))
                val assignmentType = Class.forName("android.net.IpConfiguration\$IpAssignment")
                val proxyType = Class.forName("android.net.IpConfiguration\$ProxySettings")
                val ipType = Class.forName("android.net.IpConfiguration")
                val assigned = assignmentType.enumConstants.first { it.toString() == "STATIC" }
                val noProxy = proxyType.enumConstants.first { it.toString() == "NONE" }
                val ip = ipType.getConstructor(assignmentType, proxyType, staticType,
                    Class.forName("android.net.ProxyInfo")).newInstance(assigned, noProxy, staticConfig, null)
                WifiConfiguration::class.java.getMethod("setIpConfiguration", ipType).invoke(config, ip)
                Log.i(TAG, "debug static IPv4 enabled: $staticIpv4/24")
            }
            val netId = runCatching {
                val method = wifi.javaClass.getMethod("addNetwork", WifiConfiguration::class.java)
                (method.invoke(wifi, config) as Int)
            }.getOrElse { wifi.addNetwork(config) }
            if (netId >= 0) {
                wifi.disconnect()
                wifi.enableNetwork(netId, true)
                wifi.reconnect()
            }
        }.onFailure { Log.e(TAG, "join failed", it) }
    }

    private fun hostAddress() = "192.168.43.1"

    private fun startRelays(host: String, forwards: String) {
        for (entry in forwards.split(',')) {
            val parts = entry.trim().split('=')
            if (parts.size != 2) continue
            val localPort = parts[0].toIntOrNull() ?: continue
            val targetPort = parts[1].toIntOrNull() ?: continue
            executor.execute {
                runCatching {
                    val server = ServerSocket(localPort)
                    servers += server
                    Log.i(TAG, "relay $localPort -> $host:$targetPort")
                    while (!server.isClosed) {
                        val client = server.accept()
                        executor.execute { pipe(client, host, targetPort) }
                    }
                }.onFailure { Log.e(TAG, "relay $localPort failed", it) }
            }
        }
    }

    private fun pipe(client: Socket, host: String, targetPort: Int) {
        val upstream = Socket()
        try {
            upstream.connect(java.net.InetSocketAddress(host, targetPort), 3000)
            RelayDuplex.run(client,upstream)
        } catch (failure: Exception) {
            Log.w(TAG, "pipe failed: ${failure.message}")
        } finally {
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
    }

    override fun onDestroy() {
        servers.forEach { runCatching { it.close() } }
        super.onDestroy()
    }
}
