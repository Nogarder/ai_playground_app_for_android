package com.aiplayground.host.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class TutorialDemo(
    val title: String,
    val description: String,
    val prompt: String,
    val expected: String,
)

private val tutorialDemos = listOf(
    TutorialDemo(
        title = "演示案例 1 · 3D 物理沙盒",
        description = "体验 3D 渲染、固定步长物理与触控交互。",
        prompt = "做一个 3D 物理沙盒应用：可以拖拽和抛掷彩色方块，方块之间有碰撞，有重力和地面，画面简洁。请使用 physics-3d 模板，并把应用说明、分类、标签和缩略图补充完整。",
        expected = "完成后首页会出现“重力沙盒”卡片；点开可拖动方块，AI 浮标仍在，可让 Agent 截图或修改后重载。",
    ),
    TutorialDemo(
        title = "演示案例 2 · 相机取色器",
        description = "体验相机权限、实时预览与画面取色。",
        prompt = "做一个相机取色器：全屏显示后置相机预览，点按画面任意位置读取该点颜色并显示 HEX 与 RGB 色值，可一键复制色值。请申请 camera 权限，并正确处理用户拒绝权限的提示。",
        expected = "首次打开会弹出相机授权确认；允许后出现相机预览，点按可看到色值；若拒绝，应看到说明和重试按钮而不是白屏。",
    ),
    TutorialDemo(
        title = "演示案例 3 · 番茄钟与待办清单",
        description = "体验纯 Web 应用、本地存储与无额外权限的场景。",
        prompt = "做一个番茄钟与待办清单应用：支持 25 分钟专注计时、5 分钟休息计时、任务新增/完成/删除，并用 localStorage 保存任务和计时设置；界面适配手机深色模式，不需要任何额外权限。",
        expected = "打开后可以添加待办并启动计时；退出再打开应用，待办和设置仍在；列表卡片会显示你的应用说明、分类与标签。",
    ),
)

@Composable
fun TutorialScreen(
    onBack: () -> Unit,
    onOpenConnection: () -> Unit,
) {
    val context = LocalContext.current
    fun copyPrompt(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AI Playground 示例指令", text))
        Toast.makeText(context, "示例指令已复制，可粘贴给 Agent", Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("tutorial_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Spacer(modifier = Modifier.width(8.dp))
            Text("新手教程", style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("tutorial_title"))
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI Playground 是什么？", style = MaterialTheme.typography.titleMedium)
                Text(
                    "它是在这台手机上运行 AI 生成小应用的“工作台”。Agent 通过同一个 Wi-Fi 连接这台手机，帮你创建、修改和删除应用；你只需要把连接页显示的一句话发给它，然后在手机上授权和体验应用。应用数据和 Agent 的凭据都只保存在本机。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Phase 1 仅支持本地（WLAN）连接，不提供远程访问；本指南中的“Agent”可以是 DeepSeek Harness 或任何支持 HTTP 的电脑端 AI 助手。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("第 1 步：开启连接", style = MaterialTheme.typography.titleMedium)
                TutorialStep("1", "让手机和电脑连接到同一个 Wi-Fi（或手机热点）。")
                TutorialStep("2", "点首页“开启连接”，确认使用本地连接（WLAN），再点“开始连接”打开连接窗口。")
                TutorialStep("3", "连接窗口会显示一句给 Agent 的提示词和 6 位验证码，有效期 10 分钟；倒计时结束会自动关闭，请重新生成。")
                Button(
                    onClick = onOpenConnection,
                    modifier = Modifier.testTag("tutorial_open_connection"),
                ) { Text("去开启连接") }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("第 2 步：把一句话发给 Agent", style = MaterialTheme.typography.titleMedium)
                TutorialStep("1", "连接页会显示一句加粗的话，例如“尝试连接 http://192.168.1.36:8765，口令 574969”（实际地址和口令以你的手机屏幕为准）。点“复制这段话发给 Agent”。")
                TutorialStep("2", "把这句话粘贴到 Agent 的对话框里并发送。Agent 会自动访问这个地址，看到握手说明并完成连接。你不需要解释地址、端口、接口或协议，也不需要修改这句话。")
                TutorialStep("3", "当连接页显示“已连接 Agent”就成功了，之后可以直接对 Agent 说想做什么应用（下方有示例）。如果 Agent 说验证码错误或过期，把连接页最新显示的 6 位数字告诉它，或点“重新生成验证码”后再复制发送。")
                TutorialStep("4", "如果 Agent 开始搜索网页或猜测接口，请告诉它：“直接访问我给你的地址，按页面上的握手说明操作，不要搜索网页。”通常不需要安装插件、shell 或 USB 调试；不要把验证码发给不可信的人。")
                TutorialStep("5", "如果想限制 Agent 能做什么，到“设置 → Agent 操作范围”关闭不需要的权限（例如禁止修改/删除已有应用）。")
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().testTag("tutorial_network_permission"),
                ) {
                    Text(
                        "重要：如果电脑上的 Agent 界面在你发送连接提示词后询问“是否允许网络连接”，请点“允许”。这是 Agent 访问你刚给出的手机地址所必需的；它只会连接你的手机。不允许的话 Agent 就连接不上。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth().testTag("tutorial_connection_demo")) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("连接演示（示例）", style = MaterialTheme.typography.titleMedium)
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "你：尝试连接 http://192.168.1.23:8765，口令 392847\n" +
                            "Agent：已连接 AI Playground，已读取使用手册。你想让我做什么应用？\n" +
                            "你：新建一个 app，内容为鹈鹕骑自行车",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
                Text(
                    "注意：上面的地址和 6 位口令只是示例，实际内容以连接页显示的为准。正常流程只需复制连接页那句话，不需要把其他信息交给 Agent。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("第 3 步：让 Agent 创建并打开应用", style = MaterialTheme.typography.titleMedium)
                TutorialStep("1", "用自然语言告诉 Agent 你想做什么；可以先用下方“演示案例”的指令试一试。")
                TutorialStep("2", "Agent 会创建应用、写代码、启动并检查日志/截图。完成后首页“我的应用”出现卡片，点卡片即可直接打开。")
                TutorialStep("3", "应用运行时左上角有 AI 浮标；点开抽屉可以查看连接状态、日志摘要、重载或停止应用。")
                TutorialStep("4", "回到首页后可以点“详情”查看说明、能力授权、分类/标签编辑、喜好、导出/删除等操作。")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("管理应用", style = MaterialTheme.typography.titleMedium)
                TutorialStep("1", "首页可按“分类/标签/喜好”组合筛选；全选只针对当前筛选结果。")
                TutorialStep("2", "详情页可编辑分类/标签（你的自定义优先于 Agent 写入的默认值）、设为喜好、导出为 ZIP、分享给其他应用或删除应用。")
                TutorialStep("3", "首页点“导入应用”可从手机文件中选择 ZIP；在其他应用里把 ZIP 分享给 AI Playground 也会自动导入为新应用。")
                TutorialStep("4", "Agent 也可以创建和删除应用（受设置中的“Agent 操作范围”控制）；模板/演示资源只对 Agent 只读可见，不会出现在你的启动器，也不能被 Agent 修改或删除。")
                TutorialStep("5", "删除应用会永久移除文件和本地数据，无法恢复；重要应用请先“分享/导出”备份。")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("演示案例（复制指令给 Agent）", style = MaterialTheme.typography.titleMedium)
                Text(
                    "下面三个案例分别覆盖 3D 物理、相机权限和纯 Web 本地存储，适合第一次上手。每个案例都会让 Agent 设置说明、分类、标签与缩略图。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }

        tutorialDemos.forEachIndexed { index, demo ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(demo.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(demo.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = demo.prompt,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp).testTag("tutorial_prompt_$index"),
                        )
                    }
                    Text("预期效果：${demo.expected}", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { copyPrompt(demo.prompt) },
                        modifier = Modifier.testTag("tutorial_copy_$index"),
                    ) { Text("复制示例指令") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("常见问题", style = MaterialTheme.typography.titleMedium)
                TutorialStep("Q", "Agent 连不上？确认手机和电脑在同一个 Wi-Fi、手机仍停在连接页，并给它复制最新的那句话（重新生成验证码后要重新复制）；公司或校园 Wi-Fi 可能隔离设备，可改用手机热点。")
                TutorialStep("Q", "Agent 去搜索网页、猜接口或反复失败？直接告诉它：“不要搜索网页；访问我给你的地址的首页，按页面的握手说明操作。”连接页不需要你解释地址或接口。")
                TutorialStep("Q", "在电脑端 Agent 里连接时，它问“是否允许网络连接”，可以允许吗？可以，请点“允许”。这是 Agent 访问你刚发给它的手机地址所必需的；如果拒绝，它就无法连接手机。")
                TutorialStep("Q", "应用黑屏或打不开？先看详情页是否提示“需要修复”，再让 Agent 用文件 API 修 app.json 或入口文件；相机黑屏时检查镜头是否被遮挡。")
                TutorialStep("Q", "如何备份或迁移应用？在应用详情点“导出 ZIP”保存文件，之后用首页“导入应用”或从其他应用分享 ZIP 导入；导入会得到新的应用，原应用不受影响。")
                TutorialStep("Q", "Agent 能看到或修改哪些应用？默认拥有完整操作范围；可在设置里关闭“查看所有应用”（改为指定应用）、创建新应用、修改/删除已有应用、运行和控制应用等许可，立即生效。")
                TutorialStep("Q", "模板/演示为什么在首页看不到？它们是 Agent 专属只读资源，只在 Agent 的模板目录中可见，用于复制创建你自己的应用；用户启动器不会显示，Agent 也不能修改或删除。")
                TutorialStep("Q", "如何断开连接？在连接页底部点“关闭连接”；断开后 Agent 的长 key 立即失效，本地应用文件仍保留。")
            }
        }
        Spacer(modifier = Modifier.padding(bottom = 8.dp))
    }
}

@Composable
private fun TutorialStep(marker: String, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = if (marker == "Q") "•" else marker,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
        )
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
