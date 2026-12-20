package com.aiplayground.host.remote

import com.aiplayground.host.settings.TunnelProviderChoice

data class RemoteChannelStatus(
    val tunnelRequested: Boolean = false,
    val tunnelProviderLabel: String? = null,
    val tunnelStatus: String? = null,
    val tunnelUrl: String? = null,
    val tunnelConnected: Boolean = false,
    val tunnelFailed: Boolean = false,
    val relayRequested: Boolean = false,
    val relayHost: String? = null,
    val relayStatus: String? = null,
    val relayConnected: Boolean = false,
    val relayTransport: String? = null,
    val relayFailed: Boolean = false,
)

/**
 * Owns the production public-tunnel client and phone relay client for one
 * connection lifecycle. Each channel has independent status/errors; callbacks
 * from a stopped generation are ignored. No secret is included in the status.
 */
class RemoteAccessManager(
    private val localPort: Int,
    private val allowLocalCleartext: Boolean,
    private val onUpdate: (RemoteChannelStatus) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var tunnel: TunnelClient? = null
    private var relay: RelayClient? = null
    private var state = RemoteChannelStatus()

    fun start(
        relayTicket: RelayTicket?,
        tunnelProvider: TunnelProviderChoice?,
        relaySkipReason: String? = null,
    ): RemoteChannelStatus {
        val gen: Long
        val initial: RemoteChannelStatus
        synchronized(lock) {
            stopClientsLocked()
            generation += 1
            gen = generation
            val tunnelRequested = tunnelProvider != null
            val relayRequested = relayTicket != null
            initial = RemoteChannelStatus(
                tunnelRequested = tunnelRequested,
                tunnelProviderLabel = tunnelProvider?.label,
                tunnelStatus = if (tunnelRequested) "准备连接公网隧道…" else null,
                relayRequested = relayRequested,
                relayHost = relayTicket?.relayHost?.takeIf { it.isNotBlank() },
                relayStatus = when {
                    relayRequested -> "准备连接中转…"
                    !relaySkipReason.isNullOrBlank() -> relaySkipReason
                    else -> null
                },
            )
            state = initial
        }
        publish(initial)
        if (tunnelProvider != null) {
            val client = TunnelClient(localPort) { status ->
                val next = synchronized(lock) {
                    if (gen != generation) return@synchronized null
                    state = state.copy(
                        tunnelStatus = status.text,
                        tunnelUrl = if (status.connected) status.url else null,
                        tunnelConnected = status.connected,
                        tunnelFailed = status.failed,
                    )
                    state
                }
                if (next != null) publish(next)
            }
            val accepted = synchronized(lock) {
                if (gen != generation) false else {
                    tunnel = client
                    true
                }
            }
            if (accepted) client.start(tunnelProvider.toProvider())
        }
        if (relayTicket != null) {
            val client = RelayClient(localPort, relayTicket) { status ->
                val next = synchronized(lock) {
                    if (gen != generation) return@synchronized null
                    state = state.copy(
                        relayStatus = status.text,
                        relayConnected = status.connected,
                        relayTransport = status.transport,
                        relayFailed = status.failed && !status.connected,
                    )
                    state
                }
                if (next != null) publish(next)
            }
            val accepted = synchronized(lock) {
                if (gen != generation) false else {
                    relay = client
                    true
                }
            }
            if (accepted) client.start()
        }
        return initial
    }

    fun stop() {
        synchronized(lock) {
            generation += 1
            stopClientsLocked()
            state = RemoteChannelStatus()
        }
    }

    fun snapshot(): RemoteChannelStatus = synchronized(lock) { state }

    private fun stopClientsLocked() {
        tunnel?.let { client -> runCatching { client.stop() } }
        relay?.let { client -> runCatching { client.stop() } }
        tunnel = null
        relay = null
    }

    private fun publish(value: RemoteChannelStatus) {
        runCatching { onUpdate(value) }
    }

    private fun TunnelProviderChoice.toProvider(): TunnelProvider = when (this) {
        TunnelProviderChoice.TUNNL -> TunnelProvider.TUNNL
        TunnelProviderChoice.PINGGY -> TunnelProvider.PINGGY
    }
}
