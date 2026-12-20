package com.aiplayground.host.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

data class RelayStatus(
    val text: String,
    val connected: Boolean,
    val transport: String? = null,
    val failed: Boolean = false,
)

/** HTTP failure from a phone relay endpoint; carries only safe protocol metadata (never the URL or keys). */
private class RelayHttpFailure(
    val status: Int,
    val contentType: String,
    val serverCode: String?,
) : IOException("relay HTTP $status") {
    val retryable: Boolean get() = status == 408 || status == 429 || status >= 500

    val userMessage: String
        get() {
            val html = contentType.contains("text/html") || contentType.contains("application/xhtml")
            val codePart = serverCode?.let { "，$it" }.orEmpty()
            return when (status) {
                401 -> "HTTP 401$codePart：中转拒绝了手机密钥，票据可能已过期或不匹配，请重新粘贴宿主最新 PGR1 票据"
                403 -> if (html) {
                    "HTTP 403（网页响应）：公网入口被前置网关拦截，通常是公网地址不完整、缺少平台要求的固定网关查询参数（如 ?sharecode=…）或未公开访问；请关闭连接后核对“中转地址（可选覆盖）”或让宿主重新部署并生成新票据"
                } else {
                    "HTTP 403$codePart：中转拒绝访问"
                }
                404 -> if (html) {
                    "HTTP 404（网页响应）：中转地址下找不到服务，请核对中转地址（含部署路径和固定网关查询参数，如 ?sharecode=…）或重新部署"
                } else {
                    "HTTP 404$codePart：中转服务不存在，请核对中转地址或重新部署"
                }
                408 -> "HTTP 408：中转请求超时"
                429 -> "HTTP 429：中转限流"
                in 500..599 -> "HTTP $status$codePart：中转或宿主服务暂时不可用"
                else -> "HTTP $status$codePart${if (html) "（网页响应）" else ""}"
            }
        }
}

private object RelayErrorClassifier {
    fun friendly(error: Throwable): String = when (error) {
        is RelayHttpFailure -> error.userMessage
        is SocketTimeoutException -> "连接超时"
        is UnknownHostException -> "无法解析域名"
        is ConnectException -> "无法连接服务器"
        is SSLException -> "TLS 握手失败"
        is IOException -> "网络异常"
        else -> "网络异常"
    }
}

/**
 * Production phone-side relay client (P2-04, protocol v1). Outbound-only:
 * prefers WSS and falls back to HTTPS long-poll. Every relayed request is
 * forwarded to the phone's local API on 127.0.0.1 and the raw status/headers/
 * body are returned. The PGR1/phoneKey stay in memory and are never logged.
 * This class does not accept or handle the consumer `agentKey`.
 */
class RelayClient(
    private val localPort: Int,
    private val ticket: RelayTicket,
    private val onStatus: (RelayStatus) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var stopped = false
    @Volatile
    private var activeConnection: HttpURLConnection? = null
    @Volatile
    private var httpClient: HttpClient? = null

    fun start() {
        if (httpClient != null || stopped) return
        httpClient = HttpClient(CIO) { install(WebSockets) }
        scope.launch { runClient() }
    }

    fun stop() {
        stopped = true
        runCatching { activeConnection?.disconnect() }
        scope.cancel()
        runCatching { httpClient?.close() }
        httpClient = null
    }

    private fun report(status: RelayStatus) {
        if (stopped) return
        runCatching { onStatus(status) }
    }

    private suspend fun runClient() {
        report(RelayStatus("启动中…", connected = false))
        var preferWss = ticket.wsUrl != null
        var pollConfirmed = false
        var retryDelayMs = 0L
        var attempt = 0
        while (currentCoroutineContext().isActive && !stopped) {
            if (preferWss) {
                val wsUrl = ticket.wsUrl
                if (wsUrl == null) {
                    preferWss = false
                    continue
                }
                report(RelayStatus("WSS 连接中…", connected = false))
                var connectedOnce = false
                var wssError: Throwable? = null
                try {
                    connectWss(wsUrl) { connectedOnce = true }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    wssError = error
                    // Fall through to transport decision below.
                }
                if (!currentCoroutineContext().isActive || stopped) break
                if (connectedOnce) {
                    attempt = 0
                    retryDelayMs = 0
                    if (ticket.pollUrl != null) {
                        report(RelayStatus("WSS 已断开，改用长轮询…", connected = false))
                        preferWss = false
                    } else {
                        attempt += 1
                        retryDelayMs = nextBackoff(retryDelayMs)
                        report(
                            RelayStatus(
                                "WSS 已断开，${retryDelayMs / 1000} 秒后重试（第 $attempt 次）",
                                connected = false, failed = true,
                            ),
                        )
                        delay(retryDelayMs)
                    }
                } else {
                    if (ticket.pollUrl != null) {
                        report(RelayStatus("WSS 连接失败，改用长轮询校验…", connected = false))
                        preferWss = false
                    } else {
                        attempt += 1
                        retryDelayMs = nextBackoff(retryDelayMs)
                        val reason = wssError?.let { RelayErrorClassifier.friendly(it) } ?: "网络异常"
                        report(
                            RelayStatus(
                                "WSS 连接失败（$reason），${retryDelayMs / 1000} 秒后重试（第 $attempt 次）",
                                connected = false, failed = true,
                            ),
                        )
                        delay(retryDelayMs)
                    }
                }
            } else {
                val pollUrl = ticket.pollUrl
                if (pollUrl == null) {
                    report(RelayStatus("缺少可用中转地址", connected = false, failed = true))
                    delay(3_000)
                    continue
                }
                try {
                    if (!pollConfirmed) {
                        report(RelayStatus("长轮询连接中…", connected = false))
                        // Probe with wait=0 first so an HTTP/auth/gateway failure is
                        // reported before claiming the transport is connected.
                        runPollOnce(pollUrl, waitMs = 0)
                        pollConfirmed = true
                        retryDelayMs = 0
                        attempt = 0
                        report(RelayStatus("长轮询已连接", connected = true, transport = "poll"))
                    } else {
                        runPollOnce(pollUrl, waitMs = LONG_POLL_WAIT_MS)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (failure: RelayHttpFailure) {
                    pollConfirmed = false
                    if (!failure.retryable) {
                        report(
                            RelayStatus(
                                "中转连接失败：${failure.userMessage}。已停止自动重试；请检查中转票据/中转地址或宿主部署后重新开始连接。",
                                connected = false, failed = true,
                            ),
                        )
                        break
                    }
                    attempt += 1
                    retryDelayMs = nextBackoff(retryDelayMs)
                    report(
                        RelayStatus(
                            "长轮询暂时失败（${RelayErrorClassifier.friendly(failure)}），${retryDelayMs / 1000} 秒后重试（第 $attempt 次）",
                            connected = false, failed = true,
                        ),
                    )
                    delay(retryDelayMs)
                } catch (error: Throwable) {
                    pollConfirmed = false
                    attempt += 1
                    retryDelayMs = nextBackoff(retryDelayMs)
                    val reason = RelayErrorClassifier.friendly(error)
                    report(
                        RelayStatus(
                            "长轮询连接失败（$reason），${retryDelayMs / 1000} 秒后重试（第 $attempt 次）",
                            connected = false, failed = true,
                        ),
                    )
                    delay(retryDelayMs)
                }
            }
        }
    }

    private fun nextBackoff(currentMs: Long): Long =
        if (currentMs <= 0L) INITIAL_RETRY_DELAY_MS else minOf(currentMs * 2, MAX_RETRY_DELAY_MS)

    private suspend fun connectWss(url: String, onConnected: () -> Unit) {
        val client = httpClient ?: return
        client.webSocket(
            urlString = url,
            request = { header("X-PG-Phone-Key", ticket.phoneKey) },
        ) {
            onConnected()
            report(RelayStatus("WSS 已连接", connected = true, transport = "wss"))
            for (frame in incoming) {
                when (frame) {
                    is Frame.Binary -> {
                        val parsed = RelayEnvelopeCodec.parseWsRequestFrame(frame.readBytes()) ?: continue
                        val response = safeForwardLocally(parsed.first, parsed.second)
                        send(Frame.Binary(true, RelayEnvelopeCodec.buildWsResponseFrame(parsed.first.id, response)))
                    }
                    is Frame.Text -> Unit
                    is Frame.Ping -> send(Frame.Pong(frame.data))
                    is Frame.Pong -> Unit
                    is Frame.Close -> break
                }
            }
        }
    }

    private fun runPollOnce(pollUrl: String, waitMs: Int) {
        val separator = if (pollUrl.contains('?')) "&" else "?"
        val connection = URL(pollUrl + separator + "wait=$waitMs").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 10_000
        connection.readTimeout = if (waitMs <= 0) 15_000 else 35_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("X-PG-Phone-Key", ticket.phoneKey)
        connection.setRequestProperty("Accept", "application/octet-stream")
        activeConnection = connection
        try {
            val status = connection.responseCode
            when (status) {
                200 -> {
                    val envelope = connection.getHeaderField("X-PG-Envelope")
                    val body = connection.inputStream.use { it.readBytes() }
                    if (envelope != null) {
                        val meta = RelayEnvelopeCodec.parseRequestEnvelopeBase64(envelope)
                        if (meta != null) {
                            val response = safeForwardLocally(meta, body)
                            sendPollResponse(meta.id, response)
                        }
                    }
                }
                204 -> Unit
                else -> {
                    val contentType = connection.contentType.orEmpty().lowercase(Locale.ROOT)
                    val body = readLimited(connection.errorStream, 4096)
                    throw RelayHttpFailure(status, contentType, parseRelayErrorCode(body))
                }
            }
        } finally {
            connection.disconnect()
            if (activeConnection === connection) activeConnection = null
        }
    }

    private fun readLimited(stream: InputStream?, maxBytes: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        return try {
            stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    total += read
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            ByteArray(0)
        }
    }

    private fun parseRelayErrorCode(body: ByteArray): String? = runCatching {
        if (body.isEmpty()) return@runCatching null
        val root = Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
        val error = root["error"] as? JsonObject ?: return@runCatching null
        val raw = (error["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@runCatching null
        raw.takeIf { it.length in 1..64 && Regex("^[a-z0-9_]+$").matches(it) }
    }.getOrNull()

    private fun sendPollResponse(id: String, response: RelayResponse) {
        val responseUrl = ticket.responseUrl ?: throw IOException("relay ticket has no pollUrl")
        val body = response.body
        val connection = URL(responseUrl).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 10_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = false
        connection.doOutput = true
        connection.setRequestProperty("X-PG-Phone-Key", ticket.phoneKey)
        connection.setRequestProperty(
            "X-PG-Envelope",
            RelayEnvelopeCodec.encodeResponseMetaBase64Url(id, response),
        )
        connection.setRequestProperty("Content-Type", "application/octet-stream")
        connection.setFixedLengthStreamingMode(body.size)
        activeConnection = connection
        try {
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299) {
                connection.errorStream?.use { it.readBytes() }
                throw IOException("relay response HTTP $status")
            }
            connection.inputStream?.use { it.readBytes() }
        } finally {
            connection.disconnect()
            if (activeConnection === connection) activeConnection = null
        }
    }

    private fun safeForwardLocally(meta: RelayRequestMeta, body: ByteArray): RelayResponse {
        return try {
            forwardLocally(meta, body)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            val payload = buildString {
                append("{\"error\":{\"code\":\"host_unreachable\",")
                append("\"message\":\"The phone local API could not be reached.\",")
                append("\"hint\":\"Keep the connection open and retry.\"}}")
            }.toByteArray(Charsets.UTF_8)
            RelayResponse(
                status = 502,
                headers = mapOf("content-type" to "application/json; charset=utf-8"),
                body = payload,
            )
        }
    }

    private fun forwardLocally(meta: RelayRequestMeta, body: ByteArray): RelayResponse {
        val query = if (meta.query.isEmpty()) "" else "?" + meta.query
        val url = URL("http://127.0.0.1:$localPort${meta.path}$query")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = meta.method
            connection.connectTimeout = 15_000
            connection.readTimeout = 120_000
            connection.instanceFollowRedirects = false
            for ((name, value) in meta.headers) {
                val lower = name.lowercase(Locale.ROOT)
                if (lower in DROPPED_REQUEST_HEADERS) continue
                runCatching { connection.setRequestProperty(lower, value) }
            }
            val writesBody = body.isNotEmpty() || meta.method in BODY_METHODS
            if (writesBody) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val responseHeaders = mutableMapOf<String, String>()
            for ((name, values) in connection.headerFields) {
                if (name == null || values == null) continue
                val lower = name.lowercase(Locale.ROOT)
                if (lower in DROPPED_RESPONSE_HEADERS) continue
                responseHeaders[lower] = values.joinToString(", ")
            }
            val stream = if (status in 200..299) {
                runCatching { connection.inputStream }.getOrNull()
            } else {
                connection.errorStream
            }
            val responseBody = stream?.use { it.readBytes() } ?: ByteArray(0)
            return RelayResponse(status = status, headers = responseHeaders, body = responseBody)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val INITIAL_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 30_000L
        private const val LONG_POLL_WAIT_MS = 25_000

        private val BODY_METHODS = setOf("POST", "PUT", "PATCH")
        private val DROPPED_REQUEST_HEADERS = setOf(
            "host",
            "content-length",
            "connection",
            "keep-alive",
            "transfer-encoding",
            "upgrade",
            "te",
            "trailer",
            "expect",
            "x-pg-relay-key",
            "x-pg-phone-key",
            "x-pg-envelope",
        )
        private val DROPPED_RESPONSE_HEADERS = setOf(
            "content-length",
            "connection",
            "keep-alive",
            "transfer-encoding",
            "trailer",
            "upgrade",
        )
    }
}
