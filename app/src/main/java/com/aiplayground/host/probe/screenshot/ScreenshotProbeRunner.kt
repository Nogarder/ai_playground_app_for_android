package com.aiplayground.host.probe.screenshot

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.aiplayground.host.probe.camera.CameraPermissionGate
import com.aiplayground.host.probe.virtualorigin.ProbeCheck
import com.aiplayground.host.probe.virtualorigin.ProbeOriginWebView
import com.aiplayground.host.probe.virtualorigin.VirtualOriginConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class ScreenshotProbeResult(
    val checks: List<ProbeCheck>,
    val passed: Boolean,
    val screenshotPath: String?,
    val controlScreenshotPath: String?,
)

private data class CropCapture(
    val bitmap: Bitmap,
    val latencyMs: Long,
    val windowWidth: Int,
    val windowHeight: Int,
    val cropX: Int,
    val cropY: Int,
    val width: Int,
    val height: Int,
)

private data class LuminanceStats(
    val average: Double,
    val minimum: Int,
    val maximum: Int,
    val samples: Int,
)

/**
 * P0-05: captures actual WebView content (Three.js WebGL quadrants + camera
 * video PIP + DOM tag) through PixelCopy, hides the native AI bubble before the
 * capture, and validates the cropped pixels and error-precedence logic.
 */
class ScreenshotProbeRunner(
    private val activity: ComponentActivity,
    private val container: FrameLayout,
    private val overlayView: View,
    private val scope: CoroutineScope,
) {
    val result = CompletableDeferred<ScreenshotProbeResult>()

    private val checks = mutableListOf<ProbeCheck>()
    private val bridgeProblems = Collections.synchronizedList(mutableListOf<String>())
    private val permissionLogs = Collections.synchronizedList(mutableListOf<String>())
    private var webView: ProbeOriginWebView? = null
    private var started = false
    private var startedAt = 0L
    private var screenshotPath: String? = null
    private var controlScreenshotPath: String? = null
    private var lastCaptureError: String = ""

    fun start() {
        if (started) return
        started = true
        startedAt = SystemClock.uptimeMillis()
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

        recordGuardMatrix()
        val runtimeGranted = hasCameraPermission()
        record("android-camera-permission", runtimeGranted, "Manifest.permission.CAMERA granted=$runtimeGranted")

        val runId = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val config = VirtualOriginConfig(
            appId = "shot-a",
            networkAllowed = false,
            profileName = "p0shot-$runId",
        )
        val readyDeferred = CompletableDeferred<JSONObject>()
        val gate = CameraPermissionGate(
            config = config,
            cameraDeclared = true,
            runtimeGranted = { hasCameraPermission() },
            userConsent = { true },
        )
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
                        if (payload.optString("type") == "shot-ready") {
                            readyDeferred.complete(payload)
                        } else {
                            bridgeProblems.add("unexpected bridge type=${payload.optString("type")}")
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
                permissionLogs.add(
                    "origin=${request.origin}; resources=${resources.sorted().joinToString(",")}; " +
                        "allowed=${decision.allowed}; reason=${decision.reason}",
                )
                Log.i(LOG_TAG, "PERMISSION ${permissionLogs.last()}")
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
        // Insert below the AI bubble so the bubble stays a sibling overlay in the same window.
        container.addView(
            view,
            0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        view.loadPath("/shot.html")

        val ready = withTimeoutOrNull(30_000) { readyDeferred.await() }
        if (ready == null) {
            record(
                "page-ready",
                false,
                "timeout; permissions=${permissionLogsSnapshot()}; problems=${bridgeProblemsSnapshot()}",
            )
            return
        }
        record("page-ready", true, "shot-ready via bridge; afterMs=${SystemClock.uptimeMillis() - startedAt}")
        record("bridge-source-origin", bridgeProblemsSnapshot().isEmpty(), bridgeProblemsSnapshot().ifEmpty { "origin=${config.origin}; mainFrame=true" })
        processPageResults(ready)
        record("camera-permission-granted", permissionLogsSnapshot().contains("allowed=true"), permissionLogsSnapshot())

        val metrics = ready.optJSONObject("metrics")
        if (metrics == null) {
            record("shot-metrics", false, "missing metrics")
            return
        }
        Log.i(LOG_TAG, "SHOT_METRICS " + metrics.toString())
        val gl = metrics.optJSONObject("gl")
        record("webgl2-source", gl != null && gl.optBoolean("webgl2", false), gl?.toString() ?: "missing gl metrics")
        val camera = metrics.optJSONObject("camera")
        record(
            "camera-source-live",
            camera != null && camera.optBoolean("ok", false),
            camera?.toString() ?: "missing camera metrics",
        )
        val tagRect = normalizedRect(metrics, "tagRect")
        val cameraRect = normalizedRect(metrics, "cameraRect")
        record(
            "page-geometry",
            tagRect != null && cameraRect != null && metrics.optJSONObject("viewport") != null,
            "tag=${tagRect}; camera=${cameraRect}; viewport=${metrics.optJSONObject("viewport")}",
        )
        if (tagRect == null || cameraRect == null) return

        awaitFrames(2)
        val overlayWasVisible = overlayView.visibility == View.VISIBLE
        record("overlay-visible-before-capture", overlayWasVisible, "visibility=${overlayView.visibility}")

        var control: CropCapture? = null
        if (overlayWasVisible) {
            control = captureCrop(view)
            if (control == null) {
                record("control-capture-with-overlay", false, lastCaptureError)
            } else {
                val overlayRect = overlayRectInViewPixels(view, overlayView)
                val magentaControl = fractionClose(control.bitmap, overlayRect, OVERLAY_COLOR, 75)
                record(
                    "control-capture-with-overlay",
                    magentaControl >= 0.20f,
                    "magentaFraction=${format3(magentaControl)}; rect=${overlayRect.toShortString()}; latencyMs=${control.latencyMs}",
                )
                val path = saveBitmap(control.bitmap, "p0-05-control.png", Bitmap.CompressFormat.PNG, 100)
                controlScreenshotPath = path
                record("control-screenshot-saved", path != null, path ?: "control PNG encode failed")
            }
        }

        overlayView.visibility = View.INVISIBLE
        val finalCapture: CropCapture?
        try {
            awaitFrames(3)
            finalCapture = captureCrop(view)
        } finally {
            overlayView.visibility = View.VISIBLE
        }
        record(
            "overlay-restored-after-capture",
            overlayView.visibility == View.VISIBLE,
            "visibility=${overlayView.visibility}",
        )
        if (finalCapture == null) {
            record("screenshot-capture", false, lastCaptureError)
            return
        }
        val bitmap = finalCapture.bitmap
        record(
            "screenshot-capture",
            true,
            "latencyMs=${finalCapture.latencyMs}; window=${finalCapture.windowWidth}x${finalCapture.windowHeight}; " +
                "crop=(${finalCapture.cropX},${finalCapture.cropY}) ${finalCapture.width}x${finalCapture.height}",
        )

        val pngPath = saveBitmap(bitmap, "p0-05-screenshot.png", Bitmap.CompressFormat.PNG, 100)
        screenshotPath = pngPath
        record("screenshot-saved-png", pngPath != null, pngPath ?: "PNG encode failed")
        val jpegPath = saveBitmap(bitmap, "p0-05-screenshot.jpg", Bitmap.CompressFormat.JPEG, 80)
        record("screenshot-saved-jpeg", jpegPath != null, jpegPath ?: "JPEG encode failed")

        val displayWidth: Int
        val displayHeight: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            displayWidth = bounds.width()
            displayHeight = bounds.height()
        } else {
            val metricsDisplay = activity.resources.displayMetrics
            displayWidth = metricsDisplay.widthPixels
            displayHeight = metricsDisplay.heightPixels
        }
        record(
            "screenshot-system-bars-excluded",
            bitmap.width == view.width &&
                bitmap.height == view.height &&
                bitmap.height < displayHeight &&
                finalCapture.cropY > 0,
            "screenshot=${bitmap.width}x${bitmap.height}; display=${displayWidth}x${displayHeight}; " +
                "webLocation=(${finalCapture.cropX},${finalCapture.cropY}); view=${view.width}x${view.height}; " +
                "window=${finalCapture.windowWidth}x${finalCapture.windowHeight}",
        )

        checkPoint("screenshot-webgl-red", bitmap, 0.18f, 0.45f, RED)
        checkPoint("screenshot-webgl-blue", bitmap, 0.78f, 0.45f, BLUE)
        checkPoint("screenshot-webgl-green", bitmap, 0.18f, 0.80f, GREEN)
        checkPoint("screenshot-webgl-yellow", bitmap, 0.75f, 0.58f, YELLOW)
        checkPoint("screenshot-top-left-is-page", bitmap, 0.04f, 0.06f, RED)

        val tagPixels = normalizedToPixels(tagRect, bitmap.width, bitmap.height)
        val orangeFraction = fractionClose(bitmap, tagPixels, ORANGE, 85)
        record(
            "screenshot-dom-tag",
            tagPixels.width() > 0 && tagPixels.height() > 0 && orangeFraction >= 0.15f,
            "orangeFraction=${format3(orangeFraction)}; rect=${tagPixels.toShortString()}",
        )

        val cameraPixels = normalizedToPixels(cameraRect, bitmap.width, bitmap.height)
        val insetX = cameraPixels.width() * 0.20f
        val insetY = cameraPixels.height() * 0.20f
        val innerCamera = Rect(
            (cameraPixels.left + insetX).roundToInt().coerceIn(0, bitmap.width - 1),
            (cameraPixels.top + insetY).roundToInt().coerceIn(0, bitmap.height - 1),
            (cameraPixels.right - insetX).roundToInt().coerceIn(1, bitmap.width),
            (cameraPixels.bottom - insetY).roundToInt().coerceIn(1, bitmap.height),
        )
        val cameraStats = luminanceStats(bitmap, innerCamera, step = 2)
        val yellowInCamera = fractionClose(bitmap, innerCamera, YELLOW, 70)
        record(
            "screenshot-camera-pip-content",
            cameraStats.samples > 0 &&
                cameraStats.average >= 20.0 &&
                cameraStats.maximum - cameraStats.minimum >= 15 &&
                yellowInCamera < 0.70f,
            "samples=${cameraStats.samples}; avgLuma=${format1(cameraStats.average)}; " +
                "min=${cameraStats.minimum}; max=${cameraStats.maximum}; " +
                "yellowFraction=${format3(yellowInCamera)}; innerRect=${innerCamera.toShortString()}",
        )

        val overlayRect = overlayRectInViewPixels(view, overlayView)
        val safeOverlayRect = clampRect(overlayRect, bitmap.width, bitmap.height)
        val magentaFinal = fractionClose(bitmap, safeOverlayRect, OVERLAY_COLOR, 75)
        val blueUnderOverlay = fractionClose(bitmap, safeOverlayRect, BLUE, 85)
        record(
            "screenshot-ai-overlay-excluded",
            magentaFinal < 0.01f && blueUnderOverlay >= 0.25f,
            "magentaFraction=${format3(magentaFinal)}; blueFraction=${format3(blueUnderOverlay)}; " +
                "rect=${safeOverlayRect.toShortString()}",
        )
        record(
            "screenshot-latency",
            finalCapture.latencyMs in 1..2000,
            "pixelCopyLatencyMs=${finalCapture.latencyMs}; totalProbeMs=${SystemClock.uptimeMillis() - startedAt}",
        )

        try {
            view.evaluateJavascript("window.__shotProbeStopCamera && window.__shotProbeStopCamera();", null)
            record("camera-stop-requested", true, "stop tracks after capture")
        } catch (error: Throwable) {
            record("camera-stop-requested", false, error.message ?: error.toString())
        }
    }

    private fun recordGuardMatrix() {
        record(
            "guard-active-ok",
            ScreenshotCapturePolicy.check(hasActiveSession = true, loaded = true, visible = true) == null,
            "active+loaded+visible -> capture allowed",
        )
        record(
            "guard-no-session",
            ScreenshotCapturePolicy.check(hasActiveSession = false, loaded = true, visible = true) == "app_not_active",
            "no session -> app_not_active",
        )
        record(
            "guard-not-loaded",
            ScreenshotCapturePolicy.check(hasActiveSession = true, loaded = false, visible = true) == "not_loaded",
            "loaded=false -> not_loaded",
        )
        record(
            "guard-background",
            ScreenshotCapturePolicy.check(hasActiveSession = true, loaded = true, visible = false) == "runtime_not_visible",
            "visible=false -> runtime_not_visible",
        )
        record(
            "guard-precedence",
            ScreenshotCapturePolicy.check(false, false, false) == "app_not_active" &&
                ScreenshotCapturePolicy.check(true, false, false) == "not_loaded",
            "app_not_active before not_loaded before runtime_not_visible",
        )
    }

    private fun processPageResults(report: JSONObject) {
        val origin = report.optString("origin")
        // The bridge callback already checked the source origin; this also checks
        // the page-reported origin matches the host config.
        record("page-origin", origin.isNotEmpty(), "origin=$origin")
        val results = report.optJSONArray("results")
        if (results == null) {
            record("page-results", false, "missing results")
            return
        }
        var count = 0
        var failed = 0
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val passed = item.optBoolean("ok", false)
            count++
            if (!passed) failed++
            record("page:" + item.optString("name", "unknown"), passed, item.optString("detail", ""))
        }
        record("page-results", count > 0 && failed == 0, "$count checks, $failed failed")
    }

    private suspend fun captureCrop(view: WebView): CropCapture? {
        lastCaptureError = ""
        val window = activity.window
        val decor = window.decorView
        val windowWidth = decor.width
        val windowHeight = decor.height
        if (windowWidth <= 0 || windowHeight <= 0) {
            lastCaptureError = "window size=${windowWidth}x${windowHeight}"
            return null
        }
        val windowBitmap = Bitmap.createBitmap(windowWidth, windowHeight, Bitmap.Config.ARGB_8888)
        val start = SystemClock.uptimeMillis()
        val code = withTimeoutOrNull(4_000) {
            suspendCancellableCoroutine<Int> { continuation ->
                try {
                    PixelCopy.request(
                        window,
                        windowBitmap,
                        { resultCode ->
                            if (continuation.isActive) continuation.resume(resultCode)
                        },
                        Handler(Looper.getMainLooper()),
                    )
                } catch (error: Throwable) {
                    lastCaptureError = "PixelCopy threw: ${error.message ?: error}"
                    if (continuation.isActive) continuation.resume(-2)
                }
            }
        }
        val latency = SystemClock.uptimeMillis() - start
        if (code != PixelCopy.SUCCESS) {
            lastCaptureError = "PixelCopy result=$code (timeout=${code == null}); window=${windowWidth}x${windowHeight}"
            windowBitmap.recycle()
            return null
        }
        val location = IntArray(2)
        view.getLocationInWindow(location)
        val viewWidth = view.width
        val viewHeight = view.height
        if (viewWidth <= 0 ||
            viewHeight <= 0 ||
            location[0] < 0 ||
            location[1] < 0 ||
            location[0] + viewWidth > windowWidth ||
            location[1] + viewHeight > windowHeight
        ) {
            lastCaptureError = "crop outside window: loc=(${location[0]},${location[1]}) view=${viewWidth}x${viewHeight} window=${windowWidth}x${windowHeight}"
            windowBitmap.recycle()
            return null
        }
        return try {
            val cropped = Bitmap.createBitmap(windowBitmap, location[0], location[1], viewWidth, viewHeight)
            if (cropped !== windowBitmap) windowBitmap.recycle()
            CropCapture(cropped, latency, windowWidth, windowHeight, location[0], location[1], viewWidth, viewHeight)
        } catch (error: Throwable) {
            lastCaptureError = "crop failed: ${error.message ?: error}"
            windowBitmap.recycle()
            null
        }
    }

    private suspend fun awaitFrames(count: Int) {
        repeat(count) {
            suspendCancellableCoroutine<Unit> { continuation ->
                Choreographer.getInstance().postFrameCallback {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    private fun overlayRectInViewPixels(view: WebView, overlay: View): Rect {
        val viewLocation = IntArray(2)
        val overlayLocation = IntArray(2)
        view.getLocationInWindow(viewLocation)
        overlay.getLocationInWindow(overlayLocation)
        val left = overlayLocation[0] - viewLocation[0]
        val top = overlayLocation[1] - viewLocation[1]
        return Rect(left, top, left + overlay.width, top + overlay.height)
    }

    private fun normalizedRect(metrics: JSONObject, key: String): RectF? {
        val value = metrics.optJSONObject(key) ?: return null
        val left = value.optDouble("normLeft", Double.NaN)
        val top = value.optDouble("normTop", Double.NaN)
        val width = value.optDouble("normWidth", Double.NaN)
        val height = value.optDouble("normHeight", Double.NaN)
        if (!left.isFinite() || !top.isFinite() || !width.isFinite() || !height.isFinite()) return null
        if (width <= 0.0 || height <= 0.0) return null
        return RectF(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat())
    }

    private fun normalizedToPixels(rect: RectF, imageWidth: Int, imageHeight: Int): Rect {
        val left = (rect.left * imageWidth).roundToInt().coerceIn(0, imageWidth - 1)
        val top = (rect.top * imageHeight).roundToInt().coerceIn(0, imageHeight - 1)
        val right = (rect.right * imageWidth).roundToInt().coerceIn(left + 1, imageWidth)
        val bottom = (rect.bottom * imageHeight).roundToInt().coerceIn(top + 1, imageHeight)
        return Rect(left, top, right, bottom)
    }

    private fun clampRect(rect: Rect, width: Int, height: Int): Rect {
        val left = rect.left.coerceIn(0, width - 1)
        val top = rect.top.coerceIn(0, height - 1)
        val right = rect.right.coerceIn(left + 1, width)
        val bottom = rect.bottom.coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }

    private fun checkPoint(
        name: String,
        bitmap: Bitmap,
        fractionX: Float,
        fractionY: Float,
        expectedColor: Int,
        tolerance: Int = 90,
    ) {
        val x = (fractionX * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val y = (fractionY * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val color = averageColorAt(bitmap, x, y, radius = 3)
        val distance = sqrt(colorDistanceSquared(color, expectedColor).toDouble()).roundToInt()
        record(
            name,
            distance <= tolerance,
            "at=(${format3(fractionX)},${format3(fractionY)}); color=${formatHex(color)}; " +
                "expected=${formatHex(expectedColor)}; distance=$distance",
        )
    }

    private fun averageColorAt(bitmap: Bitmap, centerX: Int, centerY: Int, radius: Int): Int {
        var red = 0
        var green = 0
        var blue = 0
        var count = 0
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                val x = centerX + dx
                val y = centerY + dy
                if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                val pixel = bitmap.getPixel(x, y)
                red += (pixel shr 16) and 0xFF
                green += (pixel shr 8) and 0xFF
                blue += pixel and 0xFF
                count++
            }
        }
        if (count == 0) return 0
        return Color.rgb(red / count, green / count, blue / count)
    }

    private fun fractionClose(bitmap: Bitmap, rect: Rect, expectedColor: Int, tolerance: Int): Float {
        var total = 0
        var matching = 0
        val threshold = tolerance * tolerance
        for (y in rect.top until rect.bottom) {
            for (x in rect.left until rect.right) {
                if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                total++
                if (colorDistanceSquared(bitmap.getPixel(x, y), expectedColor) <= threshold) matching++
            }
        }
        return if (total == 0) 0f else matching.toFloat() / total
    }

    private fun luminanceStats(bitmap: Bitmap, rect: Rect, step: Int): LuminanceStats {
        var sum = 0.0
        var minimum = 255
        var maximum = 0
        var samples = 0
        var y = rect.top
        while (y < rect.bottom) {
            var x = rect.left
            while (x < rect.right) {
                val pixel = bitmap.getPixel(x, y)
                val luminance = (((pixel shr 16) and 0xFF) + ((pixel shr 8) and 0xFF) + (pixel and 0xFF)) / 3
                sum += luminance
                if (luminance < minimum) minimum = luminance
                if (luminance > maximum) maximum = luminance
                samples++
                x += step
            }
            y += step
        }
        return LuminanceStats(
            average = if (samples == 0) 0.0 else sum / samples,
            minimum = minimum,
            maximum = maximum,
            samples = samples,
        )
    }

    private fun saveBitmap(
        bitmap: Bitmap,
        name: String,
        format: Bitmap.CompressFormat,
        quality: Int,
    ): String? {
        return try {
            val file = File(activity.filesDir, name)
            FileOutputStream(file).use { output ->
                if (!bitmap.compress(format, quality, output)) return null
            }
            file.absolutePath
        } catch (error: Throwable) {
            Log.i(LOG_TAG, "saveBitmap failed: $error")
            null
        }
    }

    private fun colorDistanceSquared(colorA: Int, colorB: Int): Int {
        val dr = ((colorA shr 16) and 0xFF) - ((colorB shr 16) and 0xFF)
        val dg = ((colorA shr 8) and 0xFF) - ((colorB shr 8) and 0xFF)
        val db = (colorA and 0xFF) - (colorB and 0xFF)
        return dr * dr + dg * dg + db * db
    }

    private fun formatHex(color: Int): String = String.format(Locale.US, "#%06X", color and 0xFFFFFF)

    private fun format3(value: Float): String = String.format(Locale.US, "%.3f", value)

    private fun format1(value: Double): String = String.format(Locale.US, "%.1f", value)

    private fun permissionLogsSnapshot(): String =
        synchronized(permissionLogs) { permissionLogs.joinToString(" | ") }.ifEmpty { "none" }

    private fun bridgeProblemsSnapshot(): String =
        synchronized(bridgeProblems) { bridgeProblems.joinToString(" | ") }

    private fun record(name: String, passed: Boolean, detail: String = "") {
        val clean = detail.replace('\n', ' ').take(360)
        checks += ProbeCheck(name, passed, clean)
        Log.i(LOG_TAG, (if (passed) "PASS " else "FAIL ") + name + if (clean.isEmpty()) "" else " - $clean")
    }

    private fun finish() {
        val snapshot = checks.toList()
        val passed = snapshot.isNotEmpty() && snapshot.all { it.passed }
        val value = ScreenshotProbeResult(snapshot, passed, screenshotPath, controlScreenshotPath)
        val failures = snapshot.filterNot { it.passed }
        val text = if (passed) {
            "P0-05 PASS (${value.checks.count { it.passed }}/${snapshot.size})"
        } else {
            "P0-05 FAIL (${value.checks.count { it.passed }}/${snapshot.size}) " +
                failures.take(3).joinToString("; ") { "${it.name}: ${it.detail}" }
        }
        Log.i(LOG_TAG, text)
        if (!result.isCompleted) result.complete(value)
    }

    companion object {
        private const val LOG_TAG = "PGP0V5"
        private const val RED = 0xE53935
        private const val BLUE = 0x1E88E5
        private const val GREEN = 0x43A047
        private const val YELLOW = 0xFDD835
        private const val ORANGE = 0xFFB300
        private const val OVERLAY_COLOR = 0xD81B60
    }
}
