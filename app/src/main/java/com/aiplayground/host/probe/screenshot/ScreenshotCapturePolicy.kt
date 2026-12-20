package com.aiplayground.host.probe.screenshot

/**
 * Error precedence from DESIGN 7.4.4: session ownership, then load state, then
 * host visibility. Used by the probe to validate the decision order before the
 * full P1 screenshot API is built.
 */
object ScreenshotCapturePolicy {
    fun check(hasActiveSession: Boolean, loaded: Boolean, visible: Boolean): String? = when {
        !hasActiveSession -> "app_not_active"
        !loaded -> "not_loaded"
        !visible -> "runtime_not_visible"
        else -> null
    }
}
