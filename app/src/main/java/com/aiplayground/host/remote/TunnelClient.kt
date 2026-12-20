package com.aiplayground.host.remote

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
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

enum class TunnelChannelKind { EXEC, SHELL }

/**
 * Free-only public SSH tunnel providers. Host keys are pinned by SHA-256; only
 * the provider host is contacted. `localhost.run` remains deferred because the
 * selected JSch build could not complete its shell-based flow in Phase 0.
 */
enum class TunnelProvider(
    val id: String,
    val label: String,
    val host: String,
    val port: Int,
    val username: String,
    val remotePort: Int,
    val channelKind: TunnelChannelKind,
    val remoteCommand: String?,
    val hostKeyAlgorithms: String,
    val hostKeySha256Pins: Set<String>,
) {
    TUNNL(
        id = "tunnl",
        label = "tunnl.gg",
        host = "proxy.tunnl.gg",
        port = 22,
        username = "tunnl",
        remotePort = 80,
        channelKind = TunnelChannelKind.EXEC,
        remoteCommand = "output=json",
        hostKeyAlgorithms = "ssh-ed25519",
        hostKeySha256Pins = setOf("SHA256:5uQ6VobmUpY4wyMmm5jnAwFtt3aX06WYDDM4ER+2WUw"),
    ),
    PINGGY(
        id = "pinggy",
        label = "Pinggy",
        host = "a.pinggy.io",
        port = 443,
        username = "pinggy",
        remotePort = 80,
        channelKind = TunnelChannelKind.SHELL,
        remoteCommand = null,
        hostKeyAlgorithms = "rsa-sha2-512,rsa-sha2-256,ssh-rsa",
        hostKeySha256Pins = setOf("SHA256:nFd5rfJMGuZXvfeRzJ/BtT3TfksAxTWMajcrHRcI7AM"),
    ),
    ;

    companion object {
        fun fromId(id: String?): TunnelProvider? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class TunnelStatus(
    val text: String,
    val url: String?,
    val connected: Boolean,
    val failed: Boolean = false,
)

/**
 * Production embedded SSH reverse-tunnel client (P2-02), promoted from the
 * Phase 0 PoC. Uses mwiede JSch + BouncyCastle with an ephemeral in-memory key,
 * publickey auth, strict pinned host keys, keepalive and automatic reconnect.
 * Provider URLs are accepted only when HTTPS on port 443. Old URLs are cleared
 * before reconnecting so a stale public address is never advertised as usable.
 * No key, session or provider token is logged or persisted.
 */
class TunnelClient(
    private val localPort: Int,
    private val onStatus: (TunnelStatus) -> Unit,
) {
    private val lock = Any()
    @Volatile
    private var stopped = false
    @Volatile
    private var activeSession: Session? = null
    @Volatile
    private var activeChannel: Channel? = null
    @Volatile
    private var activeIdentity: EphemeralIdentity? = null
    private var scope: CoroutineScope? = null

    fun start(provider: TunnelProvider) {
        synchronized(lock) {
            if (scope != null) return
            stopped = false
            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = newScope
            newScope.launch { runLoop(provider) }
        }
    }

    fun stop() {
        val currentScope: CoroutineScope?
        synchronized(lock) {
            stopped = true
            currentScope = scope
            scope = null
        }
        runCatching { activeChannel?.disconnect() }
        runCatching { activeSession?.disconnect() }
        runCatching { activeIdentity?.clear() }
        currentScope?.cancel()
    }

    private fun emit(status: TunnelStatus) {
        if (stopped) return
        runCatching { onStatus(status) }
    }

    private suspend fun runLoop(provider: TunnelProvider) {
        while (!stopped && currentCoroutineContext().isActive) {
            emit(TunnelStatus("正在连接 ${provider.label}…", url = null, connected = false))
            var opened: OpenedTunnel? = null
            try {
                val tunnel = openTunnel(provider)
                opened = tunnel
                activeSession = tunnel.session
                activeChannel = tunnel.channel
                activeIdentity = tunnel.identity
                emit(TunnelStatus("SSH 已连接，等待公网 HTTPS 地址…", url = null, connected = false))
                val foundUrl = readUntilClosed(provider, tunnel) { url ->
                    emit(TunnelStatus("已连接 ${provider.label}（公网 HTTPS）", url = url, connected = true))
                }
                if (!stopped) {
                    if (foundUrl != null) {
                        emit(TunnelStatus("连接已断开，旧 URL 已失效，正在自动重连…", url = null, connected = false, failed = true))
                    } else {
                        emit(TunnelStatus("连接结束，正在自动重连…", url = null, connected = false, failed = true))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (!stopped) {
                    emit(
                        TunnelStatus(
                            "连接失败：${describeError(error)}（将自动重试）",
                            url = null,
                            connected = false,
                            failed = true,
                        ),
                    )
                }
            } finally {
                activeSession = null
                activeChannel = null
                activeIdentity = null
                if (opened != null) {
                    runCatching { opened.channel.disconnect() }
                    runCatching { opened.session.disconnect() }
                    runCatching { opened.identity.clear() }
                    runCatching { opened.jsch.removeAllIdentity() }
                }
            }
            if (!stopped && currentCoroutineContext().isActive) delay(2_500)
        }
    }

    private fun openTunnel(provider: TunnelProvider): OpenedTunnel {
        val jsch = JSch()
        jsch.setHostKeyRepository(PinnedHostKeyRepository(provider.host, provider.hostKeySha256Pins))
        val keyPair = try {
            KeyPair.genKeyPair(jsch, KeyPair.ECDSA, 256)
        } catch (_: Throwable) {
            KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
        }
        val identity = EphemeralIdentity(keyPair, "pg-tunnel")
        jsch.addIdentity(identity, null)
        val session = jsch.getSession(provider.username, provider.host, provider.port)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("PubkeyAuthentication", "yes")
        session.setConfig("server_host_key", provider.hostKeyAlgorithms)
        session.setUserInfo(NonInteractiveUserInfo)
        session.setServerAliveInterval(15_000)
        session.setServerAliveCountMax(3)
        session.setTimeout(30_000)
        session.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int): Socket = connectAny(host, port, null)

            override fun getInputStream(socket: Socket) = socket.getInputStream()
            override fun getOutputStream(socket: Socket) = socket.getOutputStream()
        })
        // Track the session before connect so stop() can interrupt a pending
        // SSH/TCP connect instead of waiting for the timeout.
        activeSession = session
        session.connect(30_000)
        if (stopped) {
            runCatching { session.disconnect() }
            throw IOException("Tunnel stopped")
        }
        try {
            session.setPortForwardingR(provider.remotePort, "localhost", localPort)
            val channel: Channel = when (provider.channelKind) {
                TunnelChannelKind.EXEC -> (session.openChannel("exec") as ChannelExec).apply {
                    setCommand(provider.remoteCommand ?: "")
                    setInputStream(null)
                }
                TunnelChannelKind.SHELL -> (session.openChannel("shell") as ChannelShell).apply {
                    setPty(false)
                    setInputStream(null)
                }
            }
            // JSch requires reading the channel input stream before connect(),
            // otherwise getInputStream() replaces the output pipe and may drop
            // the provider banner that contains the public URL.
            val input = channel.inputStream
            activeChannel = channel
            channel.connect(30_000)
            if (stopped) {
                runCatching { channel.disconnect() }
                throw IOException("Tunnel stopped")
            }
            return OpenedTunnel(jsch, session, channel, identity, input)
        } catch (error: Throwable) {
            runCatching { session.disconnect() }
            runCatching { identity.clear() }
            throw error
        }
    }

    private fun readUntilClosed(
        provider: TunnelProvider,
        tunnel: OpenedTunnel,
        onUrl: (String) -> Unit,
    ): String? {
        var foundUrl: String? = null
        BufferedReader(InputStreamReader(tunnel.input, Charsets.UTF_8)).use { reader ->
            while (!stopped) {
                val raw = reader.readLine() ?: break
                if (foundUrl == null) {
                    val url = TunnelUrlParser.parseLine(provider, raw)
                    if (url != null) {
                        foundUrl = url
                        onUrl(url)
                    }
                }
            }
        }
        return foundUrl
    }

    private fun describeError(error: Throwable): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        return raw.replace('\n', ' ').replace('\r', ' ').take(160)
    }

    private data class OpenedTunnel(
        val jsch: JSch,
        val session: Session,
        val channel: Channel,
        val identity: EphemeralIdentity,
        val input: java.io.InputStream,
    )

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000

        /**
         * Tries every resolved address (IPv4/IPv6) instead of relying on the
         * device's first DNS answer. Emulators/networks without IPv6 otherwise
         * stall on providers that publish AAAA records.
         */
        private fun connectAny(host: String, port: Int, localBind: InetSocketAddress?): Socket {
            val addresses = java.net.InetAddress.getAllByName(host)
            var lastError: IOException? = null
            for (address in addresses) {
                val socket = Socket()
                try {
                    if (localBind != null) socket.bind(localBind)
                    socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                    return socket
                } catch (error: IOException) {
                    lastError = error
                    runCatching { socket.close() }
                }
            }
            throw lastError ?: IOException("No address for $host")
        }

        init {
            // Android's JCE lacks Ed25519 on some API levels; use JSch's
            // bundled BouncyCastle adapter for ed25519 verification.
            JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
        }
    }
}

/** Extracts provider HTTPS URLs and enforces public HTTPS 443. */
object TunnelUrlParser {
    private val URL_REGEX = Regex("https://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[A-Za-z0-9._~%-]*)?")

    fun parseLine(provider: TunnelProvider, rawLine: String): String? {
        val line = stripAnsi(rawLine).trim()
        if (line.isEmpty()) return null
        val candidates: List<String> = when (provider) {
            TunnelProvider.TUNNL -> {
                if (!line.startsWith("{")) emptyList() else {
                    runCatching {
                        val obj = Json.parseToJsonElement(line) as? JsonObject
                        val event = (obj?.get("event") as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val url = (obj?.get("url") as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (event == "tunnel" && !url.isNullOrBlank()) listOf(url) else emptyList()
                    }.getOrDefault(emptyList())
                }
            }
            TunnelProvider.PINGGY -> URL_REGEX.findAll(line).map { it.value }.toList()
        }
        return candidates.firstOrNull { candidate ->
            val host = runCatching { URI(candidate).host?.lowercase() }.getOrNull().orEmpty()
            val providerHost = when (provider) {
                TunnelProvider.PINGGY -> host.endsWith(".free.pinggy.net") || host.endsWith(".pinggy-free.link")
                TunnelProvider.TUNNL -> true
            }
            providerHost && isPublicHttps443(candidate)
        }
    }

    fun isPublicHttps443(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        return scheme == "https" && !host.isNullOrEmpty() && uri.port in listOf(-1, 443) &&
            uri.userInfo == null && uri.fragment == null && uri.rawQuery == null
    }

    private fun stripAnsi(value: String): String =
        value.replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), "").replace("\r", "")
}

private class EphemeralIdentity(
    private val keyPair: KeyPair,
    private val label: String,
) : Identity {
    override fun setPassphrase(passphrase: ByteArray?): Boolean = true
    override fun getPublicKeyBlob(): ByteArray? = keyPair.publicKeyBlob
    override fun getSignature(data: ByteArray?): ByteArray? = keyPair.getSignature(data)
    override fun getAlgName(): String? = keyPair.keyTypeString
    override fun getName(): String? = label
    override fun isEncrypted(): Boolean = false
    override fun clear() {
        runCatching { keyPair.dispose() }
    }
}

private class PinnedHostKeyRepository(
    private val expectedHost: String,
    private val allowedSha256: Set<String>,
) : HostKeyRepository {
    override fun check(host: String?, key: ByteArray?): Int {
        if (host == null || key == null) return HostKeyRepository.NOT_INCLUDED
        if (normalizeHost(host) != expectedHost.lowercase()) return HostKeyRepository.NOT_INCLUDED
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
        return if (fingerprint in allowedSha256) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }

    private fun normalizeHost(host: String): String {
        val trimmed = host.trim()
        if (trimmed.startsWith("[")) return trimmed.substringAfter("[").substringBefore("]").lowercase()
        return trimmed.substringBefore(":").lowercase()
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "pg-pinned-host-keys"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

private object NonInteractiveUserInfo : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null
    override fun getPassword(): String? = null
    override fun promptPassword(message: String?): Boolean = false
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) = Unit
    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<out String>?,
        echo: BooleanArray?,
    ): Array<String>? = null
}
