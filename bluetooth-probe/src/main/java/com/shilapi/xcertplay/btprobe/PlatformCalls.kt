package com.shilapi.xcertplay.btprobe

import jp.pioneer.ceam.bluetooth.BlueforceService
import jp.pioneer.ceam.bluetooth.BluetoothAdapter
import jp.pioneer.ceam.widget.DebugModeServiceProxy.DebugModeServiceProxy
import jp.pioneer.ceam.widget.IPODServer.IPODController

/**
 * 车机平台库（boot classpath 提供的真实类）调用封装。
 * 编译期使用 pioneer-ceam-stubs，运行期直接链接车机上的真实实现。
 */
internal object PlatformCalls {
    const val SALES = 1
    const val SERVICE = 2
    const val DEVELOP = 3
    const val CERT_APPLE = 4
    const val CERT_GOOGLE = 5
    const val POSEIDON = 6
    const val OFF = 7

    fun bluetoothAdapter(): BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()

    fun adapterName(): String? = bluetoothAdapter()?.name

    fun getSppEnableApple(): Boolean = bluetoothAdapter()!!.sppEnableApple

    fun blueforceDefault(): BlueforceService? = BlueforceService.getDefault()

    fun ipodController(): IPODController? = IPODController.getInstance()

    fun authInfoReadResult(): Int = ipodController()!!.getAuthInfoReadResultForDiag(0)

    fun ipodAuthStatus(): Int = ipodController()!!.getIpodAuthStatus(0, 0)

    fun deviceProtocolVersion(): Int = ipodController()!!.getDeviceProtocolVersion(0, 0)

    fun getDebugModeLevel(): Int {
        val out = intArrayOf(0)
        val ok = DebugModeServiceProxy.getInstance().getDebugModeLevel(out)
        check(ok) { "getDebugModeLevel returned false" }
        return out[0]
    }

    fun setDebugModeLevel(level: Int) {
        val ok = DebugModeServiceProxy.getInstance().setDebugModeLevel(level)
        check(ok) { "setDebugModeLevel returned false" }
    }

    fun setADBonUSB(on: Boolean) {
        val ok = DebugModeServiceProxy.getInstance().setADBonUSB(if (on) 1 else 0)
        check(ok) { "setADBonUSB returned false" }
    }

    /** DataManager 键：ADB On USB 持久化设置（反射，类在 boot classpath）。 */
    private const val ADB_KEY = "9##1#1#FAL#ADB_ON_USB_DEBUG"

    fun dataManagerSetAdb(on: Boolean) {
        val dm = Class.forName("jp.pioneer.ceam.DataManager.DataManager")
            .getMethod("getInstance").invoke(null)
        val bytes = byteArrayOf(if (on) 1 else 0)
        val set = dm.javaClass.getMethod("SetDataInfo", String::class.java, ByteArray::class.java, Int::class.java)
        val result = set.invoke(dm, ADB_KEY, bytes, 1) as Int
        check(result == 0) { "DataManager.SetDataInfo returned $result" }
    }

    fun dataManagerGetAdb(): Boolean? = runCatching {
        val dm = Class.forName("jp.pioneer.ceam.DataManager.DataManager")
            .getMethod("getInstance").invoke(null)
        val bytes = byteArrayOf(0)
        val get = dm.javaClass.getMethod("GetDataInfo", String::class.java, ByteArray::class.java, Int::class.java)
        val result = get.invoke(dm, ADB_KEY, bytes, 1) as Int
        if (result != 0) null else bytes[0] != 0.toByte()
    }.getOrNull()
}
