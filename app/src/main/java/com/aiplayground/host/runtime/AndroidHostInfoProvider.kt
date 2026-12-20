package com.aiplayground.host.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.webkit.WebViewCompat
import com.aiplayground.host.api.HostInfoProvider
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Android host environment for GET /info. WebGL2/WebGPU/GPU values come from
 * the real WebView capability probe cached by RuntimeCapabilities (see
 * RuntimeManager); baseline values are used only until the first probe.
 */
class AndroidHostInfoProvider(context: Context) : HostInfoProvider {
    private val appContext = context.applicationContext
    private val webViewPackage = WebViewCompat.getCurrentWebViewPackage(appContext)

    override fun device(): JsonObject = RuntimeCapabilities.device(appContext)

    override fun features(): JsonObject = RuntimeCapabilities.features(appContext)

    override fun gpu(): JsonObject = RuntimeCapabilities.gpu(appContext)

    override fun display(): JsonObject = RuntimeCapabilities.display(appContext)

    override fun runtime(): JsonObject = buildJsonObject {
        val config = appContext.resources.configuration
        val metrics = appContext.resources.displayMetrics
        val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        put("state", "idle")
        put("appId", "")
        put("sessionId", "")
        put("visible", false)
        put("orientation", if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait")
        putJsonArray("viewportCssPx") {
            add(0)
            add(0)
        }
        put("dpr", metrics.density.toDouble())
        putJsonObject("safeAreaCssPx") {
            put("top", 0)
            put("right", 0)
            put("bottom", 0)
            put("left", 0)
        }
        put("colorScheme", if (dark) "dark" else "light")
        put("fontScale", config.fontScale.toDouble())
        put("pendingPermission", JsonNull)
    }
}
