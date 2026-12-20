package com.aiplayground.host.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.webkit.WebViewCompat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Shared device capability reporting for /info and the JS SDK environment.
 *
 * WebGL2/WebGPU/GPU values come from a real probe executed inside the app's
 * WebView (capabilities are reported by RuntimeManager when the SDK bridge is
 * ready) and are cached per WebView version. Until the first probe completes
 * on a fresh install, conservative baseline values are returned (WebGL2 and
 * standard Web APIs assumed, WebGPU not advertised, GPU identity unknown).
 * Sensor availability is read from PackageManager.
 */
object RuntimeCapabilities {
    private const val PREFS_NAME = "pg_runtime_caps"
    private const val KEY_WEBVIEW = "webView"
    private const val KEY_FEATURES = "features"
    private const val KEY_GPU = "gpu"

    @Volatile
    private var probedFeatures: JsonObject? = null

    @Volatile
    private var probedGpu: JsonObject? = null

    fun sensors(context: Context): JsonObject {
        val pm = context.applicationContext.packageManager
        return buildJsonObject {
            put("accelerometer", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER))
            put("gyroscope", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE))
            put("magnetometer", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_COMPASS))
            put("orientation", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER))
        }
    }

    fun features(context: Context): JsonObject {
        val base = probedFeatures ?: loadPersisted(context)?.first ?: defaultFeatures()
        return buildJsonObject {
            for ((key, value) in base) put(key, value)
            put("sensors", sensors(context))
        }
    }

    fun gpu(context: Context): JsonObject =
        probedGpu ?: loadPersisted(context)?.second ?: defaultGpu()

    /** Persists a sanitized real WebView probe result (values are clamped/short strings only). */
    fun applyProbe(context: Context, rawFeatures: JsonObject, rawGpu: JsonObject) {
        val cleanFeatures = buildJsonObject {
            put("webgl2", boolValue(rawFeatures, "webgl2"))
            put("webgpu", boolValue(rawFeatures, "webgpu"))
            put("wasm", boolValue(rawFeatures, "wasm"))
            put("worker", boolValue(rawFeatures, "worker"))
            put("audioWorklet", boolValue(rawFeatures, "audioWorklet"))
        }
        val cleanGpu = buildJsonObject {
            put("vendor", shortText(rawGpu, "vendor", "unknown", 160))
            put("renderer", shortText(rawGpu, "renderer", "unknown", 200))
            put("maxTextureSize", intValue(rawGpu, "maxTextureSize", 0, 0, 65_536))
        }
        probedFeatures = cleanFeatures
        probedGpu = cleanGpu
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_WEBVIEW, webViewVersion(appContext))
            .putString(KEY_FEATURES, cleanFeatures.toString())
            .putString(KEY_GPU, cleanGpu.toString())
            .apply()
    }

    /** True when a real or persisted probe is available (used by diagnostics/tests). */
    fun hasProbe(context: Context): Boolean = probedFeatures != null || loadPersisted(context) != null

    private fun defaultFeatures(): JsonObject = buildJsonObject {
        // Baseline WebView features; probed values replace these after the first session.
        put("webgl2", true)
        put("webgpu", false)
        put("wasm", true)
        put("worker", true)
        put("audioWorklet", true)
    }

    private fun defaultGpu(): JsonObject = buildJsonObject {
        put("vendor", "unknown")
        put("renderer", "unknown")
        put("maxTextureSize", 0)
    }

    private fun loadPersisted(context: Context): Pair<JsonObject, JsonObject>? {
        return try {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_WEBVIEW, null) != webViewVersion(appContext)) return null
            val featuresText = prefs.getString(KEY_FEATURES, null) ?: return null
            val gpuText = prefs.getString(KEY_GPU, null) ?: return null
            val features = Json.parseToJsonElement(featuresText).jsonObject
            val gpu = Json.parseToJsonElement(gpuText).jsonObject
            if ((features["webgl2"] as? JsonPrimitive) == null || (gpu["maxTextureSize"] as? JsonPrimitive) == null) {
                return null
            }
            features to gpu
        } catch (_: Throwable) {
            null
        }
    }

    private fun webViewVersion(context: Context): String =
        runCatching { WebViewCompat.getCurrentWebViewPackage(context.applicationContext)?.versionName ?: "unavailable" }
            .getOrDefault("unavailable")

    private fun boolValue(obj: JsonObject, key: String): Boolean =
        (obj[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun intValue(obj: JsonObject, key: String, fallback: Int, min: Int, max: Int): Int =
        ((obj[key] as? JsonPrimitive)?.intOrNull ?: fallback).coerceIn(min, max)

    private fun shortText(obj: JsonObject, key: String, fallback: String, maxLength: Int): String {
        val value = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (value.isEmpty()) return fallback
        return value.take(maxLength)
    }

    fun device(context: Context): JsonObject {
        val webViewPackage = WebViewCompat.getCurrentWebViewPackage(context.applicationContext)
        return buildJsonObject {
            put("model", Build.MODEL ?: "Android")
            put("android", Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString())
            put("webView", webViewPackage?.versionName ?: "unavailable")
        }
    }

    fun display(context: Context): JsonObject {
        val appContext = context.applicationContext
        val metrics = appContext.resources.displayMetrics
        val display = appContext.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        return buildJsonObject {
            putJsonArray("physicalPx") {
                add(metrics.widthPixels)
                add(metrics.heightPixels)
            }
            put("densityDpi", metrics.densityDpi)
            put("refreshHz", display?.mode?.refreshRate?.toDouble() ?: 60.0)
        }
    }
}
