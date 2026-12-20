package com.aiplayground.host.probe.virtualorigin

import android.content.Context
import android.content.res.AssetManager
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.Locale

data class BlockedRequest(val url: String, val reason: String)

/**
 * Maps an app's virtual HTTPS origin to read-only in-APK assets and applies
 * the Phase 0 network gate. Every request (including the document) goes through
 * [intercept].
 */
class VirtualOriginAssetServer(
    context: Context,
    private val config: VirtualOriginConfig,
) {
    private val assets = context.applicationContext.assets
    private val blocked = Collections.synchronizedList(mutableListOf<BlockedRequest>())

    val blockedRequests: List<BlockedRequest>
        get() = synchronized(blocked) { blocked.toList() }

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)

        if (scheme != "https" && scheme != "http") {
            return blocked("unsupported-scheme", uri)
        }

        if (VirtualOriginContent.isOwnOrigin(uri, config)) {
            return serveOwnOrigin(uri)
        }

        if (host == config.host) {
            // Same hostname with a different scheme or port is a different origin.
            return blocked("origin-mismatch", uri)
        }

        if (host != null && (host == "pg.local" || host.endsWith(".pg.local"))) {
            // Never let one app read another app's virtual origin, regardless of capability.
            return blocked("other-virtual-origin", uri)
        }

        if (config.networkAllowed && !request.isForMainFrame) {
            // Declared network capability: standard web networking, still subject
            // to WebView mixed-content rules and CSP frame-src 'self'.
            return null
        }

        return blocked(if (config.networkAllowed) "external-top-level" else "offline-network", uri)
    }

    fun noteBlocked(url: String, reason: String) {
        synchronized(blocked) {
            if (blocked.size < MAX_BLOCKED_RECORDS) {
                blocked.add(BlockedRequest(url, reason))
            }
        }
    }

    private fun serveOwnOrigin(uri: Uri): WebResourceResponse {
        val assetPath = VirtualOriginPaths.resolve(uri, config.appId) ?: return notFound()
        val stream: InputStream = try {
            assets.open(assetPath, AssetManager.ACCESS_STREAMING)
        } catch (_: IOException) {
            return notFound()
        }
        val mime = mimeTypeFor(assetPath)
        val headers = linkedMapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )
        if (mime == "text/html") {
            headers["Content-Security-Policy"] = VirtualOriginContent.cspFor(config)
        }
        return WebResourceResponse(
            mime,
            charsetFor(mime),
            200,
            "OK",
            headers,
            stream,
        )
    }

    private fun blocked(reason: String, uri: Uri): WebResourceResponse {
        noteBlocked(uri.toString(), reason)
        return errorResponse(403, "Forbidden")
    }

    private fun notFound(): WebResourceResponse = errorResponse(404, "Not Found")

    private fun errorResponse(statusCode: Int, reasonPhrase: String): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            statusCode,
            reasonPhrase,
            mapOf(
                "Cache-Control" to "no-store",
                "X-Content-Type-Options" to "nosniff",
            ),
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    private fun mimeTypeFor(assetPath: String): String {
        val extension = assetPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "txt" -> "text/plain"
            "xml" -> "application/xml"
            else -> "application/octet-stream"
        }
    }

    private fun charsetFor(mime: String): String? = when {
        mime.startsWith("text/") -> "utf-8"
        mime == "application/javascript" ||
            mime == "application/json" ||
            mime == "application/xml" ||
            mime == "image/svg+xml" -> "utf-8"
        else -> null
    }

    private companion object {
        const val MAX_BLOCKED_RECORDS = 200
    }
}

internal object VirtualOriginPaths {
    /**
     * Converts a virtual-origin request path into a package asset path.
     * Returns null for root, empty segments, traversal attempts, encoded
     * separators/backslashes, NUL, or malformed library paths.
     */
    fun resolve(uri: Uri, appId: String): String? {
        val rawPath = uri.encodedPath ?: return null
        if (!rawPath.startsWith("/")) return null
        val rawSegments = rawPath.substring(1).split('/')
        if (rawSegments.isEmpty() || rawSegments.any { it.isEmpty() }) return null

        val segments = mutableListOf<String>()
        for (raw in rawSegments) {
            val decoded = try {
                Uri.decode(raw)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (decoded.isEmpty() ||
                decoded == "." ||
                decoded == ".." ||
                decoded.contains('/') ||
                decoded.contains('\\') ||
                decoded.contains('\u0000')
            ) {
                return null
            }
            segments += decoded
        }

        if (segments.first() == "__pg__") {
            if (segments.size < 4 || segments[1] != "libs") return null
            val name = segments[2]
            val version = segments[3]
            if (name.isBlank() || version.isBlank()) return null
            val relative = segments.drop(4).joinToString("/")
            if (relative.isEmpty()) return null
            return "probe/libs/$name/$version/$relative"
        }

        return "probe/apps/$appId/${segments.joinToString("/")}"
    }
}
