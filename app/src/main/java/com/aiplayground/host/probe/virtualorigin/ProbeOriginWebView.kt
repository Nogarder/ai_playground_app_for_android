package com.aiplayground.host.probe.virtualorigin

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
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

/**
 * Phase 0 probe WebView with a per-app virtual HTTPS origin, origin-scoped
 * document-start injection and message bridge, strict navigation policy and
 * a dedicated WebView profile for complete per-app data clearing.
 */
class ProbeOriginWebView(
    context: Context,
    val config: VirtualOriginConfig,
    allowedOriginRules: Set<String> = setOf(config.origin),
) : WebView(context) {
    private val assetServer = VirtualOriginAssetServer(context, config)
    private val scriptHandlers = mutableListOf<ScriptHandler>()

    var onBridgeMessage: ((WebMessageCompat, Uri, Boolean, JavaScriptReplyProxy) -> Unit)? = null

    val blockedRequests: List<BlockedRequest>
        get() = assetServer.blockedRequests

    init {
        require(allowedOriginRules.isNotEmpty()) { "allowedOriginRules must not be empty" }
        val missing = unsupportedFeatures()
        check(missing.isEmpty()) { "WebView missing required features: ${missing.joinToString()}" }

        // Must happen before any navigation or JavaScript evaluation.
        WebViewCompat.setProfile(this, config.profileName)
        configureSettings()
        webViewClient = ProbeWebViewClient()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            scriptHandlers += WebViewCompat.addDocumentStartJavaScript(
                this,
                VirtualOriginContent.documentStartScript(config),
                allowedOriginRules,
            )
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                this,
                VirtualOriginContent.BRIDGE_OBJECT_NAME,
                allowedOriginRules,
                object : WebViewCompat.WebMessageListener {
                    override fun onPostMessage(
                        view: WebView,
                        message: WebMessageCompat,
                        sourceOrigin: Uri,
                        isMainFrame: Boolean,
                        replyProxy: JavaScriptReplyProxy,
                    ) {
                        onBridgeMessage?.invoke(message, sourceOrigin, isMainFrame, replyProxy)
                    }
                },
            )
        }
    }

    fun loadPath(path: String) {
        require(path.startsWith("/")) { "path must start with /" }
        loadUrl(config.origin + path)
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

    override fun destroy() {
        scriptHandlers.forEach { handler ->
            runCatching { handler.remove() }
        }
        scriptHandlers.clear()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching { WebViewCompat.removeWebMessageListener(this, VirtualOriginContent.BRIDGE_OBJECT_NAME) }
        }
        onBridgeMessage = null
        super.destroy()
    }

    private inner class ProbeWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? = assetServer.intercept(request)

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            if (VirtualOriginContent.isOwnOrigin(request.url, config)) return false
            assetServer.noteBlocked(request.url.toString(), "navigation")
            return true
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
