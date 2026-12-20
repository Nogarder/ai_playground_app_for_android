package com.aiplayground.host.probe.camera

import android.net.Uri
import android.webkit.PermissionRequest
import com.aiplayground.host.probe.virtualorigin.VirtualOriginConfig
import com.aiplayground.host.probe.virtualorigin.VirtualOriginContent

data class CameraGrantDecision(
    val allowed: Boolean,
    val reason: String,
)

/**
 * Host-side permission decision for a WebChromeClient camera request.
 * The probe substitutes a boolean for the product's per-app consent UI while
 * keeping all security-relevant predicates explicit and testable.
 */
class CameraPermissionGate(
    private val config: VirtualOriginConfig,
    private val cameraDeclared: Boolean,
    private val runtimeGranted: () -> Boolean,
    private val userConsent: () -> Boolean,
) {
    fun decide(origin: Uri?, resources: Set<String>): CameraGrantDecision {
        if (origin == null || !VirtualOriginContent.isOwnOrigin(origin, config)) {
            return CameraGrantDecision(false, "origin_mismatch")
        }
        if (!cameraDeclared) {
            return CameraGrantDecision(false, "camera_not_declared")
        }
        if (!runtimeGranted()) {
            return CameraGrantDecision(false, "android_camera_permission_missing")
        }
        if (!userConsent()) {
            return CameraGrantDecision(false, "user_consent_denied")
        }
        if (resources.isEmpty()) {
            return CameraGrantDecision(false, "no_resources")
        }
        if (resources.any { it != PermissionRequest.RESOURCE_VIDEO_CAPTURE }) {
            return CameraGrantDecision(false, "unsupported_resources")
        }
        return CameraGrantDecision(true, "camera_granted")
    }
}
