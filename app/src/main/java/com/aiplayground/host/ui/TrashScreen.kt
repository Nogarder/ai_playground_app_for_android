package com.aiplayground.host.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import com.aiplayground.host.runtime.HostRuntime
import com.aiplayground.host.workspace.TrashEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Trash (7-day soft-delete recovery). Restoring brings back the original appId
 * and code files; WebView local data/consents were cleared at deletion time.
 */
@Composable
fun TrashScreen(runtime: HostRuntime, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<TrashEntry>>(emptyList()) }
    var refresh by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var confirmEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) {
        entries = withContext(Dispatchers.IO) {
            runCatching { runtime.workspace.listTrash().trash }.getOrDefault(emptyList())
        }
    }
    fun restore(entry: TrashEntry) {
        scope.launch {
            busy = true
            val failure = withContext(Dispatchers.IO) {
                runCatching { runtime.workspace.restoreTrash(entry.trashId) }.exceptionOrNull()
            }
            busy = false
            if (failure != null) {
                showToast(context, failure.message ?: "恢复应用失败")
            } else {
                showToast(context, "已恢复「${entry.name}」")
                refresh += 1
            }
        }
    }
    fun emptyTrash() {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching { runtime.workspace.emptyTrash() }
            }
            busy = false
            result.onSuccess { count ->
                showToast(context, "已清空回收站（$count 项）")
                refresh += 1
            }.onFailure { showToast(context, it.message ?: "清空回收站失败") }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("trash_screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Spacer(modifier = Modifier.width(8.dp))
            Text("回收站", style = MaterialTheme.typography.titleLarge)
        }
        Text(
            "删除的用户应用会保留 7 天；恢复后使用原应用 ID、代码文件及分类/标签/喜好，但删除时已清理的 WebView 本地数据不会恢复。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
        if (entries.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "回收站是空的。",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(18.dp),
                )
            }
        } else {
            entries.forEach { entry ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(entry.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "应用 ID：${entry.appId} · 修订号 ${entry.revision}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            "删除时间：${entry.deletedAt.replace('T', ' ').removeSuffix("Z")} · 保留至：${entry.expiresAt.replace('T', ' ').removeSuffix("Z")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            "大小：${formatBytes(entry.sizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        OutlinedButton(
                            onClick = { restore(entry) },
                            enabled = !busy,
                            modifier = Modifier.testTag("trash_restore_${entry.trashId}"),
                        ) { Text("恢复应用") }
                    }
                }
            }
            OutlinedButton(
                onClick = { confirmEmpty = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("trash_empty"),
            ) { Text("清空回收站") }
        }
        if (confirmEmpty) {
            AlertDialog(
                onDismissRequest = { if (!busy) confirmEmpty = false },
                title = { Text("清空回收站？") },
                text = { Text("将永久删除回收站中的全部应用文件与元数据，无法恢复。") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmEmpty = false
                            emptyTrash()
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("confirm_empty_trash"),
                    ) { Text("永久删除") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { confirmEmpty = false },
                        enabled = !busy,
                        modifier = Modifier.testTag("cancel_empty_trash"),
                    ) { Text("取消") }
                },
            )
        }
    }
}
