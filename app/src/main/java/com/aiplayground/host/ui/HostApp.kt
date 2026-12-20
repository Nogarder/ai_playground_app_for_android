package com.aiplayground.host.ui

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.aiplayground.host.runtime.HostConnectionSnapshot
import com.aiplayground.host.runtime.HostRuntime
import com.aiplayground.host.runtime.CapabilityConsent
import com.aiplayground.host.prompts.PromptLibraryStore
import com.aiplayground.host.workspace.AppDetail
import com.aiplayground.host.workspace.AppArchive
import com.aiplayground.host.workspace.AppSummary
import com.aiplayground.host.workspace.AppUrlImporter
import com.aiplayground.host.workspace.ManifestValidator
import com.aiplayground.host.workspace.SnapshotInfo
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HostScreen { HOME, CONNECTION, SETTINGS, APP_INFO, TUTORIAL, TRASH, PROMPT_LIBRARY }

@Composable
fun HostApp(
    runtime: HostRuntime,
    incomingImportUri: Uri? = null,
    onIncomingImportHandled: () -> Unit = {},
) {
    val state by runtime.state.collectAsState()
    var screen by rememberSaveable { mutableStateOf(HostScreen.HOME) }
    var promptLibraryReturn by rememberSaveable { mutableStateOf(HostScreen.HOME) }
    var selectedAppId by rememberSaveable { mutableStateOf<String?>(null) }
    val homeScrollState = rememberScrollState()
    val connectionScrollState = rememberScrollState()
    val settingsScrollState = rememberScrollState()
    var filterCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var filterTag by rememberSaveable { mutableStateOf<String?>(null) }
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    var homeApps by remember { mutableStateOf<List<AppSummary>>(emptyList()) }
    var homeImportUri by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(incomingImportUri) {
        val incoming = incomingImportUri ?: return@LaunchedEffect
        onIncomingImportHandled()
        homeImportUri = incoming
        screen = HostScreen.HOME
    }
    BackHandler(enabled = screen != HostScreen.HOME) {
        if (screen == HostScreen.PROMPT_LIBRARY) {
            // PromptLibraryScreen owns its editor-level back handling; this is the
            // list-level fallback and returns to the page that opened the library.
            screen = promptLibraryReturn
        } else {
            screen = HostScreen.HOME
            selectedAppId = null
        }
    }
    Surface(
        modifier = Modifier.fillMaxSize().testTag("host_root"),
        color = MaterialTheme.colorScheme.background,
    ) {
        when (screen) {
            HostScreen.HOME -> HomeScreen(
                runtime = runtime,
                state = state,
                onOpenConnection = { screen = HostScreen.CONNECTION },
                onOpenSettings = { screen = HostScreen.SETTINGS },
                onOpenTutorial = { screen = HostScreen.TUTORIAL },
                onOpenPromptLibrary = {
                    promptLibraryReturn = HostScreen.HOME
                    screen = HostScreen.PROMPT_LIBRARY
                },
                onOpenApp = { appId ->
                    selectedAppId = appId
                    screen = HostScreen.APP_INFO
                },
                scrollState = homeScrollState,
                filterCategory = filterCategory,
                filterTag = filterTag,
                favoritesOnly = favoritesOnly,
                onFilterCategoryChange = { filterCategory = it },
                onFilterTagChange = { filterTag = it },
                onFavoritesOnlyChange = { favoritesOnly = it },
                initialApps = homeApps,
                onAppsChanged = { homeApps = it },
                pendingImportUri = homeImportUri,
                onPendingImportConsumed = { homeImportUri = null },
            )
            HostScreen.CONNECTION -> ConnectionScreen(
                runtime = runtime,
                state = state,
                onBack = { screen = HostScreen.HOME },
                onOpenPromptLibrary = {
                    promptLibraryReturn = HostScreen.CONNECTION
                    screen = HostScreen.PROMPT_LIBRARY
                },
                scrollState = connectionScrollState,
            )
            HostScreen.SETTINGS -> SettingsScreen(
                runtime = runtime,
                state = state,
                onBack = { screen = HostScreen.HOME },
                onOpenTrash = { screen = HostScreen.TRASH },
                onOpenPromptLibrary = {
                    promptLibraryReturn = HostScreen.SETTINGS
                    screen = HostScreen.PROMPT_LIBRARY
                },
                scrollState = settingsScrollState,
            )
            HostScreen.APP_INFO -> AppInfoScreen(
                runtime = runtime,
                appId = selectedAppId.orEmpty(),
                onBack = { screen = HostScreen.HOME },
            )
            HostScreen.TUTORIAL -> TutorialScreen(
                onBack = { screen = HostScreen.HOME },
                onOpenConnection = { screen = HostScreen.CONNECTION },
            )
            HostScreen.TRASH -> TrashScreen(
                runtime = runtime,
                onBack = { screen = HostScreen.SETTINGS },
            )
            HostScreen.PROMPT_LIBRARY -> PromptLibraryScreen(
                runtime = runtime,
                onBack = { screen = promptLibraryReturn },
            )
        }
    }
}

/**
 * Compact tonal action used for the home-screen utilities. Each action has a
 * visible border, a filled container and a small drawn vector icon (never a
 * letter glyph) so it reads as a button without making labels read like
 * "词 提示词库" or "教 新手教程".
 */
@Composable
private fun HomeActionButton(
    label: String,
    icon: HomeActionIcon,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    fillWidth: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val container = if (emphasized) colors.primaryContainer else colors.surfaceVariant
    val content = if (emphasized) colors.onPrimaryContainer else colors.onSurface
    val badgeContainer = if (emphasized) colors.primary else colors.secondaryContainer
    val badgeContent = if (emphasized) colors.onPrimary else colors.onSecondaryContainer
    val border = if (emphasized) colors.primary.copy(alpha = 0.42f) else colors.outlineVariant
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 42.dp),
        shape = RoundedCornerShape(14.dp),
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, border),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .padding(horizontal = 7.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = badgeContainer,
                contentColor = badgeContent,
                modifier = Modifier.size(24.dp),
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    HomeActionIconGraphic(
                        icon = icon,
                        tint = badgeContent,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private enum class HomeActionIcon { PROMPTS, TUTORIAL, SETTINGS, IMPORT, MANAGE, DONE }

@Composable
private fun HomeActionIconGraphic(icon: HomeActionIcon, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.09f
        val line = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (icon) {
            HomeActionIcon.PROMPTS -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.20f, h * 0.10f),
                    size = Size(w * 0.60f, h * 0.80f),
                    cornerRadius = CornerRadius(w * 0.10f),
                    style = line,
                )
                drawLine(tint, Offset(w * 0.34f, h * 0.35f), Offset(w * 0.66f, h * 0.35f), stroke, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.54f), Offset(w * 0.66f, h * 0.54f), stroke, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.73f), Offset(w * 0.56f, h * 0.73f), stroke, StrokeCap.Round)
            }
            HomeActionIcon.TUTORIAL -> {
                drawCircle(tint, radius = w * 0.40f, center = Offset(w * 0.5f, h * 0.5f), style = line)
                val play = Path().apply {
                    moveTo(w * 0.43f, h * 0.32f)
                    lineTo(w * 0.69f, h * 0.50f)
                    lineTo(w * 0.43f, h * 0.68f)
                    close()
                }
                drawPath(play, tint)
            }
            HomeActionIcon.SETTINGS -> {
                // A compact gear: outer ring, center hole and eight radial teeth.
                drawCircle(tint, radius = w * 0.27f, center = Offset(w * 0.5f, h * 0.5f), style = line)
                drawCircle(tint, radius = w * 0.075f, center = Offset(w * 0.5f, h * 0.5f))
                for (index in 0 until 8) {
                    val angle = index * Math.PI / 4.0
                    val inner = 0.34f
                    val outer = 0.45f
                    drawLine(
                        tint,
                        Offset((0.5 + Math.cos(angle) * inner).toFloat() * w, (0.5 + Math.sin(angle) * inner).toFloat() * h),
                        Offset((0.5 + Math.cos(angle) * outer).toFloat() * w, (0.5 + Math.sin(angle) * outer).toFloat() * h),
                        stroke,
                        StrokeCap.Round,
                    )
                }
            }
            HomeActionIcon.IMPORT -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.12f), Offset(w * 0.5f, h * 0.62f), stroke, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.32f, h * 0.45f)
                    lineTo(w * 0.5f, h * 0.65f)
                    lineTo(w * 0.68f, h * 0.45f)
                }
                drawPath(arrow, tint, style = line)
                val tray = Path().apply {
                    moveTo(w * 0.14f, h * 0.62f)
                    lineTo(w * 0.14f, h * 0.86f)
                    lineTo(w * 0.86f, h * 0.86f)
                    lineTo(w * 0.86f, h * 0.62f)
                }
                drawPath(tray, tint, style = line)
            }
            HomeActionIcon.MANAGE -> {
                // Checklist/list: three dots with matching text lines.
                for (index in 0 until 3) {
                    val y = h * (0.22f + index * 0.28f)
                    drawCircle(tint, radius = w * 0.065f, center = Offset(w * 0.20f, y))
                    drawLine(tint, Offset(w * 0.38f, y), Offset(w * 0.84f, y), stroke, StrokeCap.Round)
                }
            }
            HomeActionIcon.DONE -> {
                val check = Path().apply {
                    moveTo(w * 0.15f, h * 0.52f)
                    lineTo(w * 0.40f, h * 0.76f)
                    lineTo(w * 0.85f, h * 0.24f)
                }
                drawPath(check, tint, style = line)
            }
        }
    }
}

@Composable
private fun HomeScreen(
    runtime: HostRuntime,
    state: HostConnectionSnapshot,
    onOpenConnection: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTutorial: () -> Unit,
    onOpenPromptLibrary: () -> Unit,
    onOpenApp: (String) -> Unit,
    scrollState: ScrollState,
    filterCategory: String?,
    filterTag: String?,
    favoritesOnly: Boolean,
    onFilterCategoryChange: (String?) -> Unit,
    onFilterTagChange: (String?) -> Unit,
    onFavoritesOnlyChange: (Boolean) -> Unit,
    initialApps: List<AppSummary>,
    onAppsChanged: (List<AppSummary>) -> Unit,
    pendingImportUri: Uri?,
    onPendingImportConsumed: () -> Unit,
) {
    var apps by remember { mutableStateOf(initialApps) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var icons by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    var manageMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingDelete by remember { mutableStateOf<List<String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var queuedImportUri by remember { mutableStateOf<Uri?>(null) }
    var importing by remember { mutableStateOf(false) }
    var showImportMenu by remember { mutableStateOf(false) }
    var showUrlImportDialog by remember { mutableStateOf(false) }
    var importUrlDraft by remember { mutableStateOf("") }
    var importUrlError by remember { mutableStateOf<String?>(null) }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) queuedImportUri = uri
    }
    LaunchedEffect(pendingImportUri) {
        if (pendingImportUri != null) {
            queuedImportUri = pendingImportUri
            onPendingImportConsumed()
        }
    }
    LaunchedEffect(queuedImportUri) {
        val uri = queuedImportUri ?: return@LaunchedEffect
        queuedImportUri = null
        importing = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val detail = context.contentResolver.openInputStream(uri)?.use { input ->
                    runtime.workspace.importAppZip(input)
                } ?: throw IllegalStateException("无法读取所选文件")
                detail to runtime.workspace.listApps()
            }
        }
        withContext(Dispatchers.Main.immediate) {
            importing = false
            result.onSuccess { (detail, updatedApps) ->
                apps = updatedApps
                onAppsChanged(updatedApps)
                showToast(context, "已导入应用「${detail.manifest.name}」")
            }.onFailure {
                showToast(context, it.message ?: "导入失败")
            }
        }
    }
    val categories = apps.mapNotNull { it.category?.takeIf { value -> value.isNotBlank() } }.distinct().sorted()
    val tags = apps.flatMap { it.tags }.filter { it.isNotBlank() }.distinct().sorted()
    val filteredApps = apps.filter { app ->
        (filterCategory == null || app.category == filterCategory) &&
            (filterTag == null || filterTag in app.tags) &&
            (!favoritesOnly || app.favorite)
    }
    val allFilteredSelected = filteredApps.isNotEmpty() && filteredApps.all { it.id in selectedIds }
    LaunchedEffect(Unit) {
        while (true) {
            runCatching { withContext(Dispatchers.IO) { runtime.workspace.listApps() } }
                .onSuccess {
                    apps = it
                    onAppsChanged(it)
                    loadError = null
                }
                .onFailure { loadError = it.message }
            delay(2_000)
        }
    }
    LaunchedEffect(apps) {
        icons = withContext(Dispatchers.IO) {
            apps.mapNotNull { app ->
                val bytes = runCatching { runtime.workspace.readIconBytes(app.id) }.getOrNull()
                decodeAppIcon(bytes)?.let { app.id to it }
            }.toMap()
        }
    }
    LaunchedEffect(apps) {
        if (apps.isEmpty()) {
            manageMode = false
            selectedIds = emptySet()
        } else {
            selectedIds = selectedIds.intersect(apps.map { it.id }.toSet())
        }
    }
    LaunchedEffect(filterCategory, filterTag, favoritesOnly) {
        selectedIds = emptySet()
    }
    LaunchedEffect(categories, filterCategory) {
        if (filterCategory != null && filterCategory !in categories) onFilterCategoryChange(null)
    }
    LaunchedEffect(tags, filterTag) {
        if (filterTag != null && filterTag !in tags) onFilterTagChange(null)
    }
    fun openApp(app: AppSummary) {
        scope.launch {
            busy = true
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val detail = runtime.workspace.getApp(app.id)
                    runtime.runtimeManager.run(detail.appId, detail.manifest, detail.manifest.entry)
                }.exceptionOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busy = false
                if (failure != null) {
                    showToast(context, failure.message ?: "无法打开应用")
                }
            }
        }
    }
    fun deleteApps(ids: List<String>) {
        if (ids.isEmpty()) return
        scope.launch {
            busy = true
            val active = runtime.runtimeManager.snapshot().appId
            if (active != null && active in ids) {
                withContext(Dispatchers.IO) { runCatching { runtime.runtimeManager.stop(active) } }
            }
            withContext(Dispatchers.Main.immediate) {
                for (id in ids) {
                    runtime.runtimeManager.clearAppProfileData(id)
                    runtime.runtimeManager.appPermissions.reset(id, "camera")
                }
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val deleted = runtime.workspace.trashApps(ids).map { it.appId }
                    deleted to runtime.workspace.listApps()
                }
            }
            withContext(Dispatchers.Main.immediate) {
                busy = false
                result.onSuccess { (deleted, updatedApps) ->
                    apps = updatedApps
                    onAppsChanged(updatedApps)
                    selectedIds = selectedIds - deleted.toSet()
                    if (updatedApps.isEmpty()) manageMode = false
                    showToast(context, "已将 ${deleted.size} 个应用移入回收站（7 天内可恢复）")
                }.onFailure {
                    showToast(context, it.message ?: "删除应用失败")
                }
            }
        }
    }
    fun toggleFavorite(app: AppSummary) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    runtime.workspace.setFavorite(app.id, !app.favorite)
                    runtime.workspace.listApps()
                }
            }
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess {
                    apps = it
                    onAppsChanged(it)
                }
                    .onFailure { showToast(context, it.message ?: "更新喜好失败") }
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("home_screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Text(
                    text = "AI Playground",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "本地 AI 应用工作台",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
    HomeActionButton(
        label = "提示词库",
        icon = HomeActionIcon.PROMPTS,
                    onClick = onOpenPromptLibrary,
                    modifier = Modifier.weight(1f).testTag("open_prompt_library_home"),
                    emphasized = true,
                    fillWidth = true,
                )
    HomeActionButton(
        label = "新手教程",
        icon = HomeActionIcon.TUTORIAL,
                    onClick = onOpenTutorial,
                    modifier = Modifier.weight(1f).testTag("open_tutorial"),
                    fillWidth = true,
                )
    HomeActionButton(
        label = "设置",
        icon = HomeActionIcon.SETTINGS,
                    onClick = onOpenSettings,
                    modifier = Modifier.weight(1f).testTag("open_settings"),
                    fillWidth = true,
                )
            }
        }

        ConnectionStatusCard(state = state, onOpenConnection = onOpenConnection)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "我的应用",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (!manageMode) {
        HomeActionButton(
            label = if (importing) "导入中…" else "导入应用",
            icon = HomeActionIcon.IMPORT,
                    onClick = { showImportMenu = true },
                    enabled = !importing,
                    modifier = Modifier.testTag("import_app"),
                )
            }
            if (apps.isNotEmpty()) {
                if (manageMode) {
            HomeActionButton(
                label = "完成",
                icon = HomeActionIcon.DONE,
                        onClick = {
                            manageMode = false
                            selectedIds = emptySet()
                        },
                        modifier = Modifier.testTag("done_manage"),
                        emphasized = true,
                    )
                } else {
            HomeActionButton(
                label = "管理",
                icon = HomeActionIcon.MANAGE,
                        onClick = {
                            manageMode = true
                            selectedIds = emptySet()
                        },
                        modifier = Modifier.testTag("manage_apps"),
                    )
                }
            }
        }
        if (apps.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(
                        selected = filterCategory == null && filterTag == null && !favoritesOnly,
                        onClick = {
                            onFilterCategoryChange(null)
                            onFilterTagChange(null)
                            onFavoritesOnlyChange(false)
                        },
                        label = { Text("全部") },
                        modifier = Modifier.testTag("filter_all"),
                    )
                    FilterChip(
                        selected = favoritesOnly,
                        onClick = { onFavoritesOnlyChange(!favoritesOnly) },
                        label = { Text("喜好") },
                        modifier = Modifier.testTag("filter_favorites"),
                    )
                }
                if (categories.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "分类",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        categories.forEach { category ->
                            FilterChip(
                                selected = filterCategory == category,
                                onClick = { onFilterCategoryChange(if (filterCategory == category) null else category) },
                                label = { Text(category) },
                                modifier = Modifier.testTag("filter_category_$category"),
                            )
                        }
                    }
                }
                if (tags.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "标签",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        tags.forEach { tag ->
                            FilterChip(
                                selected = filterTag == tag,
                                onClick = { onFilterTagChange(if (filterTag == tag) null else tag) },
                                label = { Text("#$tag") },
                                modifier = Modifier.testTag("filter_tag_$tag"),
                            )
                        }
                    }
                }
            }
        }
        if (manageMode && apps.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "点按应用卡片选择（全选针对当前筛选结果）；可一次删除多个应用，删除后文件和本地数据会从手机移除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                selectedIds = if (allFilteredSelected) {
                                    selectedIds - filteredApps.map { it.id }.toSet()
                                } else {
                                    selectedIds + filteredApps.map { it.id }.toSet()
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.weight(1f).testTag("select_all_apps"),
                        ) {
                            Text(if (allFilteredSelected) "取消全选" else "全选")
                        }
                        Button(
                            onClick = { pendingDelete = selectedIds.toList() },
                            enabled = selectedIds.isNotEmpty() && !busy,
                            modifier = Modifier.weight(1f).testTag("delete_selected_apps"),
                        ) {
                            Text("删除选中 (${selectedIds.size})")
                        }
                    }
                }
            }
        }
        if (apps.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("还没有应用", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "连接 Agent 后，让它创建一个应用；或者由你自己在这里看到 Agent 生成的应用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        } else if (filteredApps.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("没有符合筛选条件的应用", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "可以更换分类/标签，或清除筛选查看全部应用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    TextButton(
                        onClick = {
                            onFilterCategoryChange(null)
                            onFilterTagChange(null)
                            onFavoritesOnlyChange(false)
                        },
                        modifier = Modifier.testTag("clear_filters"),
                    ) { Text("清除筛选") }
                }
            }
        } else {
            filteredApps.chunked(2).forEach { rowApps ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    rowApps.forEach { app ->
                        AppGridCard(
                            app = app,
                            icon = icons[app.id],
                            favorite = app.favorite,
                            selected = if (manageMode) app.id in selectedIds else null,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (manageMode) {
                                    selectedIds = if (app.id in selectedIds) selectedIds - app.id else selectedIds + app.id
                                } else {
                                    openApp(app)
                                }
                            },
                            onInfo = { onOpenApp(app.id) },
                            onToggleFavorite = { toggleFavorite(app) },
                        )
                    }
                    if (rowApps.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
        loadError?.let {
            Text("读取应用列表失败：$it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
    if (showImportMenu) {
        AlertDialog(
            onDismissRequest = { showImportMenu = false },
            title = { Text("导入应用") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "选择导入方式：从手机文件选择 ZIP 压缩包，或输入网址导入 ZIP / 已部署的站点。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    OutlinedButton(
                        onClick = {
                            showImportMenu = false
                            importPicker.launch(arrayOf("*/*"))
                        },
                        enabled = !importing,
                        modifier = Modifier.fillMaxWidth().testTag("import_from_file"),
                    ) { Text("从文件导入 ZIP") }
                    OutlinedButton(
                        onClick = {
                            showImportMenu = false
                            importUrlError = null
                            showUrlImportDialog = true
                        },
                        enabled = !importing,
                        modifier = Modifier.fillMaxWidth().testTag("import_from_url"),
                    ) { Text("从网址导入") }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImportMenu = false }, modifier = Modifier.testTag("import_menu_cancel")) {
                    Text("取消")
                }
            },
        )
    }
    if (showUrlImportDialog) {
        AlertDialog(
            onDismissRequest = { if (!importing) showUrlImportDialog = false },
            title = { Text("从网址导入") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "输入 ZIP 压缩包地址，或已部署的 HTML 站点网址。\n站点会下载页面及同源 CSS、JS、图片、字体等静态资源并保存为新应用（声明 network 权限；外部 CDN 或脚本运行时请求的资源可能仍需联网）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    OutlinedTextField(
                        value = importUrlDraft,
                        onValueChange = {
                            importUrlDraft = it.trim().take(2048)
                            importUrlError = null
                        },
                        label = { Text("网址") },
                        placeholder = { Text("https://example.com/app.zip 或 https://example.com/site/") },
                        singleLine = true,
                        enabled = !importing,
                        isError = importUrlError != null,
                        supportingText = {
                            Text(importUrlError ?: "支持 http:// 或 https://；下载内容需公开可访问")
                        },
                        modifier = Modifier.fillMaxWidth().testTag("import_url_field"),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val url = importUrlDraft.trim()
                        if (url.isEmpty()) {
                            importUrlError = "请输入网址"
                        } else {
                            scope.launch {
                                importing = true
                                importUrlError = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { AppUrlImporter(runtime.workspace).importFromUrl(url) }
                                }
                                importing = false
                                result.onSuccess { imported ->
                                    val updatedApps = withContext(Dispatchers.IO) { runtime.workspace.listApps() }
                                    apps = updatedApps
                                    onAppsChanged(updatedApps)
                                    showUrlImportDialog = false
                                    importUrlDraft = ""
                                    val kind = if (imported.format == "zip") "ZIP 压缩包" else "站点"
                                    val warning = if (imported.failedResources > 0) "（${imported.failedResources} 个资源未下载）" else ""
                                    showToast(context, "已从网址导入$kind「${imported.detail.manifest.name}」$warning")
                                }.onFailure {
                                    importUrlError = it.message ?: "从网址导入失败"
                                }
                            }
                        }
                    },
                    enabled = !importing && importUrlDraft.isNotBlank(),
                    modifier = Modifier.testTag("import_url_confirm"),
                ) { Text(if (importing) "导入中…" else "导入") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showUrlImportDialog = false },
                    enabled = !importing,
                    modifier = Modifier.testTag("import_url_cancel"),
                ) { Text("取消") }
            },
        )
    }
    pendingDelete?.let { ids ->
        val names = apps.filter { it.id in ids }.map { it.name }.joinToString("、")
        AlertDialog(
            onDismissRequest = { if (!busy) pendingDelete = null },
            title = { Text("删除应用？") },
            text = {
                Text(
                    "将把 ${ids.size} 个应用移入回收站（保留 7 天，可在设置 → 回收站恢复代码）" +
                        (if (names.isNotBlank()) "（$names）" else "") +
                        "。应用的本地 WebView 数据会被清理，回收站只恢复代码文件。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        deleteApps(ids)
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("confirm_delete_apps"),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    enabled = !busy,
                    modifier = Modifier.testTag("cancel_delete_apps"),
                ) { Text("取消") }
            },
        )
    }
}

@Composable
private fun ConnectionStatusCard(
    state: HostConnectionSnapshot,
    onOpenConnection: () -> Unit,
) {
    val (title, detail) = when {
        state.starting -> "正在启动连接…" to "正在准备本地连接服务"
        state.client != null -> "已连接 Agent" to (state.client?.name ?: "")
        state.active && state.window != null -> "等待 Agent 连接" to "打开连接页复制连接口令给 Agent"
        state.active -> "验证码已失效" to "打开连接页重新生成验证码"
        else -> "连接未开启" to "打开连接页开始连接；同一 Wi-Fi 可直接本地连接，不同网络可开启免费远程访问"
    }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("connection_status_card"),
        onClick = onOpenConnection,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Button(onClick = onOpenConnection, modifier = Modifier.testTag("open_connection")) {
                Text(if (state.active) "查看连接" else "开启连接")
            }
        }
    }
}

@Composable
private fun AppGridCard(
    app: AppSummary,
    icon: ImageBitmap?,
    favorite: Boolean,
    selected: Boolean?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onInfo: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    Card(
        modifier = modifier.clickable(onClick = onClick).testTag("app_card_${app.id}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected != null) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onClick() },
                        modifier = Modifier.testTag("app_check_${app.id}"),
                    )
                }
                AppThumbnail(name = app.name, icon = icon, size = 48.dp)
                Spacer(modifier = Modifier.weight(1f))
                if (selected == null) {
                    TextButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier.testTag("favorite_${app.id}"),
                    ) {
                        Text(
                            if (favorite) "♥ 已喜好" else "♡ 喜好",
                            color = if (favorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Text(
                text = app.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = app.description?.takeIf { it.isNotBlank() } ?: "暂无应用说明",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("app_description_${app.id}"),
            )
            val labelLine = buildList {
                app.category?.takeIf { it.isNotBlank() }?.let { add(it) }
                app.tags.forEach { tag -> if (tag.isNotBlank()) add("#$tag") }
            }.joinToString("  ")
            if (labelLine.isNotEmpty()) {
                Text(
                    text = labelLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("app_labels_${app.id}"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "rev ${app.revision} · ${formatBytes(app.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f),
                )
                if (selected == null) {
                    TextButton(
                        onClick = onInfo,
                        modifier = Modifier.testTag("app_info_${app.id}"),
                    ) { Text("详情") }
                }
            }
        }
    }
}

@Composable
private fun AppThumbnail(name: String, icon: ImageBitmap?, size: Dp) {
    Box(modifier = Modifier.size(size).clip(RoundedCornerShape(12.dp))) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = "$name 缩略图",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = name.trim().take(1).ifEmpty { "A" },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppInfoScreen(
    runtime: HostRuntime,
    appId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableStateOf(0) }
    val result = remember(appId, reloadKey) { runCatching { runtime.workspace.getApp(appId) } }
    val icon = remember(appId, reloadKey) {
        decodeAppIcon(runCatching { runtime.workspace.readIconBytes(appId) }.getOrNull())
    }
    var summary by remember(appId, reloadKey) {
        mutableStateOf(
            runCatching { runtime.workspace.listApps().firstOrNull { it.id == appId } }.getOrNull(),
        )
    }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmClearData by remember { mutableStateOf(false) }
    var confirmRestoreSnapshot by remember { mutableStateOf<SnapshotInfo?>(null) }
    var snapshots by remember(appId) { mutableStateOf<List<SnapshotInfo>>(emptyList()) }
    var snapshotsRefresh by remember { mutableStateOf(0) }
    LaunchedEffect(appId, snapshotsRefresh) {
        snapshots = withContext(Dispatchers.IO) {
            runCatching { runtime.workspace.listSnapshots(appId).snapshots }.getOrDefault(emptyList())
        }
    }
    var editLabels by remember { mutableStateOf(false) }
    var labelCategory by remember { mutableStateOf("") }
    var labelTags by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val failure = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { output ->
                            runtime.workspace.writeAppZip(appId, output)
                        } ?: throw IllegalStateException("无法打开保存位置")
                    }.exceptionOrNull()
                }
                withContext(Dispatchers.Main.immediate) {
                    busy = false
                    showToast(context, if (failure == null) "已导出应用 ZIP" else (failure.message ?: "导出失败"))
                }
            }
        }
    }
    fun exportApp() {
        val name = result.getOrNull()?.manifest?.name ?: appId
        createDocument.launch(AppArchive.suggestExportFileName(name, appId))
    }
    fun shareApp() {
        scope.launch {
            busy = true
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val detail = result.getOrNull() ?: runtime.workspace.getApp(appId)
                    val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
                    val exportFile = File(exportDir, AppArchive.suggestExportFileName(detail.manifest.name, appId))
                    exportFile.outputStream().use { output -> runtime.workspace.writeAppZip(appId, output) }
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        exportFile,
                    )
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = AppArchive.MIME_TYPE
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, detail.manifest.name)
                        clipData = ClipData.newUri(context.contentResolver, detail.manifest.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(send, "分享应用 ZIP").apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(chooser)
                }.exceptionOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busy = false
                if (failure != null) showToast(context, failure.message ?: "分享失败")
            }
        }
    }
    fun toggleFavorite() {
        scope.launch {
            val current = summary?.favorite ?: false
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    runtime.workspace.setFavorite(appId, !current)
                    runtime.workspace.listApps().firstOrNull { it.id == appId }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess { summary = it }
                    .onFailure { showToast(context, it.message ?: "更新喜好失败") }
            }
        }
    }
    fun saveLabels() {
        val category = labelCategory.trim().take(ManifestValidator.MAX_CATEGORY_CHARS)
        val parsedTags = labelTags
            .split(',', '，', '\n', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.take(ManifestValidator.MAX_TAG_CHARS) }
            .distinct()
            .take(ManifestValidator.MAX_TAGS)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    runtime.workspace.setUserLabels(appId, category, parsedTags)
                    runtime.workspace.listApps().firstOrNull { it.id == appId }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                editLabels = false
                result.onSuccess {
                    summary = it
                    showToast(context, "已保存分类与标签")
                }.onFailure {
                    showToast(context, it.message ?: "保存分类与标签失败")
                }
            }
        }
    }
    fun openApp(detail: AppDetail) {
        scope.launch {
            busy = true
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    runtime.runtimeManager.run(detail.appId, detail.manifest, detail.manifest.entry)
                }.exceptionOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busy = false
                if (failure != null) {
                    showToast(context, failure.message ?: "无法打开应用")
                }
            }
        }
    }
    fun deleteThisApp() {
        scope.launch {
            busy = true
            val active = runtime.runtimeManager.snapshot().appId
            if (active == appId) {
                withContext(Dispatchers.IO) { runCatching { runtime.runtimeManager.stop(active) } }
            }
            withContext(Dispatchers.Main.immediate) {
                runtime.runtimeManager.clearAppProfileData(appId)
                runtime.runtimeManager.appPermissions.reset(appId, "camera")
            }
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    runtime.workspace.trashApps(listOf(appId))
                }.exceptionOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busy = false
                if (failure != null) {
                    showToast(context, failure.message ?: "删除应用失败")
                } else {
                    showToast(context, "已移入回收站（7 天内可恢复）")
                    onBack()
                }
            }
        }
    }
    fun createSnapshot() {
        scope.launch {
            busy = true
            val failure = withContext(Dispatchers.IO) {
                runCatching { runtime.workspace.createSnapshot(appId, null) }.exceptionOrNull()
            }
            busy = false
            if (failure != null) showToast(context, failure.message ?: "创建快照失败")
            else {
                showToast(context, "已创建手动快照")
                snapshotsRefresh += 1
            }
        }
    }
    fun restoreSnapshot(snapshot: SnapshotInfo) {
        scope.launch {
            busy = true
            val active = runtime.runtimeManager.snapshot().appId
            if (active == appId) {
                withContext(Dispatchers.IO) { runCatching { runtime.runtimeManager.stop(appId) } }
            }
            val failure = withContext(Dispatchers.IO) {
                runCatching { runtime.workspace.restoreSnapshot(appId, snapshot.snapshotId) }.exceptionOrNull()
            }
            busy = false
            if (failure != null) {
                showToast(context, failure.message ?: "恢复快照失败")
            } else {
                showToast(context, "已恢复快照（应用会话已停止，请重新打开）")
                reloadKey += 1
                snapshotsRefresh += 1
            }
        }
    }
    fun clearDataThisApp() {
        scope.launch {
            busy = true
            val active = runtime.runtimeManager.snapshot().appId
            if (active == appId) {
                withContext(Dispatchers.IO) { runCatching { runtime.runtimeManager.stop(appId) } }
            }
            val failure = withContext(Dispatchers.IO) {
                runCatching { runtime.runtimeManager.clearAppData(appId) }.exceptionOrNull()
            }
            busy = false
            if (failure != null) {
                showToast(context, failure.message ?: "清空应用数据失败")
            } else {
                showToast(context, "已清空应用本地数据（代码与快照保留）")
            }
        }
    }
    fun saveCreationPromptToLibrary(prompt: String, appName: String) {
        runCatching {
            val title = uniqueCreationPromptTitle(appName, runtime.promptLibrary.list().map { it.title })
            runtime.promptLibrary.create(title, prompt)
        }.onSuccess { saved ->
            showToast(context, "已保存到提示词库：${saved.title}")
        }.onFailure {
            showToast(context, it.message ?: "保存提示词失败")
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("app_info_screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, modifier = Modifier.testTag("app_info_back")) { Text("← 返回") }
            Spacer(modifier = Modifier.width(8.dp))
            Text("应用信息", style = MaterialTheme.typography.titleLarge)
        }
        result.onSuccess { detail ->
            AppDetailContent(detail, icon, summary)
            CreationPromptCard(
                prompt = detail.creationPrompt,
                onCopy = { prompt -> copyToClipboard(context, prompt, "已复制创建提示词") },
                onSave = { prompt -> saveCreationPromptToLibrary(prompt, detail.manifest.name) },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { openApp(detail) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_open"),
                ) { Text("打开应用") }
                OutlinedButton(
                    onClick = { confirmDelete = true },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_delete"),
                ) { Text("删除应用") }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        labelCategory = summary?.category ?: ""
                        labelTags = summary?.tags?.joinToString("，") ?: ""
                        editLabels = true
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_edit_labels"),
                ) { Text("编辑分类/标签") }
                OutlinedButton(
                    onClick = { toggleFavorite() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_favorite"),
                ) { Text(if (summary?.favorite == true) "♥ 取消喜好" else "♡ 设为喜好") }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { exportApp() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_export"),
                ) { Text("导出 ZIP") }
                OutlinedButton(
                    onClick = { shareApp() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("app_info_share"),
                ) { Text("分享应用") }
            }
            CapabilityPermissionsCard(detail, runtime)
            OutlinedButton(
                onClick = { confirmClearData = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("app_info_clear_data"),
            ) { Text("清空应用数据") }
            Text(
                "清空只影响该应用的本地 WebView 数据（localStorage/IndexedDB/Cookie/缓存）与能力授权，不修改代码、图标或快照。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "快照（代码文件）",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { createSnapshot() },
                            enabled = !busy,
                            modifier = Modifier.testTag("app_info_create_snapshot"),
                        ) { Text("创建快照") }
                    }
                    Text(
                        "修改文件前每 5 分钟最多自动保存一份，自动类快照保留最近 20 份；手动快照不自动淘汰。恢复快照会先停止该应用会话并自动保存当前文件，再恢复代码；不会恢复 WebView 应用数据。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    if (snapshots.isEmpty()) {
                        Text(
                            "还没有快照。文件修改前会自动保存，也可以点“创建快照”。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    } else {
                        snapshots.forEach { snapshot ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        snapshotLabel(snapshot) + " · 修订 ${snapshot.revision}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        "${snapshot.createdAt.replace('T', ' ').removeSuffix("Z")} · ${formatBytes(snapshot.sizeBytes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                                TextButton(
                                    onClick = { confirmRestoreSnapshot = snapshot },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("snapshot_restore_${snapshot.snapshotId}"),
                                ) { Text("恢复") }
                            }
                        }
                    }
                }
            }
        }.onFailure {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("需要修复", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "这个应用的 app.json 无效或缺失。请连接 Agent 后通过文件 API 重写有效清单。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(appId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
        if (confirmDelete && result.isSuccess) {
            val name = result.getOrNull()?.manifest?.name ?: appId
            AlertDialog(
                onDismissRequest = { if (!busy) confirmDelete = false },
                title = { Text("删除应用？") },
                text = {
                    Text(
                        "将把应用「$name」移入回收站（保留 7 天），并清理本地 WebView 数据。删除后 Agent 无法再访问该应用；可在“设置 → 回收站”恢复代码文件（WebView 数据不恢复）。",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDelete = false
                            deleteThisApp()
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("confirm_delete_app"),
                    ) { Text("移入回收站") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { confirmDelete = false },
                        enabled = !busy,
                        modifier = Modifier.testTag("cancel_delete_app"),
                    ) { Text("取消") }
                },
            )
        }
        if (confirmClearData && result.isSuccess) {
            AlertDialog(
                onDismissRequest = { if (!busy) confirmClearData = false },
                title = { Text("清空应用数据？") },
                text = {
                    Text(
                        "将停止该应用当前会话并清空它的 WebView 本地数据（localStorage/IndexedDB/Cookie/缓存）与能力授权。应用代码、图标、分类/标签和快照保留，不影响其他应用。",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmClearData = false
                            clearDataThisApp()
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("confirm_clear_app_data"),
                    ) { Text("清空数据") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { confirmClearData = false },
                        enabled = !busy,
                        modifier = Modifier.testTag("cancel_clear_app_data"),
                    ) { Text("取消") }
                },
            )
        }
        confirmRestoreSnapshot?.let { snapshot ->
            AlertDialog(
                onDismissRequest = { if (!busy) confirmRestoreSnapshot = null },
                title = { Text("恢复快照？") },
                text = {
                    Text(
                        "将停止该应用当前会话并自动保存当前文件为 pre_restore 快照，然后把代码恢复为“${snapshotLabel(snapshot)}（修订 ${snapshot.revision}）”。快照不包含 WebView 应用数据，恢复后需要重新打开应用。",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmRestoreSnapshot = null
                            restoreSnapshot(snapshot)
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("confirm_restore_snapshot"),
                    ) { Text("恢复") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { confirmRestoreSnapshot = null },
                        enabled = !busy,
                        modifier = Modifier.testTag("cancel_restore_snapshot"),
                    ) { Text("取消") }
                },
            )
        }
        if (editLabels) {
            AlertDialog(
                onDismissRequest = { if (!busy) editLabels = false },
                title = { Text("编辑分类与标签") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = labelCategory,
                            onValueChange = { if (it.length <= ManifestValidator.MAX_CATEGORY_CHARS) labelCategory = it },
                            label = { Text("分类（最多 ${ManifestValidator.MAX_CATEGORY_CHARS} 字）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("edit_category_field"),
                        )
                        OutlinedTextField(
                            value = labelTags,
                            onValueChange = { labelTags = it },
                            label = { Text("标签（用逗号分隔，最多 ${ManifestValidator.MAX_TAGS} 个）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("edit_tags_field"),
                        )
                        Text(
                            "你的自定义会覆盖 Agent 在 app.json 中的默认分类/标签；清空后保存可移除显示。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { saveLabels() },
                        enabled = !busy,
                        modifier = Modifier.testTag("save_labels"),
                    ) { Text("保存") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { editLabels = false },
                        enabled = !busy,
                        modifier = Modifier.testTag("cancel_labels"),
                    ) { Text("取消") }
                },
            )
        }
    }
}

@Composable
private fun CreationPromptCard(prompt: String?, onCopy: (String) -> Unit, onSave: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().testTag("app_info_creation_prompt")) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "创建这个应用使用的提示词",
                style = MaterialTheme.typography.titleMedium,
            )
            if (!prompt.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { onCopy(prompt) },
                        modifier = Modifier.weight(1f).testTag("app_info_copy_creation_prompt"),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text("复制提示词", maxLines = 1) }
                    Button(
                        onClick = { onSave(prompt) },
                        modifier = Modifier.weight(1f).testTag("app_info_save_creation_prompt"),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text("保存到提示词库", maxLines = 1) }
                }
            }
            if (prompt.isNullOrBlank()) {
                Text(
                    "未记录。Agent 创建应用时应在 create_app 中根据用户需求自行整理并提供 creationPrompt；模板、从网址导入或旧版本创建的应用可能没有记录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            } else {
                Text(
                    prompt,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().testTag("app_info_creation_prompt_text"),
                )
            }
        }
    }
}

/**
 * Derives a readable, unique library title from the app name. Titles are
 * trimmed and compared case-insensitively just like PromptLibraryStore.
 */
private fun uniqueCreationPromptTitle(appName: String, existingTitles: Collection<String>): String {
    val name = appName.trim().ifEmpty { "未命名应用" }
    val base = truncateCodePoints("$name 创建提示词", PromptLibraryStore.MAX_TITLE_CHARS)
    val existing = existingTitles.mapTo(HashSet()) { it.trim().lowercase() }
    if (base.lowercase() !in existing) return base
    var index = 2
    while (true) {
        val suffix = " $index"
        val prefix = truncateCodePoints(base, PromptLibraryStore.MAX_TITLE_CHARS - suffix.length)
        val candidate = prefix + suffix
        if (candidate.lowercase() !in existing) return candidate
        index += 1
    }
}

private fun truncateCodePoints(value: String, maxCodePoints: Int): String {
    if (maxCodePoints <= 0) return ""
    if (value.codePointCount(0, value.length) <= maxCodePoints) return value
    return value.substring(0, value.offsetByCodePoints(0, maxCodePoints))
}

@Composable
private fun CapabilityPermissionsCard(detail: AppDetail, runtime: HostRuntime) {
    var refresh by remember { mutableStateOf(0) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("能力与授权", style = MaterialTheme.typography.titleMedium)
            if (detail.manifest.permissions.isEmpty()) {
                Text(
                    "未声明额外能力（motion / haptics / camera / microphone / location / network）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            } else {
                key(refresh) {
                    detail.manifest.permissions.forEach { capability ->
                    val (title, status, canReset) = when (capability) {
                        "camera" -> {
                            val consent = runtime.runtimeManager.appPermissions.get(detail.appId, "camera")
                            Triple(
                                "camera（相机）",
                                when (consent) {
                                    CapabilityConsent.UNKNOWN -> "尚未询问；首次使用时由你确认并按需请求系统相机权限"
                                    CapabilityConsent.GRANTED -> "已允许；可撤销授权，撤销后下次使用会重新确认"
                                    CapabilityConsent.DENIED -> "已拒绝；可重置授权，下次使用会重新确认"
                                },
                                consent != CapabilityConsent.UNKNOWN,
                            )
                        }
                        "microphone" -> {
                            val consent = runtime.runtimeManager.appPermissions.get(detail.appId, "microphone")
                            Triple(
                                "microphone（麦克风）",
                                when (consent) {
                                    CapabilityConsent.UNKNOWN -> "尚未询问；首次使用时由你确认并按需请求系统麦克风权限"
                                    CapabilityConsent.GRANTED -> "已允许；可撤销授权，撤销后下次使用会重新确认"
                                    CapabilityConsent.DENIED -> "已拒绝；可重置授权，下次使用会重新确认"
                                },
                                consent != CapabilityConsent.UNKNOWN,
                            )
                        }
                        "location" -> {
                            val consent = runtime.runtimeManager.appPermissions.get(detail.appId, "location")
                            Triple(
                                "location（定位）",
                                when (consent) {
                                    CapabilityConsent.UNKNOWN -> "尚未询问；首次使用时由你确认并按需请求系统定位权限"
                                    CapabilityConsent.GRANTED -> "已允许；可撤销授权，撤销后下次使用会重新确认"
                                    CapabilityConsent.DENIED -> "已拒绝；可重置授权，下次使用会重新确认"
                                },
                                consent != CapabilityConsent.UNKNOWN,
                            )
                        }
                        "motion" -> Triple("motion（运动传感器）", "已声明；通过 SDK 订阅加速度计/陀螺仪/姿态", false)
                        "haptics" -> Triple("haptics（触觉反馈）", "已声明；通过 SDK 使用振动/冲击反馈", false)
                        "network" -> Triple("network（网络）", "已声明；允许应用访问外部网络（仍遵循浏览器同源/CORS）", false)
                        else -> Triple(capability, "已声明", false)
                    }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    status,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                            if (canReset) {
                                TextButton(
                                    onClick = {
                                        runtime.runtimeManager.revokeAppPermission(detail.appId, capability)
                                        refresh += 1
                                    },
                                    modifier = Modifier.testTag("revoke_${capability}"),
                                ) { Text("撤销授权") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppDetailContent(detail: AppDetail, icon: ImageBitmap?, summary: AppSummary?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppThumbnail(name = detail.manifest.name, icon = icon, size = 64.dp)
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(detail.manifest.name, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = detail.manifest.description?.takeIf { it.isNotBlank() } ?: "暂无应用说明",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            val labelLine = buildList {
                summary?.category?.takeIf { it.isNotBlank() }?.let { add(it) }
                summary?.tags?.forEach { tag -> if (tag.isNotBlank()) add("#$tag") }
            }.joinToString("  ")
            Text(
                text = if (labelLine.isBlank()) "分类/标签：未设置" else "分类/标签：$labelLine",
                style = MaterialTheme.typography.bodySmall,
                color = if (labelLine.isBlank()) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("app_info_labels"),
            )
            InfoRow("应用 ID", detail.appId)
            InfoRow("修订号", detail.revision.toString())
            InfoRow("容量", formatBytes(detail.sizeBytes))
            InfoRow("入口", detail.manifest.entry)
            InfoRow("方向", detail.manifest.orientation)
            InfoRow("保持亮屏", if (detail.manifest.keepAwake) "是" else "否")
            InfoRow("能力", if (detail.manifest.permissions.isEmpty()) "无" else detail.manifest.permissions.joinToString(", "))
            InfoRow("清单格式", "schema ${detail.manifest.schema}")
            detail.manifest.icon?.let { InfoRow("图标", it) }
        }
    }
}

@Composable
internal fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.width(96.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun snapshotLabel(snapshot: SnapshotInfo): String = when (snapshot.reason) {
    "auto" -> "自动快照"
    "manual" -> if (snapshot.label.isNullOrBlank()) "手动快照" else "手动快照 · ${snapshot.label}"
    "pre_restore" -> "恢复前自动快照"
    else -> snapshot.reason
}
