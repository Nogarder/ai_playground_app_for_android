package com.aiplayground.host.probe.tunnel

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

enum class TunnelChannelKind {
    EXEC,
    SHELL,
}

enum class PublicTunnelProvider(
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
    LOCALHOST_RUN(
        id = "localhost.run",
        label = "localhost.run",
        host = "localhost.run",
        port = 22,
        username = "nokey",
        remotePort = 80,
        channelKind = TunnelChannelKind.SHELL,
        remoteCommand = null,
        hostKeyAlgorithms = "ssh-ed25519",
        hostKeySha256Pins = setOf("SHA256:pG6qrBxubYfWa1Zadu/V0NUgjEDiBds/7e2xzte/QNM"),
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
        fun fromId(id: String?): PublicTunnelProvider? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class TunnelUpdate(
    val statusText: String,
    val url: String?,
    val connected: Boolean,
)

/**
 * Phase 0 P0-09 embedded SSH reverse-tunnel probe using mwiede JSch.
 *
 * The tunnel exposes the local API port through a free third-party HTTPS
 * provider. Only the configured provider host is contacted; SSH host keys are
 * pinned by SHA-256 fingerprint, authentication is publickey with an ephemeral
 * in-memory key, and the temporary key/session state is never logged or saved.
 * Provider URLs are always public HTTPS 443; URL changes are surfaced as a new
 * URL only after re-connecting and the old URL is cleared beforehand.
 */
class PublicTunnelClient(
    private val localPort: Int,
    private val onUpdate: (TunnelUpdate) -> Unit,
) {
    private val scopeLock = Any()
    @Volatile
    private var stopped = false
    @Volatile
    private var activeSession: Session? = null
    @Volatile
    private var activeChannel: Channel? = null
    @Volatile
    private var activeIdentity: EphemeralIdentity? = null
    private var scope: CoroutineScope? = null

    fun start(provider: PublicTunnelProvider) {
        synchronized(scopeLock) {
            if (scope != null) return
            stopped = false
            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = newScope
            newScope.launch { runLoop(provider) }
        }
    }

    fun stop() {
        val currentScope: CoroutineScope?
        synchronized(scopeLock) {
            stopped = true
            currentScope = scope
            scope = null
        }
        runCatching { activeChannel?.disconnect() }
        runCatching { activeSession?.disconnect() }
        runCatching { activeIdentity?.clear() }
        currentScope?.cancel()
    }

    private fun emit(statusText: String, url: String? = null, connected: Boolean = false) {
        if (stopped) return
        runCatching { onUpdate(TunnelUpdate(statusText = statusText, url = url, connected = connected)) }
    }

    private suspend fun runLoop(provider: PublicTunnelProvider) {
        while (!stopped && currentCoroutineContext().isActive) {
            emit("正在连接 ${provider.label}…")
            var opened: OpenedTunnel? = null
            try {
                val tunnel = openTunnel(provider)
                opened = tunnel
                activeSession = tunnel.session
                activeChannel = tunnel.channel
                activeIdentity = tunnel.identity
                emit("SSH 已连接，等待公网地址…")
                val foundUrl = readUntilClosed(provider, tunnel) { url ->
                    emit("已连接 ${provider.label}（公网 HTTPS）", url, connected = true)
                }
                if (!stopped) {
                    if (foundUrl != null) {
                        emit("连接已断开，旧 URL 已失效，正在自动重连…")
                    } else {
                        emit("连接结束，正在自动重连…")
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (!stopped) {
                    emit("连接失败：${describeError(error)}（将自动重试）")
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
            if (!stopped && currentCoroutineContext().isActive) {
                delay(2_500)
            }
        }
    }

    private fun openTunnel(provider: PublicTunnelProvider): OpenedTunnel {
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
        session.connect(30_000)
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
            // JSch requires reading the channel input stream before connect();
            // calling getInputStream() afterwards replaces the output pipe and
            // can drop the URL that providers print immediately.
            val input = channel.inputStream
            channel.connect(30_000)
            return OpenedTunnel(
                jsch = jsch,
                session = session,
                channel = channel,
                identity = identity,
                input = input,
            )
        } catch (error: Throwable) {
            runCatching { session.disconnect() }
            runCatching { identity.clear() }
            throw error
        }
    }

    private fun readUntilClosed(
        provider: PublicTunnelProvider,
        tunnel: OpenedTunnel,
        onUrl: (String) -> Unit,
    ): String? {
        var foundUrl: String? = null
        BufferedReader(InputStreamReader(tunnel.input, Charsets.UTF_8)).use { reader ->
            while (!stopped) {
                val raw = reader.readLine() ?: break
                if (foundUrl == null) {
                    val url = parseProviderUrl(provider, raw)
                    if (url != null) {
                        foundUrl = url
                        onUrl(url)
                    }
                }
            }
        }
        return foundUrl
    }

    private fun parseProviderUrl(provider: PublicTunnelProvider, rawLine: String): String? {
        val line = stripAnsi(rawLine).trim()
        if (line.isEmpty()) return null
        val candidate: String? = when (provider) {
            PublicTunnelProvider.TUNNL -> {
                if (!line.startsWith("{")) null else {
                    runCatching {
                        val obj = JSONObject(line)
                        if (obj.optString("event") == "tunnel") obj.optString("url").takeIf { it.isNotBlank() } else null
                    }.getOrNull()
                }
            }
            PublicTunnelProvider.LOCALHOST_RUN -> {
                Regex("https://[A-Za-z0-9.-]+\\.app\\.lhr\\.life").find(line)?.value
            }
            PublicTunnelProvider.PINGGY -> {
                Regex("https://[A-Za-z0-9.-]+").findAll(line)
                    .map { it.value }
                    .firstOrNull { value ->
                        val host = runCatching { URI(value).host?.lowercase() }.getOrNull().orEmpty()
                        host.endsWith(".free.pinggy.net")
                    }
            }
        }
        if (candidate == null) return null
        return candidate.takeIf { isPublicHttps443(it) }
    }

    private fun isPublicHttps443(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        return scheme == "https" && !host.isNullOrEmpty() && uri.port in listOf(-1, 443) &&
            uri.userInfo == null && uri.fragment == null
    }

    private fun describeError(error: Throwable): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        return raw.replace('\n', ' ').replace('\r', ' ').take(180)
    }

    private fun stripAnsi(value: String): String =
        value.replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), "").replace("\r", "")

    private data class OpenedTunnel(
        val jsch: JSch,
        val session: Session,
        val channel: Channel,
        val identity: EphemeralIdentity,
        val input: java.io.InputStream,
    )

    companion object {
        init {
            // Android's JCE does not expose Ed25519 on all API levels that
            // JSch probes as Java 15+; use JSch's bundled BouncyCastle adapter.
            JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
        }
    }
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
        val normalized = normalizeHost(host)
        if (normalized != expectedHost.lowercase()) return HostKeyRepository.NOT_INCLUDED
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
        return if (fingerprint in allowedSha256) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }

    private fun normalizeHost(host: String): String {
        val trimmed = host.trim()
        if (trimmed.startsWith("[")) {
            return trimmed.substringAfter("[").substringBefore("]").lowercase()
        }
        return trimmed.substringBefore(":").lowercase()
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit

    override fun remove(host: String?, type: String?) = Unit

    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit

    override fun getKnownHostsRepositoryID(): String = "p0-09-pinned-host-keys"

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
