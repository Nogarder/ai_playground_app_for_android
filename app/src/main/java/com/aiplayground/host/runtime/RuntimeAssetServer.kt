package com.aiplayground.host.runtime

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.aiplayground.host.core.MimeTypes
import com.aiplayground.host.workspace.WorkspaceStore
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Collections
import java.util.Locale

/**
 * Serves the active app's workspace files through its virtual HTTPS origin and
 * applies the network capability gate. Files are read through WorkspaceStore
 * (read-only); shared libraries come from packaged assets.
 */
class RuntimeAssetServer(
    context: Context,
    private val appId: String,
    private val workspace: WorkspaceStore,
    private val networkAllowed: Boolean,
    private val onBlocked: (String, String) -> Unit = { _, _ -> },
) {
    private val assets = context.applicationContext.assets
    private val blocked = Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return blockAndForbidden("unsupported-scheme", uri)
        }
        if (VirtualOrigin.isOwnOrigin(uri, appId)) {
            return serveOwnOrigin(uri)
        }
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host == VirtualOrigin.hostOf(appId)) {
            return blockAndForbidden("origin-mismatch", uri)
        }
        if (host != null && (host == "pg.local" || host.endsWith(".pg.local"))) {
            return blockAndForbidden("other-virtual-origin", uri)
        }
        if (networkAllowed && !request.isForMainFrame) {
            return null
        }
        return blockAndForbidden(if (networkAllowed) "external-top-level" else "offline-network", uri)
    }

    fun noteBlocked(url: String, reason: String) {
        synchronized(blocked) {
            if (blocked.size < MAX_BLOCKED_RECORDS) blocked.add(url to reason)
        }
        onBlocked(url, reason)
    }

    private fun blockAndForbidden(reason: String, uri: Uri): WebResourceResponse {
        noteBlocked(uri.toString(), reason)
        return errorResponse(403, "Forbidden")
    }

    private fun serveOwnOrigin(uri: Uri): WebResourceResponse {
        val relative = resolveVirtualPath(uri) ?: return errorResponse(404, "Not Found")
        if (relative.startsWith(LIBRARY_PREFIX)) {
            val assetPath = "libraries/" + relative.removePrefix(LIBRARY_PREFIX)
            val bytes = try {
                assets.open(assetPath).use { it.readBytes() }
            } catch (_: IOException) {
                return errorResponse(404, "Not Found")
            }
            return resourceResponse(assetPath, bytes)
        }
        val bytes = try {
            workspace.readFile(appId, relative).bytes
        } catch (_: Throwable) {
            return errorResponse(404, "Not Found")
        }
        return resourceResponse(relative, bytes)
    }

    private fun resourceResponse(path: String, bytes: ByteArray): WebResourceResponse {
        val mime = MimeTypes.forPath(path).substringBefore(';').trim()
        val charset = charsetFor(mime)
        val headers = linkedMapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )
        if (mime == "text/html" || mime == "application/xhtml+xml") {
            headers["Content-Security-Policy"] = cspFor(networkAllowed)
        }
        return WebResourceResponse(mime, charset, 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun errorResponse(statusCode: Int, reasonPhrase: String): WebResourceResponse =
        WebResourceResponse(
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

    private fun charsetFor(mime: String): String? = when {
        mime.startsWith("text/") -> "utf-8"
        mime == "application/javascript" ||
            mime == "application/json" ||
            mime == "application/xml" ||
            mime == "image/svg+xml" -> "utf-8"
        else -> null
    }

    companion object {
        const val LIBRARY_PREFIX = "__pg__/libs/"
        private const val MAX_BLOCKED_RECORDS = 200

        // Offline apps may only use resources from themselves, data: and blob:.
        // 'unsafe-inline' keeps AI-generated inline scripts/styles working and
        // 'wasm-unsafe-eval' is required for the offline WASM physics path.
        private const val OFFLINE_CSP =
            "default-src 'self' data: blob:; " +
                "script-src 'self' 'unsafe-inline' 'unsafe-eval' 'wasm-unsafe-eval' blob: data:; " +
                "style-src 'self' 'unsafe-inline' blob: data:; " +
                "img-src 'self' data: blob:; " +
                "font-src 'self' data: blob:; " +
                "media-src 'self' data: blob:; " +
                "connect-src 'self' data: blob:; " +
                "worker-src 'self' blob: data:; " +
                "frame-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'"

        // Network capability: standard Web networking, but no remote iframes/objects.
        private const val NETWORK_CSP =
            "frame-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'"

        fun cspFor(networkAllowed: Boolean): String = if (networkAllowed) NETWORK_CSP else OFFLINE_CSP

        /**
         * Map an own-origin URI path to an app-relative path, or a library path
         * prefixed with [LIBRARY_PREFIX]. Returns null for root, empty segments,
         * traversal, encoded separators/invalid encodings, NUL or host-library
         * path escapes.
         */
        fun resolveVirtualPath(uri: Uri): String? {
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
                if (segments.size < 5 || segments[1] != "libs") return null
                val name = segments[2]
                val version = segments[3]
                if (name.isBlank() || version.isBlank()) return null
                val relative = segments.drop(4).joinToString("/")
                if (relative.isBlank()) return null
                return LIBRARY_PREFIX + name + "/" + version + "/" + relative
            }
            if (segments.first().startsWith(".pg-tmp-")) return null
            return segments.joinToString("/")
        }
    }
}
