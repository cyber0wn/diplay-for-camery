package com.shilapi.xcertplay.btprobe

import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** No publication may follow until preparation succeeds and the current attempt is still active. */
internal fun awaitProbeReceiver(
    preparation: Future<*>,
    deadlineNanos: Long,
    isActive: () -> Boolean,
) {
    while (true) {
        check(isActive()) { "测试已停止或蓝牙链路已关闭" }
        val remaining = deadlineNanos - System.nanoTime()
        check(remaining > 0) { "等待热点接收端超时" }
        try {
            preparation.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
            check(isActive()) { "测试已停止或蓝牙链路已关闭" }
            return
        } catch (_: TimeoutException) { /* Bounded cancellation/link checks. */ }
        catch (failure: ExecutionException) { throw failure.cause ?: failure }
    }
}
