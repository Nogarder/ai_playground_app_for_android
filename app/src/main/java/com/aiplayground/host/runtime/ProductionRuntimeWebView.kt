package com.aiplayground.host.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.workspace.WorkspaceStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

interface RuntimeWebCallbacks {
    fun onPageFinished(url: String)
    fun onPageError(message: String, url: String)
    fun onRenderProcessGone(description: String)
    fun onConsoleMessage(level: String, message: String, source: String, line: Int)
    fun onPermissionRequest(request: PermissionRequest)
    fun onBlockedRequest(url: String, reason: String)
    fun onViewportChanged(widthPx: Int, heightPx: Int)
    fun onBridgeReady()
    fun onBridgeLog(params: JsonObject)
    fun onBridgeEvalResult(params: JsonObject)
    fun onBridgePerfResult(params: JsonObject)
    /**
     * Return a response envelope for an immediate bridge reply, or null when
     * the callback will answer asynchronously with [ProductionRuntimeWebView.sendBridgeResponse].
     */
    fun onBridgeRequest(id: String?, method: String, params: JsonObject): JsonObject?
}

/**
 * Production app WebView: per-app virtual HTTPS origin, origin-scoped SDK
 * injection and bridge, network capability gate, profile isolation and
 * lifecycle callbacks. All bridge requests are validated by the manager.
 */
class ProductionRuntimeWebView(
    context: Context,
    val appId: String,
    workspace: WorkspaceStore,
    networkAllowed: Boolean,
    initialEnvJson: String,
    permissions: List<String>,
    private val callbacks: RuntimeWebCallbacks,
) : WebView(context) {
    private val origin = VirtualOrigin.originOf(appId)
    private val assetServer = RuntimeAssetServer(context, appId, workspace, networkAllowed, callbacks::onBlockedRequest)
    private val scriptHandlers = mutableListOf<ScriptHandler>()
    @Volatile
    private var lastReplyProxy: JavaScriptReplyProxy? = null

    init {
        val missing = unsupportedFeatures()
        check(missing.isEmpty()) { "WebView missing required features: ${missing.joinToString()}" }
        WebViewCompat.setProfile(this, VirtualOrigin.profileName(appId))
        configureSettings()
        webViewClient = RuntimeWebViewClient()
        webChromeClient = RuntimeChromeClient()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            scriptHandlers += WebViewCompat.addDocumentStartJavaScript(
                this,
                PlaygroundSdkScript.documentStartScript(
                    envJson = initialEnvJson,
                    permissions = permissions,
                    networkAllowed = networkAllowed,
                    sdkVersion = ApiContract.SDK_VERSION,
                ),
                setOf(origin),
            )
        }
        WebViewCompat.addWebMessageListener(
            this,
            PlaygroundSdkScript.BRIDGE_NAME,
            setOf(origin),
            object : WebViewCompat.WebMessageListener {
                override fun onPostMessage(
                    view: WebView,
                    message: WebMessageCompat,
                    sourceOrigin: Uri,
                    isMainFrame: Boolean,
                    replyProxy: JavaScriptReplyProxy,
                ) {
                    handleBridgeMessage(message, sourceOrigin, isMainFrame, replyProxy)
                }
            },
        )
        addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = (right - left).coerceAtLeast(0)
            val height = (bottom - top).coerceAtLeast(0)
            val oldWidth = (oldRight - oldLeft).coerceAtLeast(0)
            val oldHeight = (oldBottom - oldTop).coerceAtLeast(0)
            if (width != oldWidth || height != oldHeight) {
                callbacks.onViewportChanged(width, height)
            }
        }
    }

    fun loadEntry(entry: String) {
        val encoded = entry.split('/').joinToString("/") { Uri.encode(it) }
        loadUrl("$origin/$encoded")
    }

    fun currentOrigin(): String = origin

    fun hasBridgeProxy(): Boolean = lastReplyProxy != null

    fun dispatchEvent(event: String, data: JsonElement? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post { dispatchEvent(event, data) }
            return
        }
        val proxy = lastReplyProxy ?: return
        val payload = buildJsonObject {
            put("event", event)
            if (data != null) put("data", data)
        }
        runCatching { proxy.postMessage(payload.toString()) }
    }

    /** Posts a deferred bridge response for a request whose handler returned null. */
    fun sendBridgeResponse(id: String, envelope: JsonObject) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post { sendBridgeResponse(id, envelope) }
            return
        }
        val proxy = lastReplyProxy ?: return
        val response = buildJsonObject {
            put("id", id)
            envelope.forEach { (key, value) -> put(key, value) }
        }
        runCatching { proxy.postMessage(response.toString()) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSettings() {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
    }

    private fun handleBridgeMessage(
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        if (!isMainFrame || !VirtualOrigin.isOwnOrigin(sourceOrigin, appId)) {
            callbacks.onBlockedRequest(sourceOrigin.toString(), "bridge-origin")
            return
        }
        val text = message.data ?: return
        val payload = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val method = (payload["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
        val params = payload["params"] as? JsonObject ?: JsonObject(emptyMap())
        lastReplyProxy = replyProxy
        when (method) {
            "__ready" -> callbacks.onBridgeReady()
            "__log" -> callbacks.onBridgeLog(params)
            "__evalResult" -> callbacks.onBridgeEvalResult(params)
            "__perfResult" -> callbacks.onBridgePerfResult(params)
            else -> {
                val id = (payload["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val envelope = callbacks.onBridgeRequest(id, method, params)
                if (id != null && envelope != null) {
                    val response = buildJsonObject {
                        put("id", id)
                        envelope.forEach { (key, value) -> put(key, value) }
                    }
                    runCatching { replyProxy.postMessage(response.toString()) }
                }
            }
        }
    }

    override fun destroy() {
        scriptHandlers.forEach { handler -> runCatching { handler.remove() } }
        scriptHandlers.clear()
        runCatching { WebViewCompat.removeWebMessageListener(this, PlaygroundSdkScript.BRIDGE_NAME) }
        lastReplyProxy = null
        super.destroy()
    }

    private inner class RuntimeWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? = assetServer.intercept(request)

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            if (VirtualOrigin.isOwnOrigin(request.url, appId)) return false
            assetServer.noteBlocked(request.url.toString(), "navigation")
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            callbacks.onPageFinished(url)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            val description = error?.description?.toString() ?: "Page load error"
            val url = request?.url?.toString() ?: ""
            if (request?.isForMainFrame == true) {
                callbacks.onPageError(description, url)
            } else {
                callbacks.onBlockedRequest(url, "resource-error: $description")
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?,
        ) {
            val url = request?.url?.toString() ?: ""
            val status = errorResponse?.statusCode ?: 0
            if (request?.isForMainFrame == true) {
                callbacks.onPageError("HTTP $status", url)
            } else if (status >= 400) {
                callbacks.onBlockedRequest(url, "resource-http-$status")
            }
        }

        override fun onRenderProcessGone(
            view: WebView?,
            detail: RenderProcessGoneDetail?,
        ): Boolean {
            val description = "WebView renderer process gone (crashed=${detail?.didCrash() ?: true})"
            callbacks.onRenderProcessGone(description)
            return true
        }
    }

    private inner class RuntimeChromeClient : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (consoleMessage == null) return true
            val level = when (consoleMessage.messageLevel()) {
                ConsoleMessage.MessageLevel.DEBUG -> "debug"
                ConsoleMessage.MessageLevel.ERROR -> "error"
                ConsoleMessage.MessageLevel.WARNING -> "warn"
                else -> "info"
            }
            callbacks.onConsoleMessage(
                level = level,
                message = consoleMessage.message() ?: "",
                source = consoleMessage.sourceId() ?: "",
                line = consoleMessage.lineNumber(),
            )
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request != null) callbacks.onPermissionRequest(request)
        }
    }

    companion object {
        private val REQUIRED_FEATURES = listOf(
            "WEB_MESSAGE_LISTENER" to WebViewFeature.WEB_MESSAGE_LISTENER,
            "DOCUMENT_START_SCRIPT" to WebViewFeature.DOCUMENT_START_SCRIPT,
            "MULTI_PROFILE" to WebViewFeature.MULTI_PROFILE,
            "DELETE_BROWSING_DATA" to WebViewFeature.DELETE_BROWSING_DATA,
        )

        fun unsupportedFeatures(): List<String> =
            REQUIRED_FEATURES.filterNot { (_, feature) -> WebViewFeature.isFeatureSupported(feature) }
                .map { (name, _) -> name }
    }
}
