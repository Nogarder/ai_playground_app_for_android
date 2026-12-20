package com.aiplayground.host.probe.relay

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Phase 0 P0-10 phone-side relay client. Outbound-only: WSS is preferred and
 * falls back to HTTPS long-poll. Every relayed request is executed against the
 * local Ktor API on 127.0.0.1 and its raw response goes back through the relay.
 * The ticket/phoneKey stay in memory and are never logged.
 */
class PhoneRelayClient(
    private val localPort: Int,
    private val ticket: RelayTicket,
    private val onStatus: (String) -> Unit,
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
        httpClient = HttpClient(CIO) {
            install(WebSockets)
        }
        scope.launch { runClient() }
    }

    fun stop() {
        stopped = true
        runCatching { activeConnection?.disconnect() }
        scope.cancel()
        runCatching { httpClient?.close() }
        httpClient = null
    }

    private fun report(status: String) {
        runCatching { onStatus(status) }
    }

    private suspend fun CoroutineScope.runClient() {
        report("启动中…")
        var preferWss = ticket.wsUrl != null
        while (isActive && !stopped) {
            if (preferWss) {
                val wsUrl = ticket.wsUrl
                if (wsUrl == null) {
                    preferWss = false
                    continue
                }
                report("WSS 连接中…")
                var connected = false
                try {
                    connectWss(wsUrl) { connected = true }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    // Fall through to the transport decision below.
                }
                if (!isActive || stopped) break
                if (connected) {
                    if (ticket.pollUrl != null) {
                        report("WSS 已断开，改用长轮询…")
                        preferWss = false
                    } else {
                        report("WSS 已断开，重连中…")
                        delay(1_500)
                    }
                } else {
                    if (ticket.pollUrl != null) {
                        report("WSS 连接失败，改用长轮询…")
                        preferWss = false
                    } else {
                        report("WSS 连接失败，重试中…")
                        delay(1_500)
                    }
                }
            } else {
                val pollUrl = ticket.pollUrl
                if (pollUrl == null) {
                    report("缺少可用中转地址")
                    delay(3_000)
                    continue
                }
                try {
                    report("长轮询中…")
                    runPollOnce(pollUrl)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    report("长轮询失败，重试中…")
                    delay(1_000)
                }
            }
        }
    }

    private suspend fun connectWss(url: String, onConnected: () -> Unit) {
        val client = httpClient ?: return
        client.webSocket(
            urlString = url,
            request = {
                header("X-PG-Phone-Key", ticket.phoneKey)
            },
        ) {
            onConnected()
            report("WSS 已连接")
            Log.i(LOG_TAG, "phone relay transport=wss")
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

    private fun runPollOnce(pollUrl: String) {
        val separator = if (pollUrl.contains('?')) "&" else "?"
        val connection = URL(pollUrl + separator + "wait=25000").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 10_000
        connection.readTimeout = 35_000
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
                            Log.i(LOG_TAG, "phone relay transport=long-poll")
                            val response = safeForwardLocally(meta, body)
                            sendPollResponse(meta.id, response)
                        }
                    }
                }
                204 -> Unit
                else -> {
                    connection.errorStream?.use { it.readBytes() }
                    throw IOException("relay poll HTTP $status")
                }
            }
        } finally {
            connection.disconnect()
            if (activeConnection === connection) activeConnection = null
        }
    }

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
            val payload = JSONObject()
                .put("error", JSONObject()
                    .put("code", "host_unreachable")
                    .put("message", "The phone local API could not be reached.")
                    .put("hint", "Keep the connection open and retry."))
                .toString()
                .toByteArray(Charsets.UTF_8)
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
        private const val LOG_TAG = "PGP0R"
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
