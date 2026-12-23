package com.shilapi.xcertplay.btprobe

import android.app.ActivityManager
import android.content.Context

/**
 * Phase 4 HMI 协调验证（前置证据）：
 * 1) CarModeManager 反射盘点（跨进程注册接口的形态）；
 * 2) CarPlay 场景注册尝试（探针进程内执行，结果仅作参考——真实注册须在 av 进程内）；
 * 3) 当前前台画面（HMI 模式证据）。
 */
object HmiCoordinationProbe {

    private const val CAR_MODE_MANAGER = "jp.pioneer.ceam.uibase.carmodemanager.CarModeManager"

    fun carModeManagerInventory(log: (String) -> Unit): String = buildString {
        appendLine("== CarModeManager 反射盘点 ==")
        val clazz = runCatching { Class.forName(CAR_MODE_MANAGER) }.getOrElse {
            appendLine("Class.forName($CAR_MODE_MANAGER) 失败: ${it.javaClass.simpleName}（本进程不可见或类不存在）")
            return@buildString
        }
        appendLine("类可见: $CAR_MODE_MANAGER")
        val carplayMethods = clazz.methods.filter { m ->
            m.name.lowercase().contains("carplay") || m.name.lowercase().contains("transition")
        }
        if (carplayMethods.isEmpty()) {
            appendLine("未发现 carplay/transition 相关公开方法")
        } else {
            carplayMethods.forEach { m ->
                appendLine("  ${m.returnType.simpleName} ${m.name}(${m.parameterTypes.joinToString { it.simpleName }})")
            }
        }
    }

    /** 尝试调用 CarPlay 场景注册（跨进程，结果仅作参考）。 */
    fun carplayTransitionAttempt(log: (String) -> Unit): String = buildString {
        appendLine("== CarPlay 场景注册尝试（探针进程） ==")
        val clazz = runCatching { Class.forName(CAR_MODE_MANAGER) }.getOrElse {
            appendLine("类不可见，跳过")
            return@buildString
        }
        val candidates = clazz.methods.filter { m ->
            m.name.contains("CarplayTransition", ignoreCase = true) ||
                m.name.contains("registerCarplay", ignoreCase = true)
        }
        if (candidates.isEmpty()) {
            appendLine("无候选注册方法")
            return@buildString
        }
        candidates.forEach { m ->
            val args = arrayOfNulls<Any?>(m.parameterTypes.size)
            val result = runCatching { m.invoke(null, *args) }
            appendLine(
                "${m.name}(${m.parameterTypes.joinToString { it.simpleName }}) -> " +
                    result.fold(onSuccess = { "invoke 返回=$it" }, onFailure = { "失败: ${it.javaClass.simpleName}: ${it.message}" }),
            )
        }
        appendLine("注意：注册须在 av 应用进程内生效；本结果仅验证接口形态。")
    }

    /** 当前前台画面（HMI 模式证据，API25 getRunningTasks 可用）。 */
    fun foregroundActivity(context: Context): String = buildString {
        appendLine("== 当前前台画面 ==")
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = am.getRunningTasks(1)
            if (tasks.isNullOrEmpty()) appendLine("无前台任务")
            else tasks[0].topActivity?.let { appendLine("top=${it.flattenToShortString()}") }
                ?: appendLine("topActivity 为空")
        }.onFailure { appendLine("读取失败: ${it.javaClass.simpleName}: ${it.message}") }
    }
}
