package com.aiplayground.host.probe.render

import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.aiplayground.host.probe.virtualorigin.ProbeCheck
import com.aiplayground.host.probe.virtualorigin.ProbeOriginWebView
import com.aiplayground.host.probe.virtualorigin.VirtualOriginConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Collections
import kotlin.coroutines.resume

/**
 * P0-03: real Three.js + Rapier3D + Web Audio probe on a secure virtual
 * origin. The gate is activated by a synthetic tap so Web Audio sees a user
 * gesture, mirroring the template unlock flow.
 */
class RenderAudioProbeRunner(
    private val activity: ComponentActivity,
    private val container: FrameLayout,
    private val statusView: TextView,
    private val scope: CoroutineScope,
) {
    val result = CompletableDeferred<RenderAudioProbeResult>()

    private val checks = mutableListOf<ProbeCheck>()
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

    private suspend fun runProbe() {
        val missing = ProbeOriginWebView.unsupportedFeatures()
        record(
            "webview-required-features",
            missing.isEmpty(),
            if (missing.isEmpty()) "message-listener, document-start-script, multi-profile, delete-browsing-data" else "missing: ${missing.joinToString()}",
        )
        if (missing.isNotEmpty()) return

        val runId = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val config = VirtualOriginConfig(
            appId = "render-a",
            networkAllowed = false,
            profileName = "p0v3-$runId",
        )
        val reportDeferred = CompletableDeferred<JSONObject>()
        val view = ProbeOriginWebView(activity, config)
        webView = view
        view.settings.mediaPlaybackRequiresUserGesture = true
        record(
            "media-gesture-setting",
            true,
            "mediaPlaybackRequiresUserGesture=${view.settings.mediaPlaybackRequiresUserGesture}; targetSdk=${activity.applicationInfo.targetSdkVersion}",
        )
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
                        if (payload.optString("type") == "render-report") {
                            reportDeferred.complete(payload)
                        } else {
                            bridgeProblems.add("unexpected bridge type=${payload.optString("type")}")
                        }
                    } catch (error: Throwable) {
                        bridgeProblems.add("bad bridge message: ${error.message ?: error}")
                    }
                }
            }
        }
        container.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.loadPath("/render.html")

        val modulesReady = waitForExpression(view, "window.__renderProbeReady === true", 20_000)
        record("page-modules-ready", modulesReady, "awaiting gesture")
        if (!modulesReady) return

        var width = 0
        var height = 0
        val laidOut = withTimeoutOrNull(5_000) {
            while (true) {
                if (view.width > 0 && view.height > 0) {
                    width = view.width
                    height = view.height
                    return@withTimeoutOrNull true
                }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true
        record("page-laid-out", laidOut, "size=${width}x${height}")
        if (!laidOut) return

        val tapDetail = tapCenter(view, width, height)
        record("gesture-dispatched", tapDetail.startsWith("down=true;up=true"), tapDetail)

        val report = withTimeoutOrNull(30_000) { reportDeferred.await() }
        if (report == null) {
            record("report-received", false, "timeout; bridgeProblems=${bridgeProblemsSnapshot()}")
            return
        }
        record("report-received", true, "render-report via bridge")
        record(
            "bridge-source-origin",
            bridgeProblemsSnapshot().isEmpty(),
            bridgeProblemsSnapshot().ifEmpty { "origin=${config.origin}; mainFrame=true" },
        )
        processReport(report, config.origin)
    }

    private fun processReport(report: JSONObject, expectedOrigin: String) {
        val reportedOrigin = report.optString("origin")
        record("report-origin", reportedOrigin == expectedOrigin, "origin=$reportedOrigin")
        val pageResults = report.optJSONArray("results")
        var pageCount = 0
        var pageFailures = 0
        if (pageResults == null) {
            record("page-results", false, "missing results")
        } else {
            for (index in 0 until pageResults.length()) {
                val item = pageResults.optJSONObject(index) ?: continue
                val passed = item.optBoolean("ok", false)
                pageCount++
                if (!passed) pageFailures++
                record("page:" + item.optString("name", "unknown"), passed, item.optString("detail", ""))
            }
            record("page-results", pageCount > 0 && pageFailures == 0, "$pageCount checks, $pageFailures failed")
        }

        val metrics = report.optJSONObject("metrics")
        Log.i(LOG_TAG, "REPORT " + report.toString())
        if (metrics == null) {
            record("metrics-present", false, "missing metrics")
            return
        }
        record("metrics-present", true, "render/audio metrics present")
        val render = metrics.optJSONObject("render")
        if (render != null) {
            record(
                "metric-webgl2",
                render.optBoolean("webgl2", false),
                "renderer=${render.optString("renderer")}; maxTextureSize=${render.optInt("maxTextureSize")}",
            )
            record(
                "metric-three-rapier",
                render.optString("threeRevision").isNotEmpty() && render.optString("rapierVersion").isNotEmpty(),
                "three=${render.optString("threeRevision")}; rapier=${render.optString("rapierVersion")}",
            )
            record(
                "metric-raf",
                render.optInt("frames") >= 10,
                "frames=${render.optInt("frames")}; avgFps=${render.optDouble("avgFps")}; p95FrameMs=${render.optDouble("p95FrameMs")}; maxFrameMs=${render.optDouble("maxFrameMs")}; durationSec=${render.optDouble("durationSec")}",
            )
            record(
                "metric-physics",
                render.optInt("physicsSteps") >= 1,
                "physicsSteps=${render.optInt("physicsSteps")}; bodies=${render.optInt("bodyCount")}; drawCalls=${render.optInt("drawCalls")}; triangles=${render.optInt("triangles")}",
            )
            val viewport = metrics.optJSONObject("viewport")
            record(
                "metric-drawing-buffer",
                viewport != null && viewport.optInt("drawingBufferWidth") > 0 && viewport.optInt("drawingBufferHeight") > 0,
                viewport?.toString() ?: "missing viewport",
            )
        } else {
            record("render-metrics-present", false, "render metrics missing")
        }
        val audio = metrics.optJSONObject("audio")
        if (audio != null) {
            record(
                "metric-audio",
                (audio.optString("preGestureState") == "suspended" ||
                    audio.optString("preGestureState") == "running") &&
                    audio.optString("runningState") == "running" &&
                    audio.optDouble("currentTimeAdvanced") > 0.05 &&
                    audio.optString("suspendedState") == "suspended" &&
                    audio.optDouble("suspendedAdvance") < 0.05 &&
                    audio.optString("resumedState") == "running",
                "pre=${audio.optString("preGestureState")}; running=${audio.optString("runningState")}; " +
                    "playAdvance=${audio.optDouble("currentTimeAdvanced")}; suspended=${audio.optString("suspendedState")}; " +
                    "suspendedAdvance=${audio.optDouble("suspendedAdvance")}; resumed=${audio.optString("resumedState")}; " +
                    "sampleRate=${audio.optInt("sampleRate")}",
            )
        } else {
            record("audio-metrics-present", false, "audio metrics missing")
        }
    }

    private fun tapCenter(view: WebView, width: Int, height: Int): String {
        return try {
            view.requestFocus()
            val downTime = SystemClock.uptimeMillis()
            val x = width / 2f
            val y = height / 2f
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(downTime, downTime + 60, MotionEvent.ACTION_UP, x, y, 0)
            val downResult = view.dispatchTouchEvent(down)
            down.recycle()
            val upResult = view.dispatchTouchEvent(up)
            up.recycle()
            "down=$downResult;up=$upResult@${x.toInt()},${y.toInt()}"
        } catch (error: Throwable) {
            "error=${error.message ?: error}"
        }
    }

    private suspend fun waitForExpression(webView: WebView, expression: String, timeoutMs: Long): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (evalJsRaw(webView, expression) == "true") return@withTimeoutOrNull true
                delay(80)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true
    }

    private suspend fun evalJsRaw(webView: WebView, script: String): String? {
        return withTimeoutOrNull(2_500) {
            suspendCancellableCoroutine { continuation ->
                webView.evaluateJavascript(script) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
        }
    }

    private fun bridgeProblemsSnapshot(): String =
        synchronized(bridgeProblems) { bridgeProblems.joinToString(" | ") }

    private fun record(name: String, passed: Boolean, detail: String = "") {
        val clean = detail.replace('\n', ' ').take(260)
        checks += ProbeCheck(name, passed, clean)
        Log.i(LOG_TAG, (if (passed) "PASS " else "FAIL ") + name + if (clean.isEmpty()) "" else " - $clean")
    }

    private fun finish() {
        val snapshot = checks.toList()
        val passed = snapshot.isNotEmpty() && snapshot.all { it.passed }
        val value = RenderAudioProbeResult(snapshot, passed)
        val text = if (passed) {
            "P0-03 PASS (${value.passedCount}/${snapshot.size})"
        } else {
            "P0-03 FAIL (${value.passedCount}/${snapshot.size}) ${value.failureSummary()}"
        }
        statusView.text = text
        Log.i(LOG_TAG, text)
        if (!result.isCompleted) result.complete(value)
    }

    companion object {
        private const val LOG_TAG = "PGP0V3"
    }
}
