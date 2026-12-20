package com.aiplayground.host.runtime

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.aiplayground.host.BuildConfig
import com.aiplayground.host.api.ApiServer
import com.aiplayground.host.api.DefaultContentProvider
import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.core.ConnectionPromptBuilder
import com.aiplayground.host.remote.RelayTicket
import com.aiplayground.host.remote.RelayTicketParser
import com.aiplayground.host.remote.RemoteAccessManager
import com.aiplayground.host.remote.RemoteChannelStatus
import com.aiplayground.host.session.ClientSnapshot
import com.aiplayground.host.session.ConnectionEndpointProvider
import com.aiplayground.host.session.ConnectionSession
import com.aiplayground.host.session.DirectTicket
import com.aiplayground.host.session.WindowSnapshot
import com.aiplayground.host.settings.AuditStore
import com.aiplayground.host.settings.AgentScopeStore
import com.aiplayground.host.settings.ConnectionMode
import com.aiplayground.host.settings.ForegroundSettingsProvider
import com.aiplayground.host.settings.HostIdentityStore
import com.aiplayground.host.settings.HostSettings
import com.aiplayground.host.settings.HostSettingsStore
import com.aiplayground.host.prompts.PromptLibraryStore
import com.aiplayground.host.workspace.MvpTemplateRepository
import com.aiplayground.host.workspace.WorkspaceStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class HostConnectionSnapshot(
    val active: Boolean = false,
    val starting: Boolean = false,
    val window: WindowSnapshot? = null,
    val client: ClientSnapshot? = null,
    val lanUrls: List<String> = emptyList(),
    val directUrls: List<String> = emptyList(),
    val ticket: String? = null,
    val port: Int = ApiContract.DEFAULT_PORT,
    val mode: ConnectionMode = ConnectionMode.AUTO,
    val remote: RemoteChannelStatus = RemoteChannelStatus(),
    val lanError: String? = null,
    val error: String? = null,
) {
    val waitingForHandshake: Boolean get() = active && client == null && window != null
    val expiredWindow: Boolean get() = active && client == null && window == null
}

private class RuntimeEndpoints(
    override val phoneId: String,
    private val name: String,
) : ConnectionEndpointProvider {
    @Volatile
    var lanUrls: List<String> = emptyList()

    @Volatile
    var directUrls: List<String> = emptyList()

    override fun phoneName(): String = name
    override fun lanBaseUrls(): List<String> = lanUrls
    override fun directBaseUrls(): List<String> = directUrls
}

/**
 * Application-scoped host runtime: workspace, in-memory ConnectionSession,
 * local API listeners (loopback for remote channels, WLAN for local route),
 * production tunnel/relay clients, handshake window and foreground service.
 * Close/reset/task-removal revokes the in-memory long key and stops all
 * listeners/clients; workspace files persist. Remote access is off by default.
 */
class HostRuntime(context: Context) {
    private val appContext = context.applicationContext
    val settingsStore = HostSettingsStore(appContext)
    val agentScope: AgentScopeStore = AgentScopeStore(appContext)
    private val identityStore = HostIdentityStore(appContext)
    private val auditStore = AuditStore(appContext)
    val workspace: WorkspaceStore = WorkspaceStore(
        rootDir = File(appContext.filesDir, "playground"),
        templateRepository = MvpTemplateRepository,
    )
    val promptLibrary: PromptLibraryStore = PromptLibraryStore(
        File(appContext.filesDir, PromptLibraryStore.FILE_NAME),
    )
    private val settingsProvider = ForegroundSettingsProvider { settingsStore.load().foreground }
    val runtimeManager: RuntimeManager = RuntimeManager(
        context = appContext,
        workspace = workspace,
        settingsProvider = settingsProvider,
        keepScreenOnProvider = { settingsStore.load().keepScreenOn },
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val allowLocalCleartext: Boolean = BuildConfig.DEBUG

    private var session: ConnectionSession? = null
    private var servers: List<ApiServer> = emptyList()
    private var endpointsState: RuntimeEndpoints? = null
    private var remoteManager: RemoteAccessManager? = null
    private var remoteStatus: RemoteChannelStatus = RemoteChannelStatus()
    private var customDirectUrlActive: String? = null
    private var tickerJob: Job? = null
    private var lanUrls: List<String> = emptyList()
    private var directUrls: List<String> = emptyList()
    private var ticket: String? = null
    private var boundPort: Int = ApiContract.DEFAULT_PORT
    private var boundMode: ConnectionMode = ConnectionMode.AUTO
    private var hostName: String = HostSettings.DEFAULT_DEVICE_NAME
    private var starting: Boolean = false
    private var lastError: String? = null
    private var lastAuditedClientId: String? = null
    private var lanError: String? = null

    private val _state = MutableStateFlow(HostConnectionSnapshot())
    val state: StateFlow<HostConnectionSnapshot> = _state.asStateFlow()
    private val _settings = MutableStateFlow(settingsStore.load())
    val settingsState: StateFlow<HostSettings> = _settings.asStateFlow()

    init {
        val settings = settingsStore.load()
        _settings.value = settings
        boundPort = settings.port
        boundMode = settings.connectionMode
        hostName = settings.deviceName
        _state.value = HostConnectionSnapshot(port = boundPort, mode = boundMode)
    }

    fun currentSettings(): HostSettings = settingsStore.load()

    private fun isConnectionActiveLocked(): Boolean =
        session != null || servers.isNotEmpty() || starting || remoteManager != null

    /**
     * Saves settings. Device name, port, connection mode, remote switch,
     * tunnel provider, relay ticket and custom direct URL are rejected while a
     * connection is starting/active. Foreground waiting settings stay live.
     */
    fun updateSettings(newSettings: HostSettings): Result<Unit> = synchronized(lock) {
        val old = settingsStore.load()
        val normalized = newSettings.normalized()
        val isActive = isConnectionActiveLocked()
        if (isActive && !normalized.connectionCriticalEquals(old)) {
            return Result.failure(
                IllegalStateException("连接开启时不能修改设备名、本地端口、连接方式、远程访问配置或握手提示词；请先关闭连接。"),
            )
        }
        if (normalized.remoteAccessEnabled) {
            if (normalized.relayTicket.isNotBlank()) {
                val parseError = runCatching {
                    RelayTicketParser.parse(normalized.relayTicket, allowLocalCleartext)
                }.exceptionOrNull()
                if (parseError != null) {
                    return Result.failure(IllegalStateException(parseError.message ?: "中转票据无效。"))
                }
            }
            if (normalized.relayBaseOverride.isNotBlank()) {
                val baseError = runCatching {
                    RelayTicketParser.normalizeRelayBase(normalized.relayBaseOverride, allowLocalCleartext)
                }.exceptionOrNull()
                if (baseError != null) {
                    return Result.failure(IllegalStateException(baseError.message ?: "中转地址无效。"))
                }
            }
            if (normalized.customDirectUrl.isNotBlank() && !DirectTicket.isValidDirectUrl(normalized.customDirectUrl)) {
                return Result.failure(
                    IllegalStateException("自定义公网入口无效：只接受 HTTPS 443 地址（可带路径，不含查询或片段）。"),
                )
            }
        }
        settingsStore.save(normalized)
        _settings.value = normalized
        if (!isActive) {
            boundPort = normalized.port
            boundMode = normalized.connectionMode
            hostName = normalized.deviceName
            lastError = null
            remoteStatus = RemoteChannelStatus()
            publishStateLocked()
        }
        Result.success(Unit)
    }

    fun startConnection(): Result<Unit> {
        synchronized(lock) {
            if (isConnectionActiveLocked()) {
                return Result.failure(IllegalStateException("连接已经开启或正在启动。"))
            }
            starting = true
            lastError = null
            remoteStatus = RemoteChannelStatus()
            lanError = null
            publishStateLocked()
        }
        val settings = settingsStore.load()
        val mode = settings.connectionMode
        val remoteEnabled = settings.remoteAccessEnabled
        val lanWanted = mode.usesLan
        val relayWanted = remoteEnabled && mode.usesRelay
        val tunnelWanted = remoteEnabled && mode.usesTunnel
        val loopbackNeeded = relayWanted || tunnelWanted
        val customUrl = settings.customDirectUrl.trim()
        val customActive = remoteEnabled && mode.usesTunnel && customUrl.isNotEmpty()
        if (customActive && !DirectTicket.isValidDirectUrl(customUrl)) {
            return startFailed("自定义公网入口无效：只接受 HTTPS 443 地址（可带路径，不含查询或片段）。")
        }

        var parsedRelay: RelayTicket? = null
        var relaySkipReason: String? = null
        if (relayWanted) {
            val raw = settings.relayTicket.trim()
            if (raw.isEmpty()) {
                if (mode == ConnectionMode.RELAY_ONLY) {
                    return startFailed("仅中转需要先粘贴有效的中转票据（以 PGR1. 开头）。请在远程访问设置中填写后再开始连接。")
                }
                relaySkipReason = "未配置中转票据，已跳过中转"
            } else {
                val parsed = runCatching { RelayTicketParser.parse(raw, allowLocalCleartext) }
                if (parsed.isFailure) {
                    if (mode == ConnectionMode.RELAY_ONLY) {
                        return startFailed(
                            "中转票据无效：${parsed.exceptionOrNull()?.message ?: "格式错误"}。请向中转宿主重新获取 PGR1. 票据。",
                        )
                    }
                    relaySkipReason = "中转票据无效，已跳过中转"
                } else {
                    parsedRelay = parsed.getOrNull()
                }
                val baseTicket = parsedRelay
                val override = settings.relayBaseOverride.trim()
                if (baseTicket != null && override.isNotEmpty()) {
                    val overridden = runCatching {
                        RelayTicketParser.withBaseOverride(baseTicket, override, allowLocalCleartext)
                    }
                    if (overridden.isFailure) {
                        val reason = overridden.exceptionOrNull()?.message ?: "中转地址无效"
                        if (mode == ConnectionMode.RELAY_ONLY) {
                            return startFailed("中转地址无效：$reason")
                        }
                        parsedRelay = null
                        relaySkipReason = "中转地址无效，已跳过中转"
                    } else {
                        parsedRelay = overridden.getOrNull()
                    }
                }
            }
        }

        val addresses = if (lanWanted) LanAddressResolver.wlanIpv4Addresses(appContext) else emptyList()
        val lanRequired = mode == ConnectionMode.LOCAL_ONLY || (mode == ConnectionMode.AUTO && !remoteEnabled)
        if (lanWanted && addresses.isEmpty() && lanRequired) {
            return startFailed("未检测到可用的 Wi-Fi/局域网地址。请先连接同一 Wi-Fi 或开启热点后再开始连接。")
        }
        val chosenHost = addresses.firstOrNull()
        val chosenPort = settings.port
        val deviceName = settings.deviceName
        val phoneId = identityStore.phoneId()
        val newSession = ConnectionSession()
        val endpoints = RuntimeEndpoints(phoneId, deviceName)
        val lanUrls = if (lanWanted && chosenHost != null) listOf("http://$chosenHost:$chosenPort") else emptyList()
        endpoints.lanUrls = lanUrls
        endpoints.directUrls = emptyList()
        val newServers = mutableListOf<ApiServer>()
        var lanServerStarted = false
        var localListenerError: String? = null

        fun createServer(bindHost: String): ApiServer = ApiServer(
            workspace = workspace,
            connection = newSession,
            content = DefaultContentProvider,
            settingsProvider = settingsProvider,
            handshakePromptProvider = { currentSettings().handshakePrompt() },
            hostInfoProvider = AndroidHostInfoProvider(appContext),
            endpoints = endpoints,
            bindHost = bindHost,
            port = chosenPort,
            onStateChanged = { publishState() },
            runtime = runtimeManager,
            agentScope = agentScope,
        )

        if (loopbackNeeded) {
            val loopback = createServer("127.0.0.1")
            try {
                loopback.start()
                newServers += loopback
            } catch (_: Throwable) {
                runCatching { loopback.stop() }
                newSession.closeConnection()
                return startFailed(
                    "无法启动远程通道所需的本地服务：端口 $chosenPort 可能被占用。请关闭连接后更换本地端口再试。",
                )
            }
        }
        if (lanWanted && chosenHost != null) {
            val lanServer = createServer(chosenHost)
            try {
                lanServer.start()
                newServers += lanServer
                lanServerStarted = true
            } catch (_: Throwable) {
                runCatching { lanServer.stop() }
                localListenerError = "本地（WLAN）通道启动失败：端口 $chosenPort 可能被占用；其他可用通道将继续尝试。"
                if (lanRequired || newServers.isEmpty()) {
                    newServers.forEach { runCatching { it.stop() } }
                    newSession.closeConnection()
                    return startFailed("无法启动本地连接服务：端口 $chosenPort 可能被占用，或当前网络接口不可用。请关闭连接后重试或更换端口。")
                }
            }
        }
        if (newServers.isEmpty()) {
            newSession.closeConnection()
            return startFailed("未能启动任何连接通道。请检查本地网络和远程配置后重试。")
        }
        val actualLanUrls = if (lanServerStarted) lanUrls else emptyList()
        endpoints.lanUrls = actualLanUrls
        val initialDirectUrls = if (customActive) listOf(customUrl) else emptyList()
        endpoints.directUrls = initialDirectUrls
        newSession.openWindow()

        var manager: RemoteAccessManager? = null
        manager = RemoteAccessManager(chosenPort, allowLocalCleartext) { status ->
            onRemoteStatus(manager, status)
        }
        synchronized(lock) {
            session = newSession
            servers = newServers
            endpointsState = endpoints
            remoteManager = manager
            remoteStatus = RemoteChannelStatus()
            customDirectUrlActive = if (customActive) customUrl else null
            this.lanUrls = actualLanUrls
            this.directUrls = initialDirectUrls
            this.ticket = null
            lanError = localListenerError
            boundPort = chosenPort
            boundMode = mode
            hostName = deviceName
            starting = false
            lastError = null
            lastAuditedClientId = null
            auditStore.record(
                "connection_started",
                "mode=$mode; port=$chosenPort; remote=$remoteEnabled",
            )
            refreshDerivedLocked()
            startTickerLocked()
            // Start clients while holding the runtime lock (RemoteAccessManager
            // calls back synchronously; Java/Kotlin monitors are reentrant) so
            // an immediate stopConnection cannot race with manager.start().
            runCatching {
                manager?.start(
                    relayTicket = parsedRelay,
                    tunnelProvider = if (tunnelWanted) settings.tunnelProvider else null,
                    relaySkipReason = relaySkipReason,
                )
            }
            refreshDerivedLocked()
            publishStateLocked()
        }
        runCatching {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, HostConnectionService::class.java),
            )
        }
        return Result.success(Unit)
    }

    private fun onRemoteStatus(owner: RemoteAccessManager?, status: RemoteChannelStatus) {
        if (owner == null) return
        synchronized(lock) {
            if (remoteManager !== owner) return
            remoteStatus = status
            refreshDerivedLocked()
            publishStateLocked()
        }
    }

    private fun refreshDerivedLocked() {
        val currentEndpoints = endpointsState
        val direct = buildList {
            remoteStatus.tunnelUrl?.takeIf { remoteStatus.tunnelConnected }?.let { add(it) }
            customDirectUrlActive?.let { add(it) }
        }.distinct().filter { DirectTicket.isValidDirectUrl(it) }
        directUrls = direct
        currentEndpoints?.directUrls = direct
        currentEndpoints?.lanUrls = lanUrls
        val currentSession = session
        val currentWindow = currentSession?.windowSnapshot(nowMs())
        ticket = if (currentWindow == null) {
            null
        } else {
            val phoneId = currentEndpoints?.phoneId
            if (phoneId == null) null else DirectTicket.build(
                phoneId = phoneId,
                name = currentEndpoints.phoneName(),
                lanUrls = lanUrls,
                directUrls = direct,
                issuedAtMs = nowMs(),
            )
        }
    }

    private fun startFailed(message: String): Result<Unit> {
        synchronized(lock) {
            starting = false
            lastError = message
            remoteStatus = RemoteChannelStatus()
            lanError = null
            directUrls = emptyList()
            ticket = null
            customDirectUrlActive = null
            val settings = settingsStore.load()
            boundPort = settings.port
            boundMode = settings.connectionMode
            hostName = settings.deviceName
            publishStateLocked()
        }
        return Result.failure(IllegalStateException(message))
    }

    fun closeHandshakeWindow() = synchronized(lock) {
        val current = session ?: return@synchronized
        current.closeHandshakeWindow()
        refreshDerivedLocked()
        publishStateLocked()
    }

    fun regenerateWindow(): Result<Unit> = synchronized(lock) {
        val current = session
        if (current == null) {
            Result.failure(IllegalStateException("连接尚未开启。"))
        } else {
            try {
                current.regenerateWindow(nowMs())
                refreshDerivedLocked()
                Result.success(Unit)
            } catch (error: Exception) {
                Result.failure(error)
            } finally {
                publishStateLocked()
            }
        }
    }

    fun resetConnection(): Result<Unit> = synchronized(lock) {
        val current = session
        if (current == null) {
            Result.failure(IllegalStateException("连接尚未开启。"))
        } else {
            try {
                current.resetConnection(nowMs())
                lastAuditedClientId = null
                auditStore.record("connection_reset", "client_revoked")
                Result.success(Unit)
            } catch (error: Exception) {
                Result.failure(error)
            } finally {
                refreshDerivedLocked()
                publishStateLocked()
            }
        }
    }

    fun stopConnection(reason: String = "user") {
        val oldManager: RemoteAccessManager?
        val oldServers: List<ApiServer>
        val oldSession: ConnectionSession?
        val hadConnection: Boolean
        synchronized(lock) {
            tickerJob?.cancel()
            tickerJob = null
            oldManager = remoteManager
            oldServers = servers
            oldSession = session
            hadConnection = oldSession != null || oldServers.isNotEmpty()
            remoteManager = null
            servers = emptyList()
            session = null
            endpointsState = null
            remoteStatus = RemoteChannelStatus()
            customDirectUrlActive = null
            lanUrls = emptyList()
            directUrls = emptyList()
            ticket = null
            lanError = null
            starting = false
            lastError = null
            lastAuditedClientId = null
            oldSession?.closeConnection()
            publishStateLocked()
        }
        runCatching { oldManager?.stop() }
        oldServers.forEach { runCatching { it.stop() } }
        runCatching {
            appContext.stopService(Intent(appContext, HostConnectionService::class.java))
        }
        runCatching { runtimeManager.shutdown("connection_closed") }
        if (hadConnection) {
            auditStore.record("connection_closed", reason.take(32))
        }
    }

    fun connectionPrompt(): String? = synchronized(lock) {
        val currentSession = session ?: return null
        val window = currentSession.windowSnapshot(nowMs()) ?: return null
        val remote = remoteStatus
        ConnectionPromptBuilder.buildShort(
            lanUrls = lanUrls,
            code = window.code,
            directUrls = directUrls,
            relayActive = remote.relayRequested || remote.relayConnected,
        )
    }

    fun connectionCode(): String? = synchronized(lock) {
        session?.windowSnapshot(nowMs())?.code
    }

    fun recentAuditEvents(limit: Int = 50) = auditStore.recent(limit)

    private fun startTickerLocked() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(500)
                var idleClosed = false
                var stillActive = true
                synchronized(lock) {
                    val current = session
                    if (current == null) {
                        stillActive = false
                    } else {
                        val settings = settingsStore.load()
                        if (settings.idleCloseEnabled &&
                            current.closeIfIdle(nowMs(), settings.idleCloseMinutes * 60_000L)
                        ) {
                            idleClosed = true
                        } else {
                            refreshDerivedLocked()
                            publishStateLocked()
                        }
                    }
                }
                if (idleClosed) {
                    stopConnection("idle_timeout")
                    break
                }
                if (!stillActive) break
            }
        }
    }

    private fun publishState() = synchronized(lock) {
        publishStateLocked()
    }

    private fun publishStateLocked() {
        val currentSession = session
        val window = currentSession?.windowSnapshot(nowMs())
        val client = currentSession?.clientSnapshot()
        if (client != null && client.clientId != lastAuditedClientId) {
            lastAuditedClientId = client.clientId
            auditStore.record("client_connected", client.name.take(64))
        }
        _state.value = HostConnectionSnapshot(
            active = currentSession != null && servers.isNotEmpty(),
            starting = starting,
            window = window,
            client = client,
            lanUrls = lanUrls,
            directUrls = directUrls,
            ticket = ticket,
            port = boundPort,
            mode = boundMode,
            remote = remoteStatus,
            lanError = lanError,
            error = lastError,
        )
    }

    private fun nowMs(): Long = System.currentTimeMillis()
}
