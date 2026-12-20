package com.aiplayground.host.core

/**
 * Connection onboarding text. The clipboard prompt is intentionally one short
 * sentence: the Agent opens the given base URL, reads the public root guide
 * (handshake instructions), and completes the handshake on its own.
 */
object ConnectionPromptBuilder {
    /**
     * One-sentence prompt for the Agent. With remote access enabled the public
     * direct URL is preferred (reachable from cloud Agents too); the LAN URL is
     * still mentioned as an alternative when both are active. Local-only
     * connections keep the exact Phase 1 sentence.
     */
    fun buildShort(
        lanUrls: List<String>,
        code: String,
        directUrls: List<String> = emptyList(),
        relayActive: Boolean = false,
    ): String {
        val lan = lanUrls.firstOrNull()?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val direct = directUrls.firstOrNull()?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        return when {
            direct != null && lan != null -> "尝试连接 $direct（同一 Wi-Fi 也可试 $lan），口令 $code"
            direct != null -> "尝试连接 $direct，口令 $code"
            lan != null -> "尝试连接 $lan，口令 $code"
            relayActive -> "尝试经中转接入信息连接手机上的 AI Playground，口令 $code"
            else -> "尝试连接手机上的 AI Playground，口令 $code"
        }
    }

    /**
     * Public instructions served at GET / and GET /api/v1. Contains no token,
     * verification code or ticket; embeds the current request base URL so the
     * Agent does not need to understand placeholders.
     */
    fun rootGuide(baseUrl: String, gatewayQuery: String? = null): String {
        val base = baseUrl.trimEnd('/')
        val query = gatewayQuery?.trim()?.removePrefix("?")?.takeIf { it.isNotEmpty() }
        // Insert API paths before a fixed gateway query (e.g. ?sharecode=...).
        fun endpoint(path: String): String = if (query == null) "$base$path" else "$base$path?$query"
        val handshakeUrl = endpoint("/api/v1/handshake")
        val fileGuideUrl = endpoint("/api/v1/file-guide")
        val bootstrapUrl = endpoint("/api/v1/bootstrap")
        return """
            # AI Playground — 连接说明

            现在就在当前地址完成连接：不要搜索网页，不要扫描其他端口，也不需要安装插件或命令行工具。

            ## 1. 用手机上的 6 位口令握手

            向 `$handshakeUrl` 发送 POST，`Content-Type: application/json`：

            ```json
            {"protocolVersion":1,"code":"<手机连接页显示的6位口令>","client":{"name":"<你的名称>"}}
            ```

            - 口令是用户消息里的 6 位数字（连接页按“123 456”显示时去掉空格）。不要猜测口令；错误或过期时请向用户索要连接页最新的 6 位口令，5 次错误会关闭窗口。
            - 成功后响应 JSON 含 `token`（本次连接的长 key）、`manual`（完整手册）、`toolSpecUrl` 和 `fileGuideUrl`。后续请求都加请求头 `Authorization: Bearer <token>`。
            - `token` 只用于本次连接，不要打印、分享或写入公开位置；不要用同一口令反复握手（已有客户端会返回 409）。
            - 如果用户的电脑端 Agent 界面询问是否允许网络连接，请提醒用户选择“允许”；它需要联网访问这台手机的地址，否则无法连接。
            - 如果用户给出了多个地址或同时提供了中转接入信息：默认按本地（WLAN）→ 中转 → 公网隧道顺序尝试；中转请求需使用中转宿主提供的基地址和 `X-PG-Relay-Key` 请求头。若中转基地址带固定网关查询参数（如 `?sharecode=...`），每个 API 请求都要把路径插在 `?` 前并保留同一查询（上面的握手地址已按此生成；追加参数用 `&`）。用户手动指定仅用某一种时，只使用该路径；不要猜测其他地址或扫描端口。

            ## 2. 立即开始工作

            - 握手响应已包含手册，无需先下载；没有 shell/本地文件工具时读取公开的 `GET $fileGuideUrl`，改用纯 HTTP 文件 API。
            - 常用接口：`GET /api/v1/templates` 选模板；`POST /api/v1/apps`（JSON 例：`{"name":"我的应用","template":"blank"}`）创建应用；用文件 API 写入页面后，`POST /api/v1/apps/{appId}/run?waitForForegroundMs=5000` 启动；`GET /api/v1/apps/{appId}/logs` 与 `/screenshot` 检查结果。
            - 模板/演示是 Agent 专属只读资源，不显示在用户启动器，不能修改或删除；只能先用 `create_app` 复制成新应用再编辑。删除用户应用用 `DELETE /api/v1/apps/{appId}`（用户许可受限时返回 403 `agent_scope_denied`，模板返回 403 `template_read_only`）。
            - 如果用户限制了 Agent 操作范围或出现 403/404，不要循环重试；请用户查看手机“设置 → Agent 操作范围”，或按错误 `hint` 处理。
            - 需要手机前台的应用操作若返回 409 `host_not_foreground`/`runtime_not_visible`，请用户解锁并把 AI Playground 切回前台，再按 `details.retryAfterMs` 重试。

            ## 3. 完成后

            把结果告诉用户，不要关闭或重置手机连接。更完整的内容见握手响应中的 `manual` 与公开的 `GET $bootstrapUrl`。
        """.trimIndent()
    }
}
