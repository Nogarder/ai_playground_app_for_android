package com.aiplayground.host.probe.virtualorigin

import android.net.Uri
import org.json.JSONObject

object VirtualOriginContent {
    const val BRIDGE_OBJECT_NAME = "pgProbe"
    const val SDK_MARKER = "p0-v4-sdk"

    // Offline apps may only load resources from themselves, data:, or blob:.
    // 'unsafe-inline' is kept for AI-generated inline scripts/styles, and
    // 'wasm-unsafe-eval' is required for the offline WASM physics path.
    private const val OFFLINE_CSP =
        "default-src 'self' data: blob:; " +
            "script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval' blob: data:; " +
            "style-src 'self' 'unsafe-inline' blob: data:; " +
            "img-src 'self' data: blob:; " +
            "font-src 'self' data: blob:; " +
            "media-src 'self' data: blob:; " +
            "connect-src 'self' data: blob:; " +
            "worker-src 'self' blob: data:; " +
            "frame-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'"

    // Apps with declared network capability may use standard web networking.
    // Remote iframes and non-self object embedding remain disabled.
    private const val NETWORK_CSP =
        "frame-src 'self'; object-src 'none'; base-uri 'self'"

    fun cspFor(config: VirtualOriginConfig): String =
        if (config.networkAllowed) NETWORK_CSP else OFFLINE_CSP

    fun documentStartScript(config: VirtualOriginConfig): String {
        val quotedOrigin = JSONObject.quote(config.origin)
        return buildString {
            appendLine("(function () {")
            appendLine("  'use strict';")
            appendLine("  try {")
            appendLine(
                "    Object.defineProperty(window, '__pgProbeSdk', {" +
                    " value: Object.freeze({" +
                    " marker: ${JSONObject.quote(SDK_MARKER)}," +
                    " origin: $quotedOrigin," +
                    " network: ${config.networkAllowed}" +
                    " })," +
                    " configurable: false, enumerable: false, writable: false" +
                    " });",
            )
            appendLine("  } catch (_) {}")
            if (!config.networkAllowed) {
                appendLine("  ['WebSocket', 'RTCPeerConnection', 'webkitRTCPeerConnection'].forEach(function (name) {")
                appendLine("    try {")
                appendLine(
                    "      Object.defineProperty(window, name, {" +
                        " value: undefined, configurable: false, enumerable: false, writable: false" +
                        " });",
                )
                appendLine("    } catch (_) {")
                appendLine("      try { window[name] = undefined; } catch (__) {}")
                appendLine("    }")
                appendLine("  });")
            }
            appendLine("})();")
        }
    }

    fun isOwnOrigin(uri: Uri, config: VirtualOriginConfig): Boolean {
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(config.host, ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443)
    }
}
