package com.aiplayground.host.ui

import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.webkit.WebViewCompat
import com.aiplayground.host.BuildConfig
import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.runtime.HostConnectionSnapshot
import com.aiplayground.host.runtime.HostRuntime
import com.aiplayground.host.settings.ConnectionMode
import com.aiplayground.host.settings.AgentScopeSettings
import com.aiplayground.host.settings.HostSettings
import com.aiplayground.host.workspace.AppSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private enum class SettingsDialogField { DEVICE_NAME, PORT, IDLE_MINUTES }

private enum class SettingsTab(val label: String, val tag: String) {
    GENERAL("通用", "settings_tab_general"),
    AGENT_SCOPE("Agent 操作范围", "settings_tab_agent_scope"),
}

@Composable
fun SettingsScreen(
    runtime: HostRuntime,
    state: HostConnectionSnapshot,
    onBack: () -> Unit,
    onOpenTrash: () -> Unit = {},
    onOpenPromptLibrary: () -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
) {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(runtime.currentSettings()) }
    var dialogField by remember { mutableStateOf<SettingsDialogField?>(null) }
    var dialogInput by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(SettingsTab.GENERAL) }
    var scope by remember { mutableStateOf(runtime.agentScope.current()) }
    var scopeApps by remember { mutableStateOf<List<AppSummary>>(emptyList()) }
    val editable = !state.active && !state.starting

    fun updateScope(transform: (AgentScopeSettings) -> AgentScopeSettings) {
        scope = runtime.agentScope.update(transform)
    }
    fun setViewAll(checked: Boolean) {
        updateScope { current ->
            current.copy(
                viewAllApps = checked,
                allowedAppIds = if (checked) current.allowedAppIds else emptySet(),
            )
        }
    }
    fun setAllowModify(checked: Boolean) {
        updateScope { current ->
            current.copy(allowModifyExistingApps = checked, exemptEditableAppIds = emptySet())
        }
    }
    LaunchedEffect(selectedTab) {
        if (selectedTab == SettingsTab.AGENT_SCOPE) {
            while (true) {
                val loadedApps = withContext(Dispatchers.IO) {
                    runCatching { runtime.workspace.listApps() }.getOrDefault(emptyList())
                }
                scopeApps = loadedApps
                scope = runtime.agentScope.current()
                delay(2_000)
            }
        }
    }

    fun applySettings(candidate: HostSettings) {
        runtime.updateSettings(candidate)
            .onSuccess { settings = runtime.currentSettings() }
            .onFailure {
                Toast.makeText(context, it.message ?: "无法保存设置", Toast.LENGTH_SHORT).show()
                settings = runtime.currentSettings()
            }
    }

    fun applyFontScale(rawScale: Float) {
        val normalized = HostSettings.normalizeUiFontScale(rawScale)
        if (normalized == settings.uiFontScale) return
        val candidate = settings.copy(uiFontScale = normalized)
        settings = candidate
        runtime.updateSettings(candidate)
            .onSuccess { settings = runtime.currentSettings() }
            .onFailure {
                Toast.makeText(context, it.message ?: "无法保存字号设置", Toast.LENGTH_SHORT).show()
                settings = runtime.currentSettings()
            }
    }

    fun openDialog(field: SettingsDialogField, initial: String) {
        dialogField = field
        dialogInput = initial
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("settings_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Spacer(modifier = Modifier.width(8.dp))
            Text("设置", style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("settings_title"))
        }

        TabRow(selectedTabIndex = selectedTab.ordinal) {
            SettingsTab.entries.forEach { tab ->
                Tab(
                    selected = selectedTab == tab,
                    onClick = { selectedTab = tab },
                    text = { Text(tab.label) },
                    modifier = Modifier.testTag(tab.tag),
                )
            }
        }

        if (selectedTab == SettingsTab.GENERAL) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("连接与设备", style = MaterialTheme.typography.titleMedium)
    SettingRow(
        label = "设备名称",
        value = settings.deviceName,
        actionLabel = "修改",
        actionTag = "edit_device_name",
        enabled = editable,
        onAction = { openDialog(SettingsDialogField.DEVICE_NAME, settings.deviceName) },
    )
                SettingRow(
        label = "本地 API 端口",
        value = settings.port.toString(),
        actionLabel = "修改",
        actionTag = "edit_port",
        enabled = editable,
        onAction = { openDialog(SettingsDialogField.PORT, settings.port.toString()) },
    )
    Text("连接方式", style = MaterialTheme.typography.labelLarge)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ConnectionMode.entries.chunked(2).forEach { rowModes ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowModes.forEach { mode ->
                    val selected = settings.connectionMode == mode
                    val modePadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    val modeModifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_mode_${mode.name.lowercase()}")
                    if (selected) {
                        Button(
                            onClick = {},
                            enabled = editable,
                            modifier = modeModifier,
                            contentPadding = modePadding,
                        ) { Text(mode.label, maxLines = 1) }
                    } else {
                        OutlinedButton(
                            onClick = { applySettings(settings.copy(connectionMode = mode)) },
                            enabled = editable,
                            modifier = modeModifier,
                            contentPadding = modePadding,
                        ) { Text(mode.label, maxLines = 1) }
                    }
                }
                if (rowModes.size < 2) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
                Text(
                    if (editable) "设备名称、端口和连接方式只在连接关闭时可修改。"
                    else "连接开启中：设备名称、端口和连接方式已锁定；关闭连接后可修改。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("屏幕与自动关闭", style = MaterialTheme.typography.titleMedium)
                SwitchRow(
                    label = "空闲自动关闭连接",
                    checked = settings.idleCloseEnabled,
                    onCheckedChange = { applySettings(settings.copy(idleCloseEnabled = it)) },
                )
    SettingRow(
        label = "空闲阈值",
        value = "${settings.idleCloseMinutes} 分钟",
        actionLabel = "修改",
        actionTag = "edit_idle_minutes",
        enabled = settings.idleCloseEnabled,
        onAction = { openDialog(SettingsDialogField.IDLE_MINUTES, settings.idleCloseMinutes.toString()) },
    )
                Text(
                    "默认关闭；开启后阈值不低于 30 分钟。超过阈值没有 API 活动时会停止连接并撤销长 key。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                SwitchRow(
                    label = "AI 连接期间保持亮屏",
                    checked = settings.keepScreenOn,
                    onCheckedChange = { applySettings(settings.copy(keepScreenOn = it)) },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth().testTag("settings_font_card")) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("主界面字号", style = MaterialTheme.typography.titleMedium)
                Text(
                    "调整主 App 界面中的标题、正文、说明等文字大小；按钮文字保持不变，内部 Web 应用页面的字体也不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                SettingsSlider(
                    label = "字号大小",
                    valueText = uiFontScaleLabel(settings.uiFontScale),
                    value = settings.uiFontScale,
                    range = HostSettings.MIN_UI_FONT_SCALE..HostSettings.MAX_UI_FONT_SCALE,
                    steps = 10,
                    onValueChange = { applyFontScale(it) },
                    onValueChangeFinished = {},
                    sliderTag = "settings_font_scale_slider",
                    valueTag = "settings_font_scale_value",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("较小", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    Spacer(modifier = Modifier.weight(1f))
                    Text("较大", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
                OutlinedButton(
                    onClick = { applyFontScale(HostSettings.DEFAULT_UI_FONT_SCALE) },
                    enabled = settings.uiFontScale != HostSettings.DEFAULT_UI_FONT_SCALE,
                    modifier = Modifier.testTag("settings_font_scale_reset"),
                ) { Text("恢复默认字号") }
                Text(
                    "默认 100% 已比旧版略大；可在 85%–140% 间按 5% 调整，修改立即生效并保存在本机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("前台等待与重试", style = MaterialTheme.typography.titleMedium)
                SettingsSlider(
                    label = "单次等待上限",
                    valueText = "${settings.foreground.foregroundWaitMs / 1000} 秒",
                    value = settings.foreground.foregroundWaitMs / 1000f,
                    range = 0f..30f,
                    steps = 29,
                    onValueChange = {
                        settings = settings.copy(
                            foreground = settings.foreground.copy(foregroundWaitMs = it.toInt() * 1000),
                        )
                    },
                    onValueChangeFinished = { applySettings(settings) },
                )
                SettingsSlider(
                    label = "建议重试间隔",
                    valueText = "${settings.foreground.foregroundRetryAfterMs / 1000} 秒",
                    value = settings.foreground.foregroundRetryAfterMs / 1000f,
                    range = 1f..30f,
                    steps = 28,
                    onValueChange = {
                        settings = settings.copy(
                            foreground = settings.foreground.copy(foregroundRetryAfterMs = it.toInt() * 1000),
                        )
                    },
                    onValueChangeFinished = { applySettings(settings) },
                )
                SettingsSlider(
                    label = "建议最大重试次数",
                    valueText = "${settings.foreground.foregroundMaxRetries} 次",
                    value = settings.foreground.foregroundMaxRetries.toFloat(),
                    range = 0f..10f,
                    steps = 9,
                    onValueChange = {
                        settings = settings.copy(
                            foreground = settings.foreground.copy(foregroundMaxRetries = it.toInt()),
                        )
                    },
                    onValueChangeFinished = { applySettings(settings) },
                )
                SwitchRow(
                    label = "等待前台时发送普通通知",
                    checked = settings.foreground.foregroundNotify,
                    onCheckedChange = {
                        applySettings(
                            settings.copy(foreground = settings.foreground.copy(foregroundNotify = it)),
                        )
                    },
                )
                Text(
                    "这些设置会被 /info、/agent-tools 与前台等待错误实时读取；Agent 只能把单次等待调低，不能超过上限。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("提示词库", style = MaterialTheme.typography.titleMedium)
                Text(
                    "管理常用应用提示词，支持新建、编辑、重命名、复制、删除，以及多选批量复制或删除；可在连接页选择“握手后自动提供提示词”。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                OutlinedButton(
                    onClick = onOpenPromptLibrary,
                    modifier = Modifier.testTag("open_prompt_library"),
                ) { Text("打开提示词库") }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("存储与回收站", style = MaterialTheme.typography.titleMedium)
                Text(
                    "删除的用户应用会在回收站保留 7 天，期间可恢复原应用 ID 与代码文件（不含 WebView 数据）；过期或手动清空后永久删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                OutlinedButton(
                    onClick = onOpenTrash,
                    modifier = Modifier.testTag("open_trash"),
                ) { Text("打开回收站") }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("关于", style = MaterialTheme.typography.titleMedium)
                InfoRow("应用版本", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                InfoRow("API 版本", ApiContract.API_VERSION)
                InfoRow("SDK / 手册", "${ApiContract.SDK_VERSION} / ${ApiContract.MANUAL_VERSION}")
                InfoRow("契约版本", ApiContract.CONTRACT_VERSION)
                InfoRow(
                    "WebView",
                    WebViewCompat.getCurrentWebViewPackage(context)?.versionName ?: "unavailable",
                )
                InfoRow("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                if (BuildConfig.DEBUG) {
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(context, ProbeHomeActivity::class.java))
                        },
                        modifier = Modifier.testTag("open_probe_home"),
                    ) { Text("Phase 0 探针（开发）") }
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        } else {
            AgentScopeSettingsPanel(
                scope = scope,
                apps = scopeApps,
                onViewAllChange = ::setViewAll,
                onAllowCreateChange = { checked -> updateScope { it.copy(allowCreateApps = checked) } },
                onAllowModifyChange = ::setAllowModify,
                onAllowRunChange = { checked -> updateScope { it.copy(allowRunApps = checked) } },
                onAppAllowedChange = { id, checked ->
                    updateScope { current ->
                        current.copy(
                            allowedAppIds = if (checked) current.allowedAppIds + id else current.allowedAppIds - id,
                        )
                    }
                },
                onSelectAll = {
                    updateScope { current -> current.copy(allowedAppIds = scopeApps.map { it.id }.toSet()) }
                },
                onClearAll = { updateScope { current -> current.copy(allowedAppIds = emptySet()) } },
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    dialogField?.let { field ->
        val title = when (field) {
            SettingsDialogField.DEVICE_NAME -> "修改设备名称"
            SettingsDialogField.PORT -> "修改本地 API 端口"
            SettingsDialogField.IDLE_MINUTES -> "修改空闲阈值（分钟）"
        }
        AlertDialog(
            onDismissRequest = { dialogField = null },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = dialogInput,
                    onValueChange = { dialogInput = it },
                    singleLine = true,
                    modifier = Modifier.testTag("settings_dialog_input"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (field) {
                            SettingsDialogField.DEVICE_NAME -> {
                                val cleaned = dialogInput.trim()
                                if (cleaned.isEmpty() || cleaned.length > HostSettings.MAX_DEVICE_NAME_LENGTH) {
                                    Toast.makeText(context, "设备名称长度需为 1–64 个字符", Toast.LENGTH_SHORT).show()
                                } else {
                                    applySettings(settings.copy(deviceName = cleaned))
                                    dialogField = null
                                }
                            }
                            SettingsDialogField.PORT -> {
                                val port = dialogInput.trim().toIntOrNull()
                                if (port == null || port !in HostSettings.MIN_PORT..HostSettings.MAX_PORT) {
                                    Toast.makeText(context, "端口需为 1024–65535 的整数", Toast.LENGTH_SHORT).show()
                                } else {
                                    applySettings(settings.copy(port = port))
                                    dialogField = null
                                }
                            }
                            SettingsDialogField.IDLE_MINUTES -> {
                                val minutes = dialogInput.trim().toIntOrNull()
                                if (minutes == null ||
                                    minutes !in HostSettings.MIN_IDLE_CLOSE_MINUTES..HostSettings.MAX_IDLE_CLOSE_MINUTES
                                ) {
                                    Toast.makeText(context, "空闲阈值需为 30–1440 分钟", Toast.LENGTH_SHORT).show()
                                } else {
                                    applySettings(settings.copy(idleCloseMinutes = minutes))
                                    dialogField = null
                                }
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { dialogField = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun AgentScopeSettingsPanel(
    scope: AgentScopeSettings,
    apps: List<AppSummary>,
    onViewAllChange: (Boolean) -> Unit,
    onAllowCreateChange: (Boolean) -> Unit,
    onAllowModifyChange: (Boolean) -> Unit,
    onAllowRunChange: (Boolean) -> Unit,
    onAppAllowedChange: (String, Boolean) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Agent 操作范围许可", style = MaterialTheme.typography.titleMedium)
            Text(
                "修改后立即生效，无需关闭连接。默认全部允许；限制后 Agent 的相应请求会收到 403 agent_scope_denied（不可见应用返回 404 app_not_found）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            SwitchRow(
                label = "允许 Agent 查看所有应用",
                checked = scope.viewAllApps,
                onCheckedChange = onViewAllChange,
                switchTag = "scope_view_all_switch",
            )
            Text(
                "关闭后，Agent 只能看到和操作下方勾选的指定应用；模板/演示资源仍可只读查看。Agent 新建的应用会自动加入勾选。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            if (!scope.viewAllApps) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onSelectAll,
                        modifier = Modifier.testTag("scope_select_all_apps"),
                    ) { Text("全选") }
                    OutlinedButton(
                        onClick = onClearAll,
                        modifier = Modifier.testTag("scope_clear_apps"),
                    ) { Text("清空") }
                }
                if (apps.isEmpty()) {
                    Text(
                        "当前还没有应用；Agent 新建应用后会自动加入可见列表。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                apps.forEach { app ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = app.id in scope.allowedAppIds,
                            onCheckedChange = { checked -> onAppAllowedChange(app.id, checked) },
                            modifier = Modifier.testTag("scope_app_${app.id}"),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                app.id,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                }
                Text(
                    "取消勾选后，Agent 对该应用的读取、写入、运行和删除请求都会返回 404 app_not_found；重新勾选即可恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            SwitchRow(
                label = "允许 Agent 创建新应用",
                checked = scope.allowCreateApps,
                onCheckedChange = onAllowCreateChange,
                switchTag = "scope_allow_create_switch",
            )
            SwitchRow(
                label = "允许 Agent 修改/删除已有应用",
                checked = scope.allowModifyExistingApps,
                onCheckedChange = onAllowModifyChange,
                switchTag = "scope_allow_modify_switch",
            )
            Text(
                "关闭后，当前所有应用对 Agent 变为只读（仍可查看、读取文件和运行），且不能删除。关闭后由 Agent 新建的应用仍可由 Agent 编辑，除非同时关闭“允许 Agent 创建新应用”。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            SwitchRow(
                label = "允许 Agent 运行和控制应用",
                checked = scope.allowRunApps,
                onCheckedChange = onAllowRunChange,
                switchTag = "scope_allow_run_switch",
            )
            Text(
                "关闭后，运行、重载、停止、执行脚本、性能采样和截图会返回 403 agent_scope_denied；读取文件与日志不受影响。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Text(
                "模板/演示资源是 Agent 专属只读资源：不会显示在用户启动器，不能被 Agent 修改或删除；本页开关不影响它们。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}

@Composable
private fun SettingRow(
    label: String,
    value: String,
    actionLabel: String,
    actionTag: String? = null,
    enabled: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
    OutlinedButton(
        onClick = onAction,
        enabled = enabled,
        modifier = Modifier
            .heightIn(min = 36.dp)
            .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier),
        shape = RoundedCornerShape(11.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        ),
        border = BorderStroke(
            1.dp,
            if (enabled) MaterialTheme.colorScheme.secondary.copy(alpha = 0.38f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Text(
            actionLabel,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTag: String? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (switchTag != null) Modifier.testTag(switchTag) else Modifier,
        )
    }
}

@Composable
private fun SettingsSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    sliderTag: String? = null,
    valueTag: String? = null,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
            onValueChangeFinished = onValueChangeFinished,
            modifier = if (sliderTag != null) Modifier.testTag(sliderTag) else Modifier,
        )
    }
}

private fun uiFontScaleLabel(scale: Float): String {
    val percent = (HostSettings.normalizeUiFontScale(scale) * 100).roundToInt()
    return if (percent == (HostSettings.DEFAULT_UI_FONT_SCALE * 100).roundToInt()) {
        "$percent%（默认）"
    } else {
        "$percent%"
    }
}
