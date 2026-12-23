package com.shilapi.xcertplay.btprobe

/** Boot readiness is independent of whichever application the car restores or the user opens. */
internal object ProbeDesktopPolicy {
    fun sameBoot(recorded: String?, current: String?): Boolean =
        current != null && current.matches(Regex("[0-9a-f-]{36}")) && recorded == current

    fun ready(bootCompleted: Boolean, animationStopped: Boolean): Boolean =
        reason(bootCompleted, animationStopped) == "ready"

    fun reason(bootCompleted: Boolean, animationStopped: Boolean): String = when {
        !bootCompleted -> "boot_incomplete"
        !animationStopped -> "animation_running"
        else -> "ready"
    }
}
