package com.aiplayground.host.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aiplayground.host.BuildConfig
import com.aiplayground.host.api.DefaultContentProvider
import com.aiplayground.host.prompts.PromptDocument
import com.aiplayground.host.prompts.PromptLibraryStore
import com.aiplayground.host.runtime.HostConnectionSnapshot
import com.aiplayground.host.runtime.HostRuntime
import com.aiplayground.host.core.ConnectionPromptBuilder
import com.aiplayground.host.remote.RelayTicketParser
import com.aiplayground.host.remote.RemoteChannelStatus
import com.aiplayground.host.session.DirectTicket
import com.aiplayground.host.session.WindowSnapshot
import com.aiplayground.host.settings.ConnectionMode
import com.aiplayground.host.settings.HostSettings
import com.aiplayground.host.settings.TunnelProviderChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ConnectionScreen(
    runtime: HostRuntime,
    state: HostConnectionSnapshot,
    onBack: () -> Unit,
    onOpenPromptLibrary: () -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(runtime.currentSettings()) }
    LaunchedEffect(state.active) {
        settings = runtime.currentSettings()
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                context,
                "未授予通知权限：连接仍会运行，但可能看不到状态通知。",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    fun beginConnection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        scope.launch {
            withContext(Dispatchers.IO) { runtime.startConnection() }
        }
    }

    fun closeConnection() {
        scope.launch {
            withContext(Dispatchers.IO) { runtime.stopConnection("user") }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("connection_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Spacer(modifier = Modifier.width(8.dp))
            Text("连接", style = MaterialTheme.typography.titleLarge)
        }

        if (!state.active && !state.starting) {
            ClosedContent(
                state = state,
                settings = settings,
                onSaveSettings = { updated ->
                    runtime.updateSettings(updated).onSuccess {
                        settings = runtime.currentSettings()
                    }
                },
                onStart = ::beginConnection,
                onOpenPromptLibrary = onOpenPromptLibrary,
                promptLibrary = runtime.promptLibrary,
            )
            return@Column
        }

        val client = state.client
        val window = state.window
        when {
            client != null -> ConnectedContent(
                clientName = client.name,
                lastActivityMs = client.lastActivityMs,
                onReset = {
                    runtime.resetConnection().onFailure {
                        Toast.makeText(context, it.message ?: "重置失败", Toast.LENGTH_SHORT).show()
                    }
                },
            )
            window != null -> WaitingContent(
                window = window,
                lanUrls = state.lanUrls,
                directUrls = state.directUrls,
                remote = state.remote,
                lanError = state.lanError,
                ticket = state.ticket,
                promptText = ConnectionPromptBuilder.buildShort(
                    lanUrls = state.lanUrls,
                    code = window.code,
                    directUrls = state.directUrls,
                    relayActive = state.remote.relayRequested || state.remote.relayConnected,
                ),
                onRegenerate = {
                    runtime.regenerateWindow().onFailure {
                        Toast.makeText(context, it.message ?: "重新生成失败", Toast.LENGTH_SHORT).show()
                    }
                },
                onCloseWindow = { runtime.closeHandshakeWindow() },
                onCopyPrompt = {
                    val prompt = runtime.connectionPrompt()
                    if (prompt != null) {
                        copyToClipboard(context, prompt, "已复制给 Agent 的提示词")
                    } else {
                        Toast.makeText(context, "当前没有可复制的有效口令（验证码可能已过期）", Toast.LENGTH_SHORT).show()
                    }
                },
                onCopyAddress = { text ->
                    copyToClipboard(context, text, "地址已复制")
                },
                onCopyTicket = { ticketText ->
                    copyToClipboard(context, ticketText, "直接票据已复制")
                },
            )
            else -> ExpiredContent(
                onRegenerate = {
                    runtime.regenerateWindow().onFailure {
                        Toast.makeText(context, it.message ?: "重新生成失败", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }

        if (state.starting) {
            Text("正在启动本地连接服务…", style = MaterialTheme.typography.bodyMedium)
        }
        state.error?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        Button(
            onClick = ::closeConnection,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("close_connection"),
        ) {
            Text("关闭连接", fontWeight = FontWeight.Bold)
        }
        Text(
            "远程访问默认关闭；开启后只提供免费公网隧道或 Agent 托管中转（不引导注册/付费）。关闭连接或退出应用后，旧长 key 立即失效。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun ClosedContent(
    state: HostConnectionSnapshot,
    settings: HostSettings,
    onSaveSettings: (HostSettings) -> Result<Unit>,
    onStart: () -> Unit,
    onOpenPromptLibrary: () -> Unit,
    promptLibrary: PromptLibraryStore,
) {
    val context = LocalContext.current
    var relayDraft by remember { mutableStateOf(settings.relayTicket) }
    var relayBaseDraft by remember { mutableStateOf(settings.relayBaseOverride) }
    var customDraft by remember { mutableStateOf(settings.customDirectUrl) }
    var autoPromptDraft by remember { mutableStateOf(settings.autoPromptText) }
    var showPromptPicker by remember { mutableStateOf(false) }
    var promptDocs by remember { mutableStateOf<List<PromptDocument>>(emptyList()) }
    LaunchedEffect(settings.relayTicket) {
        if (settings.relayTicket != relayDraft &&
            (relayDraft.isBlank() || runCatching { RelayTicketParser.parse(relayDraft, BuildConfig.DEBUG) }.isSuccess)
        ) {
            relayDraft = settings.relayTicket
        }
    }
    LaunchedEffect(settings.customDirectUrl) {
        if (settings.customDirectUrl != customDraft &&
            (customDraft.isBlank() || DirectTicket.isValidDirectUrl(customDraft.trim()))
        ) {
            customDraft = settings.customDirectUrl
        }
    }
    LaunchedEffect(settings.relayBaseOverride) {
        if (settings.relayBaseOverride != relayBaseDraft &&
            (relayBaseDraft.isBlank() || runCatching {
                RelayTicketParser.normalizeRelayBase(relayBaseDraft.trim(), BuildConfig.DEBUG)
            }.isSuccess)
        ) {
            relayBaseDraft = settings.relayBaseOverride
        }
    }
    LaunchedEffect(settings.autoPromptText) {
        if (settings.autoPromptText != autoPromptDraft) autoPromptDraft = settings.autoPromptText
    }
    val relayDraftError = if (settings.remoteAccessEnabled && relayDraft.isNotBlank()) {
        val parsed = runCatching { RelayTicketParser.parse(relayDraft.trim(), BuildConfig.DEBUG) }
        if (parsed.isSuccess) null else parsed.exceptionOrNull()?.message ?: "中转票据无效。"
    } else null
    val relayBaseError = if (settings.remoteAccessEnabled && relayBaseDraft.isNotBlank() &&
        runCatching { RelayTicketParser.normalizeRelayBase(relayBaseDraft.trim(), BuildConfig.DEBUG) }.isFailure
    ) {
        "只接受 HTTPS 443 中转地址（可带部署路径和固定网关查询参数，如 ?sharecode=…；不含 # 片段或用户凭据）。"
    } else null
    val customDraftError = if (settings.remoteAccessEnabled && customDraft.isNotBlank() &&
        !DirectTicket.isValidDirectUrl(customDraft.trim())
    ) {
        "只接受 HTTPS 443 地址（可带路径，不含查询或片段）。"
    } else null
    val autoPromptError = if (settings.autoPromptEnabled && autoPromptDraft.isBlank()) {
        "已开启握手后自动提供提示词，请填写内容或从提示词库选择；也可以关闭此开关。"
    } else null
    val savedRelayTicket = if (settings.relayTicket.isNotBlank()) {
        runCatching { RelayTicketParser.parse(settings.relayTicket.trim(), BuildConfig.DEBUG) }.getOrNull()
    } else null
    val savedRelayValid = savedRelayTicket != null
    val effectiveRelayTicket = if (savedRelayTicket != null && relayBaseError == null) {
        val base = relayBaseDraft.trim()
        if (base.isEmpty()) savedRelayTicket else runCatching {
            RelayTicketParser.withBaseOverride(savedRelayTicket, base, BuildConfig.DEBUG)
        }.getOrNull()
    } else null
    val relayRequired = settings.remoteAccessEnabled && settings.connectionMode == ConnectionMode.RELAY_ONLY
    val relayReady = !relayRequired ||
        (savedRelayValid && relayDraft.isNotBlank() && relayDraft.trim() == settings.relayTicket.trim())
    val canStart = !state.starting && relayDraftError == null && relayBaseError == null &&
        customDraftError == null && autoPromptError == null && relayReady

    fun save(updated: HostSettings) {
        onSaveSettings(updated).onFailure {
            Toast.makeText(context, it.message ?: "无法保存连接设置", Toast.LENGTH_SHORT).show()
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("连接方式与远程访问", style = MaterialTheme.typography.titleMedium)
            Text(
                "手机和 Agent 在同一个 Wi-Fi/局域网时选本地即可；Agent 在云端或不同网络时，可开启远程访问，用免费公网隧道或 Agent 托管中转连接。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "如果电脑上的 Agent 界面询问是否允许网络连接，请点“允许”——它需要联网才能访问手机地址。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text("连接方式", style = MaterialTheme.typography.labelLarge)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectionMode.entries.chunked(2).forEach { rowModes ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        rowModes.forEach { mode ->
                            val selected = settings.connectionMode == mode
                            val enabled = mode == ConnectionMode.AUTO || mode == ConnectionMode.LOCAL_ONLY ||
                                settings.remoteAccessEnabled
                            if (selected) {
                                Button(
                                    onClick = {},
                                    enabled = enabled,
                                    modifier = Modifier.weight(1f).testTag("mode_${mode.name}"),
                                ) { Text(mode.label) }
                            } else {
                                OutlinedButton(
                                    onClick = { save(settings.copy(connectionMode = mode)) },
                                    enabled = enabled,
                                    modifier = Modifier.weight(1f).testTag("mode_${mode.name}"),
                                ) { Text(mode.label) }
                            }
                        }
                        if (rowModes.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
            Text(
                if (!settings.remoteAccessEnabled) {
                    "远程访问已关闭：自动模式只使用本地（WLAN）。开启后可选择自动（本地 > 中转 > 公网隧道）、仅中转或仅公网隧道。"
                } else {
                    "自动模式会同时尝试本地（有 WLAN 时）、已配置的中转和免费公网隧道；Agent 按本地 > 中转 > 公网隧道顺序尝试。手动“仅中转/仅公网隧道”不启动本地监听。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("远程访问（默认关闭）", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "开启后才启动公网隧道或中转。远程传输会经过第三方/Agent 托管环境，服务商或中转宿主可能看到 API 流量；不要把公开地址发给陌生人。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = settings.remoteAccessEnabled,
                    onCheckedChange = { checked ->
                        val nextMode = if (!checked && settings.connectionMode.isRemoteOnly) {
                            ConnectionMode.AUTO
                        } else {
                            settings.connectionMode
                        }
                        save(settings.copy(remoteAccessEnabled = checked, connectionMode = nextMode))
                    },
                    modifier = Modifier.testTag("remote_access_switch"),
                )
            }
            // Primary action stays at the bottom of the connection/remote card
            // so the user does not have to scroll past all optional remote details.
            Button(
                onClick = onStart,
                enabled = canStart,
                modifier = Modifier.fillMaxWidth().testTag("start_connection"),
            ) {
                Text(if (state.starting) "正在启动…" else "开始连接")
            }
            if (settings.remoteAccessEnabled && settings.connectionMode == ConnectionMode.RELAY_ONLY && !relayReady) {
                Text(
                    "仅中转模式需要有效的 PGR1. 中转票据；请先在上方粘贴。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("握手后自动提供的提示词（可选）", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Agent 握手成功后自动把提示词交给它", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "开启后，握手成功响应会包含 handshakePrompt；Agent 会直接按这条提示词创建应用，并按你的要求自行整理 creationPrompt。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = settings.autoPromptEnabled,
                    onCheckedChange = { checked ->
                        save(settings.copy(autoPromptEnabled = checked))
                    },
                    modifier = Modifier.testTag("auto_prompt_switch"),
                )
            }
            if (settings.autoPromptEnabled) {
                OutlinedTextField(
                    value = autoPromptDraft,
                    onValueChange = { text ->
                        val next = text.replace("\r\n", "\n").replace('\r', '\n')
                            .take(HostSettings.MAX_AUTO_PROMPT_LENGTH)
                        autoPromptDraft = next
                        save(settings.copy(autoPromptText = next))
                    },
                    label = { Text("要自动提供的提示词") },
                    placeholder = { Text("例如：创建一个应用，内容是鹈鹕骑自行车。") },
                    supportingText = {
                        Text(
                            autoPromptError
                                ?: "${autoPromptDraft.length} / ${HostSettings.MAX_AUTO_PROMPT_LENGTH} 字符 · 也可以从提示词库选择",
                        )
                    },
                    isError = autoPromptError != null,
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth().testTag("auto_prompt_field"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            promptDocs = promptLibrary.list()
                            showPromptPicker = true
                        },
                        modifier = Modifier.weight(1f).testTag("auto_prompt_pick"),
                    ) { Text("从提示词库选择") }
                    OutlinedButton(
                        onClick = onOpenPromptLibrary,
                        modifier = Modifier.weight(1f).testTag("auto_prompt_manage_library"),
                    ) { Text("管理提示词库") }
                }
            }
            if (autoPromptError != null) {
                Text(
                    autoPromptError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    if (settings.remoteAccessEnabled) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("免费公网隧道（App 内置）", style = MaterialTheme.typography.titleMedium)
                Text(
                    "由 App 内置 SSH 客户端连接免费第三方隧道服务，只使用免费额度，不需要注册或付费；服务商可能随时调整免费时长/流量，公网 URL 每次连接可能变化，断线后需重新复制连接口令。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Text("隧道服务商", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TunnelProviderChoice.entries.forEach { choice ->
                        val selected = settings.tunnelProvider == choice
                        if (selected) {
                            Button(
                                onClick = {},
                                modifier = Modifier.weight(1f).testTag("tunnel_provider_${choice.id}"),
                            ) { Text(choice.label) }
                        } else {
                            OutlinedButton(
                                onClick = { save(settings.copy(tunnelProvider = choice)) },
                                modifier = Modifier.weight(1f).testTag("tunnel_provider_${choice.id}"),
                            ) { Text(choice.label) }
                        }
                    }
                }
                OutlinedTextField(
                    value = customDraft,
                    onValueChange = { text ->
                        val trimmed = text.trim().take(HostSettings.MAX_CUSTOM_DIRECT_URL_LENGTH)
                        customDraft = trimmed
                        if (trimmed.isEmpty()) {
                            save(settings.copy(customDirectUrl = ""))
                        } else if (DirectTicket.isValidDirectUrl(trimmed)) {
                            save(settings.copy(customDirectUrl = trimmed))
                        }
                    },
                    label = { Text("自定义公网 HTTPS 443 入口（可选，高级）") },
                    placeholder = { Text("https://…") },
                    isError = customDraftError != null,
                    singleLine = true,
                    supportingText = {
                        Text(
                            customDraftError
                                ?: "用自己的反向代理/组网入口时填写；只接受 HTTPS 443，不需要填本地地址。",
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("custom_direct_url_field"),
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Agent 托管中转", style = MaterialTheme.typography.titleMedium)
                Text(
                    "由你选择的一个 Agent 在它可访问的环境里临时部署 Node.js 中转（需要能运行 Node 并提供公网 HTTPS/WSS 443）；并非所有 Agent 都有这种环境。收到提示词的Agent应会先自检，若做不到则应直接说明缺少什么并停止",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Text("按“由谁继续制作应用”选择使用方式：", style = MaterialTheme.typography.labelLarge)
                RelayUsageCase(
                    title = "同一个 Agent：部署中转 + 制作应用",
                    steps = listOf(
                        "1. 把下方复制的部署提示词发给这个 Agent；它若没有 Node/公网环境，应直接说明无法部署。",
                        "2. 部署成功后，把它返回的 PGR1. 中转票据贴到下面，再开始连接。",
                        "3. 把手机连接页的 6 位验证码告诉它；它用自己部署得到的接入信息握手，并继续帮你制作应用。",
                    ),
                    example = "案例：编程 Agent 既能运行 Node 部署中转，也继续帮你写应用——只找它一个，无需把 agentKey 再转交另一个 Agent。",
                    tag = "relay_case_same_agent",
                )
                RelayUsageCase(
                    title = "不同 Agent：一个部署中转，另一个制作应用",
                    steps = listOf(
                        "1. 把部署提示词发给能公网部署的宿主 Agent；部署后把 PGR1. 票据贴到下面。",
                        "2. 把宿主给出的接入信息（relayUrl、X-PG-Relay-Key、带查询参数的 Bootstrap 地址）私发给另一个编程 Agent。",
                        "3. 把手机连接页的 6 位验证码告诉这个使用方 Agent，由它握手并制作应用。不要把 PGR1. 票据发给使用方，也不要把 X-PG-Relay-Key 贴进手机。",
                    ),
                    example = "案例：云端宿主 Agent 只负责部署中转，编程 Agent 只拿接入信息制作应用；只有这种分工能验证宿主/使用方分离。",
                    tag = "relay_case_different_agents",
                )
                OutlinedButton(
                    onClick = {
                        val prompt = DefaultContentProvider.relayDeployPromptMarkdown()
                        if (prompt.isBlank()) {
                            Toast.makeText(context, "部署提示词不可用", Toast.LENGTH_SHORT).show()
                        } else {
                            copyToClipboard(context, prompt, "已复制中转部署提示词")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("copy_relay_deploy_prompt"),
                ) { Text("复制中转部署提示词") }
                Text(
                    "复制按钮只包含给部署 Agent 的任务说明，不夹带给用户的教程或“复制以下全部内容”等文字。宿主部署后会给出供手机使用的 PGR1. 票据和给使用方的接入信息；若已握手请求在标准 Authorization 被网关剥离时返回 401，使用方经中转调用应同时带 Authorization 与 X-PG-Authorization（同一长 key，参考中转 1.0.4 支持）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                OutlinedTextField(
                    value = relayDraft,
                    onValueChange = { text ->
                        val trimmed = text.trim().take(HostSettings.MAX_RELAY_TICKET_LENGTH)
                        relayDraft = trimmed
                        if (trimmed.isEmpty()) {
                            save(settings.copy(relayTicket = ""))
                        } else if (runCatching { RelayTicketParser.parse(trimmed, BuildConfig.DEBUG) }.isSuccess) {
                            save(settings.copy(relayTicket = trimmed))
                        }
                    },
                    label = { Text("中转票据（PGR1.）") },
                    placeholder = { Text("PGR1.…") },
                    isError = relayDraftError != null,
                    singleLine = true,
                    supportingText = {
                        Text(
                            relayDraftError
                                ?: "粘贴宿主返回的票据；只保存在应用私有设置中，不写入日志。仅中转模式必须提供有效票据。",
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("relay_ticket_field"),
                )
                OutlinedTextField(
                    value = relayBaseDraft,
                    onValueChange = { text ->
                        val trimmed = text.trim().take(HostSettings.MAX_RELAY_BASE_OVERRIDE_LENGTH)
                        relayBaseDraft = trimmed
                        if (trimmed.isEmpty()) {
                            save(settings.copy(relayBaseOverride = ""))
                        } else if (runCatching {
                                RelayTicketParser.normalizeRelayBase(trimmed, BuildConfig.DEBUG)
                            }.isSuccess
                        ) {
                            save(settings.copy(relayBaseOverride = trimmed))
                        }
                    },
                    label = { Text("中转地址（可选覆盖，通常无需填写）") },
                    placeholder = { Text("https://…") },
                    isError = relayBaseError != null,
                    singleLine = true,
                    supportingText = {
                        Text(
                            relayBaseError
                                ?: "PGR1 票据已包含中转地址，无需另填。若地址不完整或报 HTTP 403/404，可填写宿主给出的完整基地址（HTTPS 443，可带部署路径和平台要求的固定网关查询参数，如 ?sharecode=…）。网关查询参数会随中转请求保留，并在转发给手机 API 前剥离。",
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("relay_base_field"),
                )
                Text(
                    effectiveRelayTicket?.relayUrl?.let { "当前中转地址：$it" } ?: "当前中转地址：上传/粘贴有效 PGR1 票据后自动显示",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.fillMaxWidth().testTag("relay_address_preview"),
                )
            }
        }
    }

    if (showPromptPicker) {
        AlertDialog(
            onDismissRequest = { showPromptPicker = false },
            title = { Text("从提示词库选择") },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (promptDocs.isEmpty()) {
                        Text("提示词库为空。请先到“提示词库”新建提示词。")
                    } else {
                        promptDocs.forEach { doc ->
                            OutlinedButton(
                                onClick = {
                                    val content = doc.content.take(HostSettings.MAX_AUTO_PROMPT_LENGTH)
                                    autoPromptDraft = content
                                    save(settings.copy(autoPromptEnabled = true, autoPromptText = content))
                                    showPromptPicker = false
                                },
                                modifier = Modifier.fillMaxWidth().testTag("prompt_pick_${doc.id}"),
                            ) {
                                Column(horizontalAlignment = Alignment.Start) {
                                    Text(doc.title, style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        doc.content.lineSequence().firstOrNull().orEmpty().ifBlank { "（空提示词）" },
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPromptPicker = false }) { Text("关闭") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showPromptPicker = false
                        onOpenPromptLibrary()
                    },
                    modifier = Modifier.testTag("prompt_picker_open_library"),
                ) { Text("打开提示词库") }
            },
        )
    }

}

@Composable
private fun WaitingContent(
    window: WindowSnapshot,
    lanUrls: List<String>,
    directUrls: List<String>,
    remote: RemoteChannelStatus,
    lanError: String?,
    ticket: String?,
    promptText: String,
    onRegenerate: () -> Unit,
    onCloseWindow: () -> Unit,
    onCopyPrompt: () -> Unit,
    onCopyAddress: (String) -> Unit,
    onCopyTicket: (String) -> Unit,
) {
    var nowMs by remember(window.expiresAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    var showAdvanced by remember { mutableStateOf(false) }
    LaunchedEffect(window.expiresAtMs) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(500)
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("等待 Agent 连接", style = MaterialTheme.typography.titleMedium)
            Text("把下面这句话发给 Agent（复制或照读都可以）：", style = MaterialTheme.typography.bodyMedium)
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth().testTag("agent_prompt_box"),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        promptText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("agent_prompt_text"),
                    )
                    Button(
                        onClick = onCopyPrompt,
                        modifier = Modifier.fillMaxWidth().testTag("copy_prompt"),
                    ) { Text("复制这段话发给 Agent") }
                }
            }
            Text(
                "验证码：${formatCode(window.code)}",
                fontSize = MaterialTheme.typography.headlineMedium.fontSize,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .testTag("connection_code")
                    .semantics { contentDescription = "handshake-code" },
            )
            Text(
                "验证码 10 分钟内有效 · 窗口剩余 ${formatWindowRemaining(window.expiresAtMs, nowMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("window_remaining"),
            )
            Text(
                "Agent 打开这个地址后会看到握手说明并自动连接；不需要你解释地址或端口，也不需要安装插件或搜索网页。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("allow_network_reminder"),
            ) {
                Text(
                    "如果电脑上的 Agent询问是否允许网络连接，请点“允许”。它需要联网才能连接你刚发给它的手机地址，这不是让陌生网站访问你的手机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(10.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onRegenerate, modifier = Modifier.weight(1f)) {
                    Text("重新生成验证码")
                }
                OutlinedButton(onClick = onCloseWindow, modifier = Modifier.weight(1f)) {
                    Text("关闭验证码")
                }
            }
            TextButton(
                onClick = { showAdvanced = !showAdvanced },
                modifier = Modifier.testTag("toggle_advanced_connection"),
            ) { Text(if (showAdvanced) "收起高级信息" else "高级连接信息（一般不需要）") }
        }
    }

    ConnectionRouteCard(
        lanUrls = lanUrls,
        directUrls = directUrls,
        remote = remote,
        lanError = lanError,
    )

    if (showAdvanced && (lanUrls.isNotEmpty() || directUrls.isNotEmpty())) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (lanUrls.isNotEmpty()) {
                    Text("本地（WLAN）地址", style = MaterialTheme.typography.titleSmall)
                    lanUrls.forEach { url ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onCopyAddress(url) }) { Text("复制") }
                        }
                    }
                    Text(
                        "手机和 Agent 运行环境连接同一个 Wi-Fi/局域网时可用；请只在家庭或可信 Wi-Fi 下使用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                if (directUrls.isNotEmpty()) {
                    Text("公网 HTTPS 入口", style = MaterialTheme.typography.titleSmall)
                    directUrls.forEach { url ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onCopyAddress(url) }) { Text("复制") }
                        }
                    }
                    Text(
                        "公网入口只使用 HTTPS 443；地址变化后旧地址会失效，请重新复制口令。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                if (ticket != null) {
                    Text("直接连接票据（PGT1.）", style = MaterialTheme.typography.titleSmall)
                    Text(
                        ticket,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { onCopyTicket(ticket) }) { Text("复制直接票据") }
                } else {
                    Text(
                        "当前没有直接入口票据（例如仅中转模式）；请使用中转接入信息和验证码。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionRouteCard(
    lanUrls: List<String>,
    directUrls: List<String>,
    remote: RemoteChannelStatus,
    lanError: String?,
) {
    val hasRelayInfo = remote.relayRequested || remote.relayStatus != null
    val hasTunnelInfo = remote.tunnelRequested || remote.tunnelStatus != null
    if (lanUrls.isEmpty() && directUrls.isEmpty() && !hasRelayInfo && !hasTunnelInfo && lanError == null) return
    Card(modifier = Modifier.fillMaxWidth().testTag("connection_route_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("通道状态", style = MaterialTheme.typography.titleSmall)
            if (lanUrls.isNotEmpty()) {
                Text(
                    "本地（WLAN）：已启动 ${lanUrls.first()}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("channel_lan_status"),
                )
            } else if (lanError != null) {
                Text(
                    lanError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("channel_lan_error"),
                )
            }
            if (hasTunnelInfo) {
                Text(
                    "公网隧道（${remote.tunnelProviderLabel ?: "免费服务"}）：${remote.tunnelStatus ?: "…"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (remote.tunnelFailed && !remote.tunnelConnected) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.testTag("tunnel_status_text"),
                )
                remote.tunnelUrl?.let { url ->
                    Text(
                        url,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.testTag("tunnel_public_url"),
                    )
                }
                if (remote.tunnelRequested && !remote.tunnelConnected) {
                    Text(
                        "公网地址就绪后会自动显示；请稍候，状态会在断线重连时更新。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            if (hasRelayInfo) {
                Text(
                    "中转${remote.relayHost?.let { "（$it）" }.orEmpty()}：${remote.relayStatus ?: "…"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (remote.relayFailed && !remote.relayConnected) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.testTag("relay_status_text"),
                )
                if (remote.relayConnected) {
                    Text(
                        "中转已连接（${remote.relayTransport ?: "unknown"}）；把当前验证码告诉使用方 Agent。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("relay_connected_hint"),
                    )
                } else if (remote.relayRequested && remote.relayFailed) {
                    Text(
                        "中转还未连通。如果上方提示 HTTP 403/404 或“网页响应”：通常是宿主返回的公网地址不完整、缺少平台要求的固定网关查询参数（如 ?sharecode=…）或被平台网关拦截（并非手机一直重试就能恢复）。请核对/填写连接页的“中转地址（可选覆盖）”（保留路径与固定查询参数），或让宿主按最新部署提示词重新部署并把新的 PGR1 票据重新粘贴到这里。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("relay_failure_hint"),
                    )
                } else if (remote.relayRequested) {
                    Text(
                        "手机正在主动连接中转；连上后使用方 Agent 才能经中转访问。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                if (remote.relayRequested) {
                    Text(
                        "使用方 Agent 需要中转基地址和 X-PG-Relay-Key（由宿主 Agent 提供）；若使用方与宿主不同，请把中转接入信息和当前验证码都交给它。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            if (lanUrls.isEmpty() && directUrls.isEmpty() && !remote.tunnelConnected && !remote.relayConnected) {
                Text(
                    if (remote.tunnelRequested || remote.relayRequested) {
                        "正在建立远程通道；地址/状态就绪后再把口令复制给 Agent。"
                    } else {
                        "当前没有可用入口；请检查连接方式。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.testTag("channel_pending"),
                )
            }
            if (remote.tunnelFailed && remote.relayFailed && lanUrls.isEmpty() && directUrls.isEmpty()) {
                Text(
                    "所选远程通道暂时都连接失败，正在自动重试；可关闭连接后检查网络或更换配置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private val connectionUsageExamples = listOf(
    "新建一个 app，内容为鹈鹕骑自行车",
    "编辑现有的「鹈鹕骑自行车」app，加入气候变化",
    "删除「鹈鹕骑自行车」app",
)

@Composable
private fun ConnectedContent(
    clientName: String,
    lastActivityMs: Long,
    onReset: () -> Unit,
) {
    val context = LocalContext.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("已连接 Agent", style = MaterialTheme.typography.titleMedium)
            Text(clientName, style = MaterialTheme.typography.headlineSmall)
            Text(
                "最近活动：${formatClock(lastActivityMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Text(
                "同一时刻只允许一个客户端。长 key 仅对本次连接有效；关闭 App、关闭连接或重置连接后立即失效。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onReset,
                modifier = Modifier.fillMaxWidth().testTag("reset_connection"),
            ) { Text("重置连接") }
            Text(
                "重置会立即撤销旧长 key，并生成新的握手验证码，供更换 Agent 时使用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("接下来可以这样对 Agent 说", style = MaterialTheme.typography.titleMedium)
            Text(
                "示例（「鹈鹕骑自行车」是示例应用名）；点“复制”后直接发给 Agent，也可以改成你想做的内容。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            connectionUsageExamples.forEachIndexed { index, example ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            example,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp)
                                .testTag("connected_usage_$index"),
                        )
                        TextButton(
                            onClick = { copyToClipboard(context, example, "示例已复制") },
                            modifier = Modifier.testTag("copy_usage_$index"),
                        ) { Text("复制") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpiredContent(onRegenerate: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("验证码已失效", style = MaterialTheme.typography.titleMedium)
            Text(
                "握手窗口已超时、验证码错误次数过多或已手动关闭。请重新生成验证码，再把连接页出现的那句话发给 Agent。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onRegenerate,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("重新生成验证码") }
        }
    }
}

private fun formatCode(code: String): String =
    if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code

@Composable
private fun RelayUsageCase(
    title: String,
    steps: List<String>,
    example: String,
    tag: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            steps.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text(
                example,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
