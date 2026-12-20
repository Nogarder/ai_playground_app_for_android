package com.aiplayground.host.remote

import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Public relay ticket parsed from the host-generated `PGR1.` value. Never logged. */
data class RelayTicket(
    val relayUrl: String,
    val wsUrl: String?,
    val pollUrl: String?,
    val phoneKey: String,
) {
    val relayHost: String
        get() = runCatching { URI(relayUrl).host }.getOrNull().orEmpty()

    val responseUrl: String?
        get() = pollUrl?.let { url ->
            // Preserve a fixed gateway query (for example ?sharecode=...) when
            // deriving the phone's response endpoint from the poll endpoint.
            val base = url.substringBefore('?')
            val query = if (url.contains('?')) "?" + url.substringAfter('?') else ""
            val responseBase = if (base.endsWith("/poll")) base.removeSuffix("/poll") + "/response" else base + "/response"
            responseBase + query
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
 * Production PGR1 parser for relay protocol v1 (scheme A; no agentKey in ticket).
 * Public endpoints must be HTTPS/WSS on port 443. Loopback cleartext is accepted
 * only when [allowLocalCleartext] is true (debug local-acceptance builds; host
 * 10.0.2.2 is the Android emulator's host loopback alias).
 */
object RelayTicketParser {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "10.0.2.2")

    fun parse(raw: String, allowLocalCleartext: Boolean = false): RelayTicket {
        val trimmed = raw.trim()
        require(trimmed.startsWith("PGR1.")) { "中转票据必须以 PGR1. 开头。" }
        val encoded = trimmed.removePrefix("PGR1.")
        require(encoded.isNotEmpty() && encoded.length <= 8000) { "中转票据内容为空或过长。" }
        val bytes = try {
            Base64.getUrlDecoder().decode(pad(encoded))
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("中转票据不是有效的 Base64URL。")
        }
        val element = try {
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IllegalArgumentException("中转票据不是有效 JSON。")
        }
        val obj = element as? JsonObject ?: throw IllegalArgumentException("中转票据必须是 JSON 对象。")
        require(obj["v"]?.asIntOrNull() == 1) { "不支持的中转票据版本。" }
        require(obj.string("kind") == "pg-relay-ticket") { "中转票据 kind 不正确。" }
        val relayUrl = obj.required("relayUrl")
        val wsUrl = obj.optional("wsUrl")
        val pollUrl = obj.optional("pollUrl")
        val phoneKey = obj.required("phoneKey")
        require(wsUrl != null || pollUrl != null) { "中转票据缺少 wsUrl 与 pollUrl。" }
        require(phoneKey.length >= 16) { "中转票据缺少 phoneKey 或长度不足。" }
        requireSecureOrLocal(relayUrl, setOf("https"), setOf("http"), "relayUrl", allowLocalCleartext)
        wsUrl?.let { requireSecureOrLocal(it, setOf("wss"), setOf("ws"), "wsUrl", allowLocalCleartext) }
        pollUrl?.let { requireSecureOrLocal(it, setOf("https"), setOf("http"), "pollUrl", allowLocalCleartext) }
        // A fixed platform gateway query (for example ?sharecode=...) must be
        // identical on every endpoint, otherwise one leg of the phone transport
        // would be blocked by the gateway while another succeeds.
        val relayQuery = URI(relayUrl).rawQuery
        wsUrl?.let { require(URI(it).rawQuery == relayQuery) { "中转票据的 wsUrl 网关查询参数必须与 relayUrl 一致。" } }
        pollUrl?.let { require(URI(it).rawQuery == relayQuery) { "中转票据的 pollUrl 网关查询参数必须与 relayUrl 一致。" } }
        return RelayTicket(relayUrl = relayUrl, wsUrl = wsUrl, pollUrl = pollUrl, phoneKey = phoneKey)
    }

    /**
     * Validates an optional user-provided relay base address (full public URL,
     * optionally with a deployment path and a fixed gateway query such as
     * ?sharecode=...) and normalizes it without a trailing path slash.
     * Public addresses must use HTTPS 443 without a fragment or userinfo.
     */
    fun normalizeRelayBase(raw: String, allowLocalCleartext: Boolean = false): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "中转地址不能为空。" }
        require(trimmed.length <= 2048) { "中转地址过长。" }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("中转地址不是有效 URL。")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        require(scheme != null && !host.isNullOrEmpty()) { "中转地址必须是完整的 http(s) 地址。" }
        require(uri.userInfo == null) { "中转地址不能包含用户凭据。" }
        require(uri.rawFragment == null) { "中转地址不能包含 # 片段。" }
        validateGatewayQuery(uri.rawQuery, "中转地址")
        val path = uri.rawPath ?: ""
        require(path.isEmpty() || path.startsWith("/")) { "中转地址路径无效。" }
        val segments = path.split('/').filter { it.isNotEmpty() }
        require(segments.none { it == "." || it == ".." }) { "中转地址路径不能包含 . 或 ..。" }
        if (scheme == "https") {
            require(uri.port == -1 || uri.port == 443) { "中转地址必须使用 HTTPS 443 端口。" }
        } else {
            require(allowLocalCleartext && scheme == "http" && host in LOOPBACK_HOSTS) {
                "中转地址必须使用 HTTPS 443（调试版本的本地回环测试除外）。"
            }
        }
        val authority = uri.rawAuthority ?: throw IllegalArgumentException("中转地址缺少主机。")
        val cleanPath = path.trimEnd('/')
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "${uri.scheme}://$authority$cleanPath$query"
    }

    /**
     * Rebuilds relay endpoints from a user-provided base override while keeping
     * the phoneKey from the PGR1 ticket. Used when a host-generated ticket has
     * an incomplete gateway URL (for example a missing deployment path).
     */
    fun withBaseOverride(ticket: RelayTicket, base: String, allowLocalCleartext: Boolean = false): RelayTicket {
        val normalized = normalizeRelayBase(base, allowLocalCleartext)
        val uri = URI(normalized)
        val scheme = uri.scheme.lowercase()
        val authority = uri.rawAuthority ?: throw IllegalArgumentException("中转地址缺少主机。")
        val path = uri.rawPath?.trimEnd('/') ?: ""
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        val wsScheme = if (scheme == "https") "wss" else "ws"
        return RelayTicket(
            relayUrl = normalized,
            wsUrl = "$wsScheme://$authority$path/pg/phone$query",
            pollUrl = "$scheme://$authority$path/pg/phone/poll$query",
            phoneKey = ticket.phoneKey,
        )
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
            throw IllegalArgumentException("中转票据 $label 不是有效 URL。")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        require(scheme != null && !host.isNullOrEmpty()) { "中转票据 $label 必须是绝对 URL。" }
        require(uri.userInfo == null) { "中转票据 $label 不能包含用户凭据。" }
        require(uri.fragment == null) { "中转票据 $label 不能包含片段。" }
        validateGatewayQuery(uri.rawQuery, "中转票据 $label")
        if (scheme in secureSchemes) {
            require(uri.port == -1 || uri.port == 443) { "中转 $label 必须使用 443 端口。" }
        } else {
            require(allowLocalCleartext && scheme in localSchemes && host in LOOPBACK_HOSTS) {
                "中转 $label 必须使用 ${secureSchemes.joinToString("/")} 443；明文仅允许在调试版本的本地回环测试中使用。"
            }
        }
    }

    /**
     * A gateway query is optional, but if present it must be a small, named,
     * fixed query string. It is treated as sensitive (it may be an access code),
     * so only short printable query strings without fragments are accepted.
     */
    private fun validateGatewayQuery(rawQuery: String?, label: String) {
        if (rawQuery == null) return
        require(rawQuery.isNotEmpty()) { "$label 的网关查询参数不能为空。" }
        require(rawQuery.length <= MAX_GATEWAY_QUERY_LENGTH) { "$label 的网关查询参数过长。" }
        require(rawQuery.none { it.isISOControl() }) { "$label 的网关查询参数包含非法字符。" }
        require(rawQuery != "?" && rawQuery.split('&').any { it.substringBefore('=').isNotEmpty() }) {
            "$label 的网关查询参数格式无效（例如应为 ?sharecode=...）。"
        }
    }

    private const val MAX_GATEWAY_QUERY_LENGTH = 1024

    private fun pad(value: String): String = value + "=".repeat((4 - value.length % 4) % 4)

    private fun JsonObject.required(name: String): String {
        val primitive = this[name] as? JsonPrimitive
        require(primitive != null && primitive.isString && primitive.content.isNotBlank()) { "中转票据缺少 $name。" }
        return primitive.content.trim()
    }

    private fun JsonObject.optional(name: String): String? {
        val element = this[name] ?: return null
        val primitive = element as? JsonPrimitive
        require(primitive != null && primitive.isString) { "中转票据 $name 必须是字符串。" }
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun JsonElement.asIntOrNull(): Int? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull ?: primitive.booleanOrNull?.let { if (it) 1 else 0 }
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** Relay protocol v1 binary/text envelope codec; bodies stay raw bytes. */
object RelayEnvelopeCodec {
    private const val TYPE_REQUEST = "request"
    private const val TYPE_RESPONSE = "response"

    fun encodeRequestMetaBase64Url(meta: RelayRequestMeta): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(requestMetaJson(meta).toByteArray(Charsets.UTF_8))

    fun encodeResponseMetaBase64Url(id: String, response: RelayResponse): String {
        val encoded = responseMetaJson(id, response).toByteArray(Charsets.UTF_8)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(encoded)
    }

    fun decodeBase64UrlJson(header: String): String {
        val padded = header + "=".repeat((4 - header.length % 4) % 4)
        return String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
    }

    fun parseRequestMeta(json: String): RelayRequestMeta? = try {
        val obj = Json.parseToJsonElement(json).jsonObject
        val v = (obj["v"] as? JsonPrimitive)?.intOrNull
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (v != 1 || type != TYPE_REQUEST) null else {
            val id = obj.str("id") ?: ""
            val method = obj.str("method") ?: ""
            val path = obj.str("path") ?: ""
            val query = obj.str("query") ?: ""
            if (id.isBlank() || !Regex("^[A-Za-z]+$").matches(method)) null
            else if (!path.startsWith("/") || path.any { it == '\r' || it == '\n' } ||
                query.any { it == '\r' || it == '\n' }
            ) null
            else {
                val headers = mutableMapOf<String, String>()
                val headerObj = obj["headers"] as? JsonObject
                headerObj?.forEach { (name, value) ->
                    val primitive = value as? JsonPrimitive
                    if (primitive != null && primitive.isString) headers[name.lowercase()] = primitive.content
                }
                RelayRequestMeta(
                    id = id,
                    method = method.uppercase(),
                    path = path,
                    query = query,
                    headers = headers,
                )
            }
        }
    } catch (_: Exception) {
        null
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

    fun buildWsRequestFrame(meta: RelayRequestMeta, body: ByteArray): ByteArray =
        buildFrame(requestMetaJson(meta).toByteArray(Charsets.UTF_8), body)

    fun buildWsResponseFrame(id: String, response: RelayResponse): ByteArray =
        buildFrame(responseMetaJson(id, response).toByteArray(Charsets.UTF_8), response.body)

    private fun buildFrame(metaBytes: ByteArray, body: ByteArray): ByteArray {
        val prefix = ByteBuffer.allocate(4).putInt(metaBytes.size).array()
        val out = ByteArray(4 + metaBytes.size + body.size)
        System.arraycopy(prefix, 0, out, 0, 4)
        System.arraycopy(metaBytes, 0, out, 4, metaBytes.size)
        System.arraycopy(body, 0, out, 4 + metaBytes.size, body.size)
        return out
    }

    private fun requestMetaJson(meta: RelayRequestMeta): String = buildJsonObject {
        put("v", 1)
        put("type", TYPE_REQUEST)
        put("id", meta.id)
        put("method", meta.method)
        put("path", meta.path)
        put("query", meta.query)
        put(
            "headers",
            buildJsonObject {
                meta.headers.forEach { (name, value) -> put(name.lowercase(), value) }
            },
        )
    }.toString()

    private fun responseMetaJson(id: String, response: RelayResponse): String = buildJsonObject {
        put("v", 1)
        put("type", TYPE_RESPONSE)
        put("id", id)
        put("status", response.status)
        put(
            "headers",
            buildJsonObject {
                response.headers.forEach { (name, value) -> put(name.lowercase(), value) }
            },
        )
    }.toString()

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
