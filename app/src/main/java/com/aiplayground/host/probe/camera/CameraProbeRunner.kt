package com.aiplayground.host.probe.camera

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.aiplayground.host.probe.virtualorigin.ProbeCheck
import com.aiplayground.host.probe.virtualorigin.ProbeOriginWebView
import com.aiplayground.host.probe.virtualorigin.VirtualOriginConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

data class CameraProbeResult(
    val checks: List<ProbeCheck>,
    val passed: Boolean,
) {
    val passedCount: Int
        get() = checks.count { it.passed }

    fun failureSummary(limit: Int = 3): String =
        checks.asSequence()
            .filterNot { it.passed }
            .take(limit)
            .joinToString("; ") { "${it.name}: ${it.detail}" }
}

private data class PermissionAttempt(
    val origin: String,
    val resources: String,
    val allowed: Boolean,
    val reason: String,
)

/**
 * P0-04: validates the getUserMedia camera path on a virtual HTTPS origin:
 * WebChromeClient.onPermissionRequest, origin/resource/runtime/consent policy,
 * live video frame, and a second denied request.
 */
class CameraProbeRunner(
    private val activity: ComponentActivity,
    private val container: FrameLayout,
    private val statusView: TextView,
    private val scope: CoroutineScope,
) {
    val result = CompletableDeferred<CameraProbeResult>()

    private val checks = mutableListOf<ProbeCheck>()
    private val permissionAttempts = Collections.synchronizedList(mutableListOf<PermissionAttempt>())
    private val bridgeProblems = Collections.synchronizedList(mutableListOf<String>())
    private var webView: ProbeOriginWebView? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                runProbe()
            } catch (error: Throwable) {
                record("runner-exception", false, error.toString())
            } finally {
                finish()
            }
        }
    }

    fun cleanup() {
        webView?.let { view ->
            container.removeView(view)
            runCatching { view.destroy() }
        }
        webView = null
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private suspend fun runProbe() {
        val missing = ProbeOriginWebView.unsupportedFeatures()
        record(
            "webview-required-features",
            missing.isEmpty(),
            if (missing.isEmpty()) "message-listener, document-start-script, multi-profile, delete-browsing-data" else "missing: ${missing.joinToString()}",
        )
        if (missing.isNotEmpty()) return

        val runtimeGranted = hasCameraPermission()
        record(
            "android-camera-permission",
            runtimeGranted,
            "Manifest.permission.CAMERA granted=$runtimeGranted",
        )
        val runId = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val config = VirtualOriginConfig(
            appId = "camera-a",
            networkAllowed = false,
            profileName = "p0camera-$runId",
        )
        recordPolicyMatrix(config)

        val consent = AtomicBoolean(true)
        val ownOrigin = Uri.parse(config.origin)
        val foreignOrigin = Uri.parse("https://probe-b.pg.local/camera.html")
        val httpOrigin = Uri.parse("http://camera-a.pg.local/camera.html")
        val videoResources = setOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val gate = CameraPermissionGate(
            config = config,
            cameraDeclared = true,
            runtimeGranted = { hasCameraPermission() },
            userConsent = { consent.get() },
        )
        checkDecision(
            "policy-own-origin-allowed",
            gate.decide(ownOrigin, videoResources),
            allowed = true,
            reason = "camera_granted",
        )
        checkDecision(
            "policy-foreign-origin-denied",
            gate.decide(foreignOrigin, videoResources),
            allowed = false,
            reason = "origin_mismatch",
        )
        checkDecision(
            "policy-http-origin-denied",
            gate.decide(httpOrigin, videoResources),
            allowed = false,
            reason = "origin_mismatch",
        )
        checkDecision(
            "policy-runtime-permission-required",
            CameraPermissionGate(config, true, { false }, { true }).decide(ownOrigin, videoResources),
            allowed = false,
            reason = "android_camera_permission_missing",
        )
        checkDecision(
            "policy-consent-required",
            CameraPermissionGate(config, true, { true }, { false }).decide(ownOrigin, videoResources),
            allowed = false,
            reason = "user_consent_denied",
        )
        checkDecision(
            "policy-declaration-required",
            CameraPermissionGate(config, false, { true }, { true }).decide(ownOrigin, videoResources),
            allowed = false,
            reason = "camera_not_declared",
        )
        checkDecision(
            "policy-audio-resource-denied",
            gate.decide(ownOrigin, setOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)),
            allowed = false,
            reason = "unsupported_resources",
        )
        checkDecision(
            "policy-unknown-resource-denied",
            gate.decide(ownOrigin, setOf("android.webkit.resource.SOMETHING_ELSE")),
            allowed = false,
            reason = "unsupported_resources",
        )

        val successDeferred = CompletableDeferred<JSONObject>()
        val denialDeferred = CompletableDeferred<JSONObject>()
        val view = ProbeOriginWebView(activity, config)
        webView = view
        view.onBridgeMessage = { message, sourceOrigin, isMainFrame, _ ->
            val origin = sourceOrigin.toString().trimEnd('/')
            if (origin != config.origin || !isMainFrame) {
                bridgeProblems.add("origin=$origin mainFrame=$isMainFrame")
            } else {
                val data = message.data
                if (data == null) {
                    bridgeProblems.add("non-string bridge message")
                } else {
                    try {
                        val payload = JSONObject(data)
                        when (payload.optString("type")) {
                            "camera-success-report" -> successDeferred.complete(payload)
                            "camera-denial-report" -> denialDeferred.complete(payload)
                            else -> bridgeProblems.add("unexpected bridge type=${payload.optString("type")}")
                        }
                    } catch (error: Throwable) {
                        bridgeProblems.add("bad bridge message: ${error.message ?: error}")
                    }
                }
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val resources = request.resources?.toSet() ?: emptySet()
                val decision = gate.decide(request.origin, resources)
                val attempt = PermissionAttempt(
                    origin = request.origin?.toString() ?: "null",
                    resources = resources.sorted().joinToString(","),
                    allowed = decision.allowed,
                    reason = decision.reason,
                )
                permissionAttempts.add(attempt)
                Log.i(
                    LOG_TAG,
                    "PERMISSION origin=${attempt.origin} resources=${attempt.resources} " +
                        "allowed=${attempt.allowed} reason=${attempt.reason}",
                )
                val action = Runnable {
                    try {
                        if (decision.allowed) {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        } else {
                            request.deny()
                        }
                    } catch (error: Throwable) {
                        Log.i(LOG_TAG, "PERMISSION action error: $error")
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    action.run()
                } else {
                    Handler(Looper.getMainLooper()).post(action)
                }
            }
        }

        container.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.loadPath("/camera.html")

        val success = withTimeoutOrNull(30_000) { successDeferred.await() }
        if (success == null) {
            record(
                "camera-success-report",
                false,
                "timeout; attempts=${attemptsSnapshot()}; problems=${bridgeProblemsSnapshot()}",
            )
            return
        }
        record("camera-success-report", true, "received success report; attempts=${attemptsSnapshot()}")
        processPhase(success, "page", expectedOrigin = config.origin)
        recordCameraMetrics(success.optJSONObject("metrics"))
        record(
            "permission-granted",
            permissionAttempts.size == 1 &&
                permissionAttempts[0].allowed &&
                permissionAttempts[0].reason == "camera_granted" &&
                hasOriginAndVideoResource(permissionAttempts[0], config.origin),
            attemptsSnapshot(),
        )

        consent.set(false)
        try {
            view.evaluateJavascript("window.__cameraProbeRunDenied();", null)
            record("denial-phase-invoked", true, "consentGranted=false")
        } catch (error: Throwable) {
            record("denial-phase-invoked", false, error.message ?: error.toString())
            return
        }

        val denial = withTimeoutOrNull(15_000) { denialDeferred.await() }
        if (denial == null) {
            record(
                "camera-denial-report",
                false,
                "timeout; attempts=${attemptsSnapshot()}; problems=${bridgeProblemsSnapshot()}",
            )
            return
        }
        record("camera-denial-report", true, "received denial report; attempts=${attemptsSnapshot()}")
        processPhase(denial, "denial-page", expectedOrigin = config.origin)
        val denialMetrics = denial.optJSONObject("metrics")?.optJSONObject("denialResult")
        record(
            "camera-denial-error",
            denialMetrics != null && denialMetrics.optString("name") == "NotAllowedError",
            denialMetrics?.toString() ?: "missing denial metrics",
        )
        val attempts = attemptsSnapshotList()
        record(
            "permission-denied",
            attempts.size == 2 &&
                !attempts[1].allowed &&
                attempts[1].reason == "user_consent_denied" &&
                hasOriginAndVideoResource(attempts[1], config.origin),
            attemptsSnapshot(),
        )
        record(
            "permission-attempt-origins",
            attempts.isNotEmpty() && attempts.all { hasOriginAndVideoResource(it, config.origin) },
            "all attempts from ${config.origin} with VIDEO_CAPTURE only",
        )
        record(
            "bridge-source-origin",
            bridgeProblemsSnapshot().isEmpty(),
            bridgeProblemsSnapshot().ifEmpty { "both reports from ${config.origin}; mainFrame=true" },
        )
    }

    private fun recordPolicyMatrix(config: VirtualOriginConfig) {
        val ownOrigin = Uri.parse(config.origin)
        val checker = CameraPermissionGate(config, true, { true }, { true })
        val wrong = checker.decide(Uri.parse("https://probe-b.pg.local/camera.html"), setOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
        record(
            "policy-matrix-own-origin",
            checker.decide(ownOrigin, setOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)).allowed,
            "own origin allowed with camera resource",
        )
        record("policy-matrix-foreign-origin", !wrong.allowed && wrong.reason == "origin_mismatch", wrong.reason)
    }

    private fun checkDecision(
        name: String,
        decision: CameraGrantDecision,
        allowed: Boolean,
        reason: String,
    ) {
        record(name, decision.allowed == allowed && decision.reason == reason, "allowed=${decision.allowed}; reason=${decision.reason}")
    }

    private fun processPhase(report: JSONObject, prefix: String, expectedOrigin: String) {
        val origin = report.optString("origin")
        record("$prefix-origin", origin == expectedOrigin, "origin=$origin")
        val phaseResults = report.optJSONArray("results")
        var count = 0
        var failed = 0
        if (phaseResults == null) {
            record("$prefix-results", false, "missing results")
            return
        }
        for (index in 0 until phaseResults.length()) {
            val item = phaseResults.optJSONObject(index) ?: continue
            val passed = item.optBoolean("ok", false)
            count++
            if (!passed) failed++
            record("$prefix:${item.optString("name", "unknown")}", passed, item.optString("detail", ""))
        }
        record("$prefix-results", count > 0 && failed == 0, "$count checks, $failed failed")
    }

    private fun recordCameraMetrics(metrics: JSONObject?) {
        if (metrics == null) {
            record("camera-success-metrics", false, "missing metrics")
            return
        }
        Log.i(LOG_TAG, "CAMERA_METRICS " + metrics.toString())
        val track = metrics.optJSONObject("track")
        val settings = track?.optJSONObject("settings")
        val width = metrics.optInt("videoWidth")
        val height = metrics.optInt("videoHeight")
        record(
            "camera-success-metrics",
            metrics.optBoolean("secureContext", false) &&
                width > 0 &&
                height > 0 &&
                metrics.optBoolean("streamActive", false) &&
                track != null &&
                metrics.optJSONObject("frameSample") != null,
            "video=${width}x${height}; secure=${metrics.optBoolean("secureContext")}; active=${metrics.optBoolean("streamActive")}; " +
                "trackLabel=${track?.optString("label")}; settings=${settings ?: "none"}",
        )
    }

    private fun hasOriginAndVideoResource(attempt: PermissionAttempt, expectedOrigin: String): Boolean {
        return attempt.origin.trimEnd('/') == expectedOrigin.trimEnd('/') &&
            attempt.resources == PermissionRequest.RESOURCE_VIDEO_CAPTURE
    }

    private fun attemptsSnapshotList(): List<PermissionAttempt> =
        synchronized(permissionAttempts) { permissionAttempts.toList() }

    private fun attemptsSnapshot(): String =
        attemptsSnapshotList().joinToString(" ; ") {
            "origin=${it.origin}; resources=${it.resources}; allowed=${it.allowed}; reason=${it.reason}"
        }.ifEmpty { "none" }

    private fun bridgeProblemsSnapshot(): String =
        synchronized(bridgeProblems) { bridgeProblems.joinToString(" | ") }

    private fun record(name: String, passed: Boolean, detail: String = "") {
        val clean = detail.replace('\n', ' ').take(300)
        checks += ProbeCheck(name, passed, clean)
        Log.i(LOG_TAG, (if (passed) "PASS " else "FAIL ") + name + if (clean.isEmpty()) "" else " - $clean")
    }

    private fun finish() {
        val snapshot = checks.toList()
        val passed = snapshot.isNotEmpty() && snapshot.all { it.passed }
        val value = CameraProbeResult(snapshot, passed)
        val text = if (passed) {
            "P0-04 PASS (${value.passedCount}/${snapshot.size})"
        } else {
            "P0-04 FAIL (${value.passedCount}/${snapshot.size}) ${value.failureSummary()}"
        }
        statusView.text = text
        Log.i(LOG_TAG, text)
        if (!result.isCompleted) result.complete(value)
    }

    companion object {
        private const val LOG_TAG = "PGP0V2"
    }
}
