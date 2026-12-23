package com.shilapi.xcertplay.btprobe

import org.json.JSONObject

/** Read the two boot properties without DUMP permission, window queries or root startup. */
internal class ProbeDesktopLocalSnapshot {
    private val getProperty by lazy {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
    }

    fun read(active: () -> Boolean): JSONObject {
        check(active() && !Thread.currentThread().isInterrupted) { "启动状态检测已取消" }
        val completed = getProperty.invoke(null, "sys.boot_completed", "") == "1"
        val stopped = getProperty.invoke(null, "init.svc.bootanim", "") == "stopped"
        check(active() && !Thread.currentThread().isInterrupted) { "启动状态检测已取消" }
        return JSONObject().put("source", "uid_properties")
            .put("bootCompleted", completed).put("animationStopped", stopped)
    }
}
