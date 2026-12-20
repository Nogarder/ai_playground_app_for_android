package com.aiplayground.host.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aiplayground.host.prompts.PromptDocument
import com.aiplayground.host.prompts.PromptLibraryStore
import com.aiplayground.host.runtime.HostRuntime

/**
 * Local prompt library and text editor: new/rename/duplicate/delete/save plus
 * built-in starter templates. All content stays in the app's private files.
 */
@Composable
fun PromptLibraryScreen(
    runtime: HostRuntime,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var docs by remember { mutableStateOf(runtime.promptLibrary.list()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<PromptDocument?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<PromptDocument?>(null) }
    var batchMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmBatchDelete by remember { mutableStateOf(false) }

    fun reload() {
        docs = runtime.promptLibrary.list()
        if (batchMode) {
            val validIds = docs.mapTo(HashSet()) { it.id }
            selectedIds = selectedIds.intersect(validIds)
        }
    }

    fun openDoc(doc: PromptDocument) {
        editingId = doc.id
        title = doc.title
        content = doc.content
        error = null
    }

    fun closeEditor() {
        editingId = null
        error = null
        reload()
    }

    fun toast(message: String) {
        showToast(context, message)
    }

    val editing = editingId?.let { id -> docs.firstOrNull { it.id == id } }
    val selectedDocs = docs.filter { it.id in selectedIds }
    val allSelected = docs.isNotEmpty() && selectedDocs.size == docs.size

    fun exitBatch() {
        batchMode = false
        selectedIds = emptySet()
        error = null
    }

    fun duplicateSelected() {
        val targets = selectedDocs
        if (targets.isEmpty()) return
        runCatching {
            runtime.promptLibrary.duplicateAll(targets.map { it.id })
        }.onSuccess { copies ->
            reload()
            exitBatch()
            toast("已批量复制 ${copies.size} 条提示词")
        }.onFailure {
            error = it.message ?: "批量复制失败"
            toast(error ?: "批量复制失败")
        }
    }

    val listScrollState = rememberScrollState()
    val editorScrollState = rememberScrollState()
    BackHandler {
        // The editor is an inner page: both the system back gesture and the
        // visible back button return to the library list, preserving its scroll.
        when {
            editing != null -> closeEditor()
            batchMode -> exitBatch()
            else -> onBack()
        }
    }
    if (editingId == null || editing == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .verticalScroll(listScrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("prompt_library_screen"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { if (batchMode) exitBatch() else onBack() },
                    modifier = Modifier.testTag("prompt_library_back"),
                ) { Text("← 返回") }
                Spacer(modifier = Modifier.width(8.dp))
                Text("提示词库", style = MaterialTheme.typography.titleLarge)
            }
            Text(
                "提前写好应用创建提示词并保存。连接 Agent 时可选择“握手后自动提供提示词”；也可点“批量管理”多选复制或删除本地提示词。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            if (!batchMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            runCatching { runtime.promptLibrary.create() }
                                .onSuccess { doc ->
                                    reload()
                                    openDoc(doc)
                                }
                                .onFailure { toast(it.message ?: "新建提示词失败") }
                        },
                        modifier = Modifier.weight(1f).testTag("prompt_new"),
                    ) { Text("新建提示词") }
                    if (docs.isNotEmpty()) {
                        OutlinedButton(
                            onClick = {
                                batchMode = true
                                selectedIds = emptySet()
                                error = null
                            },
                            modifier = Modifier.weight(1f).testTag("prompt_batch_manage"),
                        ) { Text("批量管理") }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            selectedIds = if (allSelected) emptySet() else docs.mapTo(LinkedHashSet()) { it.id }
                        },
                        modifier = Modifier.weight(1f).testTag("prompt_batch_select_all"),
                    ) { Text(if (allSelected) "取消全选" else "全选") }
                    Button(
                        onClick = { exitBatch() },
                        modifier = Modifier.weight(1f).testTag("prompt_batch_done"),
                    ) { Text("完成") }
                }
                Card(modifier = Modifier.fillMaxWidth().testTag("prompt_batch_toolbar")) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "已选择 ${selectedDocs.size} 条，共 ${docs.size} 条",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.testTag("prompt_batch_count"),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { duplicateSelected() },
                                enabled = selectedDocs.isNotEmpty(),
                                modifier = Modifier.weight(1f).testTag("prompt_batch_duplicate"),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) { Text("批量复制（${selectedDocs.size}）", maxLines = 1) }
                            Button(
                                onClick = { confirmBatchDelete = true },
                                enabled = selectedDocs.isNotEmpty(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                modifier = Modifier.weight(1f).testTag("prompt_batch_delete"),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) { Text("批量删除（${selectedDocs.size}）", maxLines = 1) }
                        }
                    }
                }
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (docs.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "提示词库为空。点“新建提示词”开始写。",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                docs.forEach { doc ->
                    val selected = batchMode && doc.id in selectedIds
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (batchMode) {
                                    selectedIds = if (doc.id in selectedIds) selectedIds - doc.id else selectedIds + doc.id
                                } else {
                                    openDoc(doc)
                                }
                            }
                            .testTag("prompt_card_${doc.id}"),
                        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (batchMode) {
                                    Checkbox(
                                        checked = selected,
                                        onCheckedChange = { checked ->
                                            selectedIds = if (checked) selectedIds + doc.id else selectedIds - doc.id
                                        },
                                        modifier = Modifier.testTag("prompt_select_${doc.id}"),
                                    )
                                }
                                Text(
                                    doc.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                doc.content.lineSequence().firstOrNull().orEmpty().ifBlank { "（空提示词）" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!batchMode) {
                                // Four equal-width actions share one compact row; each keeps
                                // its own semantic tag and color so all remain reachable.
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PromptActionButton(
                                        label = "编辑",
                                        onClick = { openDoc(doc) },
                                        modifier = Modifier.weight(1f).testTag("prompt_edit_${doc.id}"),
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.38f),
                                    )
                                    PromptActionButton(
                                        label = "复制",
                                        onClick = {
                                            runCatching { runtime.promptLibrary.duplicate(doc.id) }
                                                .onSuccess {
                                                    reload()
                                                    // Stay on the library list after duplicating; only the
                                                    // explicit 编辑 action opens the editor.
                                                    toast("已复制为新提示词")
                                                }
                                                .onFailure { toast(it.message ?: "复制失败") }
                                        },
                                        modifier = Modifier.weight(1f).testTag("prompt_duplicate_${doc.id}"),
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.32f),
                                    )
                                    PromptActionButton(
                                        label = "重命名",
                                        onClick = {
                                            renameTarget = doc
                                            renameDraft = doc.title
                                        },
                                        modifier = Modifier.weight(1f).testTag("prompt_rename_${doc.id}"),
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        borderColor = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                    PromptActionButton(
                                        label = "删除",
                                        onClick = { deleteTarget = doc },
                                        modifier = Modifier.weight(1f).testTag("prompt_delete_${doc.id}"),
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                        borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .verticalScroll(editorScrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("prompt_editor_screen"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { closeEditor() }, modifier = Modifier.testTag("prompt_editor_back")) {
                    Text("← 返回列表")
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text("编辑提示词", style = MaterialTheme.typography.titleLarge)
            }
            OutlinedTextField(
                value = title,
                onValueChange = { value ->
                    title = value.replace("\n", " ").take(PromptLibraryStore.MAX_TITLE_CHARS)
                    error = null
                },
                label = { Text("标题（最多 ${PromptLibraryStore.MAX_TITLE_CHARS} 字）") },
                singleLine = true,
                isError = error != null,
                modifier = Modifier.fillMaxWidth().testTag("prompt_title_field"),
            )
            OutlinedTextField(
                value = content,
                onValueChange = { value ->
                    content = value.take(PromptLibraryStore.MAX_CONTENT_CHARS)
                    error = null
                },
                label = { Text("提示词内容") },
                placeholder = { Text("例如：创建一个应用，内容是鹈鹕骑自行车。") },
                supportingText = {
                    Text("${content.length} / ${PromptLibraryStore.MAX_CONTENT_CHARS} 字符 · 修改标题即重命名，保存后立即生效")
                },
                isError = error != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 280.dp).testTag("prompt_content_field"),
            )
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    val targetId = editingId ?: return@Button
                    runCatching { runtime.promptLibrary.update(targetId, title, content) }
                        .onSuccess { saved ->
                            reload()
                            title = saved.title
                            content = saved.content
                            error = null
                            toast("已保存提示词")
                        }
                        .onFailure {
                            error = it.message ?: "保存失败"
                            toast(error ?: "保存失败")
                        }
                },
                modifier = Modifier.fillMaxWidth().testTag("prompt_save"),
            ) { Text("保存") }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val targetId = editingId ?: return@OutlinedButton
                        runCatching {
                            runtime.promptLibrary.update(targetId, title, content)
                            runtime.promptLibrary.duplicate(targetId)
                        }.onSuccess { copy ->
                            reload()
                            openDoc(copy)
                            toast("已复制为新文档，可继续编辑")
                        }.onFailure {
                            error = it.message ?: "复制失败"
                            toast(error ?: "复制失败")
                        }
                    },
                    modifier = Modifier.weight(1f).testTag("prompt_duplicate"),
                ) { Text("复制为新文档") }
                OutlinedButton(
                    onClick = {
                        val targetId = editingId
                        deleteTarget = targetId?.let { id -> docs.firstOrNull { it.id == id } }
                    },
                    modifier = Modifier.weight(1f).testTag("prompt_delete"),
                ) { Text("删除此提示词") }
            }
            Text(
                "提示词只保存在本机应用私有存储中，作为连接 Agent 时可选的自动提示词来源，不会自动发送给 Agent，除非你在连接选项中开启并选择它。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名提示词") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it.replace("\n", " ").take(PromptLibraryStore.MAX_TITLE_CHARS) },
                        label = { Text("新标题") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("prompt_rename_field"),
                    )
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        runCatching { runtime.promptLibrary.rename(target.id, renameDraft) }
                            .onSuccess {
                                renameTarget = null
                                error = null
                                reload()
                                toast("已重命名")
                            }
                            .onFailure { error = it.message ?: "重命名失败" }
                    },
                    modifier = Modifier.testTag("prompt_rename_confirm"),
                ) { Text("保存名称") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null; error = null }) { Text("取消") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除提示词？") },
            text = { Text("将永久删除提示词「${target.title}」。这是本地提示词库文档，不会删除任何应用。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        runCatching { runtime.promptLibrary.delete(target.id) }
                            .onSuccess {
                                deleteTarget = null
                                if (editingId == target.id) editingId = null
                                reload()
                                toast("已删除提示词")
                            }
                            .onFailure { error = it.message ?: "删除失败" }
                    },
                    modifier = Modifier.testTag("prompt_delete_confirm"),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }

    if (confirmBatchDelete) {
        val targets = docs.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text("删除 ${targets.size} 条提示词？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val preview = targets.take(3).joinToString("、") { "「${promptTitlePreview(it.title)}」" } +
                        if (targets.size > 3) " 等" else ""
                    Text("将永久删除所选提示词：$preview。")
                    Text("这是本地提示词库文档，不会删除任何应用，且删除后无法恢复。")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        runCatching { runtime.promptLibrary.deleteAll(targets.map { it.id }) }
                            .onSuccess { removed ->
                                confirmBatchDelete = false
                                editingId = null
                                reload()
                                exitBatch()
                                toast("已删除 $removed 条提示词")
                            }
                            .onFailure {
                                confirmBatchDelete = false
                                error = it.message ?: "批量删除失败"
                                toast(error ?: "批量删除失败")
                            }
                    },
                    modifier = Modifier.testTag("prompt_batch_delete_confirm"),
                ) { Text("删除所选") }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmBatchDelete = false },
                    modifier = Modifier.testTag("prompt_batch_delete_cancel"),
                ) { Text("取消") }
            },
        )
    }
}

private fun promptTitlePreview(title: String, maxCodePoints: Int = 20): String {
    if (title.codePointCount(0, title.length) <= maxCodePoints) return title
    return title.substring(0, title.offsetByCodePoints(0, maxCodePoints)) + "…"
}

/**
 * Small tonal action with a border and filled container so prompt-card actions
 * are visually distinct from plain text links while staying compact in the
 * four-button row.
 */
@Composable
private fun PromptActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 38.dp),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 1.dp,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}
