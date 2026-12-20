package com.aiplayground.host.probe.relay

import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64

data class RelayTicket(
    val relayUrl: String,
    val wsUrl: String?,
    val pollUrl: String?,
    val phoneKey: String,
) {
    val responseUrl: String?
        get() = pollUrl?.let { url ->
            if (url.endsWith("/poll")) url.removeSuffix("/poll") + "/response" else url + "/response"
        }
}

data class RelayRequestMeta(
    val id: String,
    val method: String,
    val path: String,
    val query: String,
    val headers: Map<String, String>,
)

data class RelayResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/**
 * Phase 0 P0-10 PGR1 parser. Relay URLs must be HTTPS/WSS on 443. Debug
 * builds additionally allow plain HTTP/WS only on loopback hosts for local
 * emulator testing with adb reverse; public URLs never use a non-443 port.
 * phoneKey stays in memory and is never logged.
 */
object PhoneRelayTicketParser {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "10.0.2.2")

    fun parse(raw: String, allowLocalCleartext: Boolean = false): RelayTicket {
        val trimmed = raw.trim()
        require(trimmed.startsWith("PGR1.")) { "Relay ticket must start with PGR1." }
        val encoded = trimmed.removePrefix("PGR1.")
        require(encoded.isNotEmpty()) { "Relay ticket payload is empty." }
        val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
        val bytes = Base64.getUrlDecoder().decode(padded)
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        require(json.optInt("v", -1) == 1) { "Unsupported relay ticket version." }
        require(json.optString("kind") == "pg-relay-ticket") { "Unexpected relay ticket kind." }
        val relayUrl = json.getString("relayUrl")
        val wsUrl = json.optString("wsUrl").takeIf { it.isNotBlank() }
        val pollUrl = json.optString("pollUrl").takeIf { it.isNotBlank() }
        val phoneKey = json.getString("phoneKey")
        require(wsUrl != null || pollUrl != null) { "Relay ticket has neither wsUrl nor pollUrl." }
        require(phoneKey.length >= 16) { "Relay ticket phoneKey is missing or too short." }

        requireSecureOrLocal(relayUrl, setOf("https"), setOf("http"), "relayUrl", allowLocalCleartext)
        wsUrl?.let {
            requireSecureOrLocal(it, setOf("wss"), setOf("ws"), "wsUrl", allowLocalCleartext)
        }
        pollUrl?.let {
            requireSecureOrLocal(it, setOf("https"), setOf("http"), "pollUrl", allowLocalCleartext)
        }
        return RelayTicket(relayUrl = relayUrl, wsUrl = wsUrl, pollUrl = pollUrl, phoneKey = phoneKey)
    }

    private fun requireSecureOrLocal(
        value: String,
        secureSchemes: Set<String>,
        localSchemes: Set<String>,
        label: String,
        allowLocalCleartext: Boolean,
    ) {
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            throw IllegalArgumentException("$label is not a valid URL.")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        require(scheme != null && host != null && host.isNotEmpty()) { "$label must be an absolute URL." }
        require(uri.userInfo == null) { "$label must not contain credentials." }
        require(uri.fragment == null) { "$label must not contain a fragment." }
        if (scheme in secureSchemes) {
            require(uri.port == -1 || uri.port == 443) { "$label must use port 443." }
        } else {
            require(allowLocalCleartext && scheme in localSchemes && host in LOOPBACK_HOSTS) {
                "$label must use ${secureSchemes.joinToString("/")} 443; plain HTTP/WS is only allowed on " +
                    "loopback in debuggable local probe builds."
            }
        }
    }
}

object RelayEnvelopeCodec {
    private const val TYPE_REQUEST = "request"
    private const val TYPE_RESPONSE = "response"

    fun decodeBase64UrlJson(header: String): String {
        val padded = header + "=".repeat((4 - header.length % 4) % 4)
        return String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
    }

    fun encodeResponseMetaBase64Url(id: String, response: RelayResponse): String {
        val encoded = responseMetaJson(id, response).toByteArray(Charsets.UTF_8)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(encoded)
    }

    fun parseRequestMeta(json: String): RelayRequestMeta? {
        return try {
            val obj = JSONObject(json)
            if (obj.optInt("v", -1) != 1 || obj.optString("type") != TYPE_REQUEST) return null
            val id = obj.optString("id")
            val method = obj.optString("method")
            val path = obj.optString("path")
            val query = obj.optString("query")
            if (id.isBlank() || !Regex("^[A-Za-z]+$").matches(method)) return null
            if (!path.startsWith("/") || path.contains('\r') || path.contains('\n')) return null
            val headers = mutableMapOf<String, String>()
            val headerObject = obj.optJSONObject("headers")
            if (headerObject != null) {
                for (name in headerObject.keys()) {
                    val value = headerObject.opt(name)
                    if (value is String) headers[name.lowercase()] = value
                }
            }
            RelayRequestMeta(
                id = id,
                method = method.uppercase(),
                path = path,
                query = query,
                headers = headers,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseRequestEnvelopeBase64(header: String): RelayRequestMeta? =
        runCatching { parseRequestMeta(decodeBase64UrlJson(header)) }.getOrNull()

    fun parseWsRequestFrame(frame: ByteArray): Pair<RelayRequestMeta, ByteArray>? {
        if (frame.size < 4) return null
        val metaLength = ByteBuffer.wrap(frame, 0, 4).int
        if (metaLength <= 0 || metaLength > frame.size - 4) return null
        val metaJson = String(frame, 4, metaLength, Charsets.UTF_8)
        val meta = parseRequestMeta(metaJson) ?: return null
        val body = frame.copyOfRange(4 + metaLength, frame.size)
        return meta to body
    }

    fun buildWsResponseFrame(id: String, response: RelayResponse): ByteArray {
        val metaBytes = responseMetaJson(id, response).toByteArray(Charsets.UTF_8)
        val prefix = ByteBuffer.allocate(4).putInt(metaBytes.size).array()
        val out = ByteArray(4 + metaBytes.size + response.body.size)
        System.arraycopy(prefix, 0, out, 0, 4)
        System.arraycopy(metaBytes, 0, out, 4, metaBytes.size)
        System.arraycopy(response.body, 0, out, 4 + metaBytes.size, response.body.size)
        return out
    }

    private fun responseMetaJson(id: String, response: RelayResponse): String {
        val headers = JSONObject()
        for ((name, value) in response.headers) {
            headers.put(name.lowercase(), value)
        }
        return JSONObject()
            .put("v", 1)
            .put("type", TYPE_RESPONSE)
            .put("id", id)
            .put("status", response.status)
            .put("headers", headers)
            .toString()
    }
}
