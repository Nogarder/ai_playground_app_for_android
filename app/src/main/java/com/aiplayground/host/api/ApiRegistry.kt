package com.aiplayground.host.api

import com.aiplayground.host.core.ApiContract
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * One Agent-facing API tool (contract section 6). Metadata here is the single
 * source for GET /api/v1/agent-tools, generated docs tables and registry tests.
 */
data class ToolDefinition(
    val name: String,
    val title: String,
    val description: String,
    val method: String,
    val path: String,
    val pathParams: Map<String, JsonObject> = emptyMap(),
    val queryParams: Map<String, JsonObject> = emptyMap(),
    val bodySchema: JsonObject? = null,
    val resultKind: String,
    val resultMimeTypes: List<String>? = null,
    val resultVariants: List<String>? = null,
    val foregroundTool: Boolean = false,
)

/** JSON Schema subset builders for Tool Spec params (contract 6.1). */
internal object ToolSchemas {
    const val REL_PATH_PATTERN =
        "^(?!/)(?!(?:.*/)?\\.\\.?(?:/|$))(?!.*//)(?!.*\\\\)(?!.*[\\u0000-\\u001F\\u007F])[^/\\u0000-\\u001F\\u007F\\\\]+(?:/[^/\\u0000-\\u001F\\u007F\\\\]+)*$"
    const val CREATE_NAME_PATTERN = "^(?!.*[\\u0000-\\u001F\\u007F]).*\\S.*$"
    const val SHA256_PATTERN = "^[0-9a-fA-F]{64}$"
    const val BASE64_PATTERN = "^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$"

    fun string(
        description: String? = null,
        pattern: String? = null,
        minLength: Int? = null,
        maxLength: Int? = null,
        enumValues: List<String>? = null,
        default: String? = null,
    ): JsonObject = buildJsonObject {
        put("type", "string")
        if (description != null) put("description", description)
        if (minLength != null) put("minLength", minLength)
        if (maxLength != null) put("maxLength", maxLength)
        if (pattern != null) put("pattern", pattern)
        if (enumValues != null) {
            putJsonArray("enum") { enumValues.forEach { add(JsonPrimitive(it)) } }
        }
        if (default != null) put("default", default)
    }

    fun integer(
        description: String? = null,
        minimum: Int? = null,
        maximum: Int? = null,
        default: Int? = null,
    ): JsonObject = buildJsonObject {
        put("type", "integer")
        if (description != null) put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
        if (default != null) put("default", default)
    }

    fun bool(description: String? = null, default: Boolean? = null): JsonObject = buildJsonObject {
        put("type", "boolean")
        if (description != null) put("description", description)
        if (default != null) put("default", default)
    }

    fun obj(
        description: String? = null,
        required: List<String> = emptyList(),
        properties: List<Pair<String, JsonObject>> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        if (description != null) put("description", description)
        put("additionalProperties", false)
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
        if (properties.isNotEmpty()) {
            putJsonObject("properties") {
                properties.forEach { (name, schema) -> put(name, schema) }
            }
        }
    }
}

/**
 * Tool catalog (34 tools, fixed order): Phase 1 (27) plus Phase 2 P2-06
 * snapshot/trash/clear-data/file-search tools (contract 2.0.0). Any change here must
 * update docs/API_CONTRACT.md section 6.2, the API router and tests together.
 */
object ApiRegistry {
    private val appId: Map<String, JsonObject> =
        mapOf("appId" to ToolSchemas.string(description = "应用 ID（来自 POST /apps 或 GET /apps）。"))
    private val topicId: Map<String, JsonObject> =
        mapOf("topicId" to ToolSchemas.string(description = "手册主题 ID（来自 GET /manual/topics）。"))
    private val snapshotId: Map<String, JsonObject> =
        mapOf("snapshotId" to ToolSchemas.string(description = "快照 ID（来自 GET /apps/{appId}/snapshots）。", minLength = 1, maxLength = 64))
    private val trashId: Map<String, JsonObject> =
        mapOf("trashId" to ToolSchemas.string(description = "回收站条目 ID（来自 GET /trash）。", minLength = 1, maxLength = 64))

    private val waitForForeground: JsonObject = ToolSchemas.integer(
        description = "等待宿主回到前台的最长毫秒数（0–30000）；实际等待取该值与当前 foregroundWaitMs 的较小值。",
        minimum = 0,
        maximum = 30_000,
    )

    private val expectedShaQuery = ToolSchemas.string(
        description = "期望的当前完整文件 SHA-256（64 位十六进制，大小写不敏感）；不符返回冲突。",
        pattern = ToolSchemas.SHA256_PATTERN,
    )
    private val expectedRevisionQuery = ToolSchemas.integer(
        description = "期望的当前应用 revision；不符返回冲突。",
        minimum = 0,
    )

    private val pathProperty = ToolSchemas.string(
        description = "应用内相对 POSIX 路径（如 index.html、src/app.js）。",
        minLength = 1,
        maxLength = 1024,
        pattern = ToolSchemas.REL_PATH_PATTERN,
    )
    private val createAppBody = ToolSchemas.obj(
        required = listOf("name"),
        properties = listOf(
            "name" to ToolSchemas.string(
                description = "显示名；宿主去除首尾空白后须为 1–32 个 Unicode 码点且不含控制字符。",
                minLength = 1,
                pattern = ToolSchemas.CREATE_NAME_PATTERN,
            ),
            "template" to ToolSchemas.string(
                description = "模板 ID；默认 blank。",
                enumValues = ApiContract.TEMPLATE_IDS,
                default = "blank",
            ),
            "creationPrompt" to ToolSchemas.string(
                description = "创建这个应用使用的提示词（1–${ApiContract.MAX_CREATION_PROMPT_CHARS} 码点）。创建应用时必须根据用户需求自行整理并简要提供，保存后显示在手机的应用信息页；不要包含密钥、验证码或票据。空字符串视为未提供。",
                maxLength = ApiContract.MAX_CREATION_PROMPT_CHARS,
            ),
        ),
    )

    private val writeFileBase64Body = ToolSchemas.obj(
        required = listOf("path", "contentBase64"),
        properties = listOf(
            "path" to pathProperty,
            "contentBase64" to ToolSchemas.string(
                description = "标准 RFC 4648 Base64；可为空字符串；解码后不超过 32 MiB。",
                pattern = ToolSchemas.BASE64_PATTERN,
            ),
            "createParents" to ToolSchemas.bool(description = "自动创建父目录；默认 true。", default = true),
            "expectedSha256" to expectedShaForBody(),
            "expectedRevision" to expectedRevisionForBody(),
        ),
    )

    private val patchFileBody = ToolSchemas.obj(
        required = listOf("path", "oldText", "newText"),
        properties = listOf(
            "path" to pathProperty,
            "oldText" to ToolSchemas.string(description = "要替换的 UTF-8 精确文本，不能为空。", minLength = 1),
            "newText" to ToolSchemas.string(description = "替换后的 UTF-8 文本，可以为空字符串。"),
            "replaceAll" to ToolSchemas.bool(description = "是否替换全部匹配；默认 false（必须恰好匹配一次）。", default = false),
            "expectedSha256" to expectedShaForBody(),
            "expectedRevision" to expectedRevisionForBody(),
        ),
    )

    private val mkdirBody = ToolSchemas.obj(
        required = listOf("path"),
        properties = listOf(
            "path" to pathProperty,
            "expectedRevision" to expectedRevisionForBody(),
        ),
    )

    private val moveFileBody = ToolSchemas.obj(
        required = listOf("from", "to"),
        properties = listOf(
            "from" to pathProperty,
            "to" to pathProperty,
            "overwrite" to ToolSchemas.bool(description = "仅允许文件覆盖文件；默认 false。", default = false),
            "expectedSha256" to expectedShaForBody(),
            "expectedRevision" to expectedRevisionForBody(),
        ),
    )

    private val copyFileBody = ToolSchemas.obj(
        required = listOf("from", "to"),
        properties = listOf(
            "from" to pathProperty,
            "to" to pathProperty,
            "recursive" to ToolSchemas.bool(description = "复制非空目录时必须为 true；默认 false。", default = false),
            "overwrite" to ToolSchemas.bool(description = "仅允许文件覆盖文件；默认 false。", default = false),
            "expectedSha256" to expectedShaForBody(),
            "expectedRevision" to expectedRevisionForBody(),
        ),
    )

    private val evalBody = ToolSchemas.obj(
        required = listOf("code"),
        properties = listOf(
            "code" to ToolSchemas.string(description = "在应用主上下文执行的一小段 JavaScript。", minLength = 1),
            "timeoutMs" to ToolSchemas.integer(
                description = "超时毫秒数（200–10000，默认 2000）。",
                minimum = 200,
                maximum = 10_000,
                default = 2000,
            ),
        ),
    )

    private val createSnapshotBody = ToolSchemas.obj(
        description = "可选标签；请求体可为空对象或省略。",
        properties = listOf(
            "label" to ToolSchemas.string(
                description = "可选的快照标签，≤80 字符，不含控制字符。",
                maxLength = 80,
            ),
        ),
    )

    private fun expectedShaForBody(): JsonObject = ToolSchemas.string(
        description = "期望的当前文件 SHA-256（64 位十六进制）；新建文件时提供会冲突。",
        pattern = ToolSchemas.SHA256_PATTERN,
    )

    private fun expectedRevisionForBody(): JsonObject = ToolSchemas.integer(
        description = "期望的当前应用 revision。",
        minimum = 0,
    )

    private fun query(vararg pairs: Pair<String, JsonObject>): Map<String, JsonObject> = pairs.toMap()

    private val readFileMimeTypes = listOf(
        "text/html", "text/css", "text/javascript", "application/json", "image/svg+xml",
        "image/png", "image/jpeg", "image/webp", "image/gif", "application/wasm",
        "text/plain", "text/markdown", "application/xml", "font/woff2", "font/woff",
        "audio/mpeg", "audio/wav", "audio/ogg", "video/mp4", "video/webm",
        "application/octet-stream",
    )

    /** Fixed tool catalog in contract order (34 tools). */
    val tools: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = "get_info",
            title = "获取环境信息",
            description = "读取设备、WebView 能力、GPU、显示、当前运行时、限额与前台等待设置。开始工作或排查环境问题时先调用。",
            method = "GET",
            path = ApiPaths.INFO,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "get_manual",
            title = "读取使用手册",
            description = "读取与当前构建一致的 Manual 对象，包含 quickstart、userGuide、agentGuide 与主题目录。",
            method = "GET",
            path = ApiPaths.MANUAL,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "list_manual_topics",
            title = "列出手册主题",
            description = "列出手册主题的 id、标题与摘要，便于按需读取详细主题。",
            method = "GET",
            path = ApiPaths.MANUAL_TOPICS,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "read_manual_topic",
            title = "读取手册主题",
            description = "按 topicId 读取 Markdown 主题正文。",
            method = "GET",
            path = ApiPaths.MANUAL_TOPIC,
            pathParams = topicId,
            resultKind = "text",
            resultMimeTypes = listOf("text/markdown"),
        ),
        ToolDefinition(
            name = "list_templates",
            title = "列出应用模板",
            description = "列出 Agent 专属的模板/演示资源（blank、sensor、camera、physics-3d、audio）及其默认能力、入口、说明、分类和标签。它们 readOnly=true、userVisible=false、kind=template，不显示在用户启动器；Agent 不能修改或删除模板，只能通过 POST /apps 复制为可编辑的新应用。",
            method = "GET",
            path = ApiPaths.TEMPLATES,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "read_file_guide",
            title = "读取文件指南",
            description = "读取 L1 文件 API 精简指南（Markdown），适合没有 shell 或本地文件工具的 Agent。",
            method = "GET",
            path = ApiPaths.FILE_GUIDE,
            resultKind = "text",
            resultMimeTypes = listOf("text/markdown"),
        ),
        ToolDefinition(
            name = "list_apps",
            title = "列出应用",
            description = "列出 Agent 当前可见的用户应用摘要（id、名称、能力、revision、大小、更新时间）。用户的“Agent 操作范围”设置可能把可见范围限制为指定应用；隐藏或不存在应用返回 404 app_not_found。模板/演示不在本列表中，请用 list_templates 查看。",
            method = "GET",
            path = ApiPaths.APPS,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "create_app",
            title = "创建应用",
            description = "用名称和可选模板创建应用（模板默认 blank）。创建时应根据用户需求自行整理并提供 creationPrompt（创建这个应用使用的提示词，1–${ApiContract.MAX_CREATION_PROMPT_CHARS} 码点），手机应用信息页会展示；若握手响应带有 handshakePrompt，应将其作为用户需求并据此整理 creationPrompt。返回新 appId、规范化清单、revision=1、creationPrompt。模板自带默认缩略图 icon.png、说明、分类和标签；创建后请在 app.json 中提供应用专属的中文 description（1–2 句）、方形 PNG icon.png 缩略图（建议 96×96–256×256）、category（≤24 字）和 tags（1–4 个，最多 8 个，每个 ≤24 字），供手机启动器卡片显示与筛选。模板/演示是 Agent 专属只读资源，不可修改或删除；只能复制为应用后再编辑。若用户关闭“允许 Agent 创建新应用”，返回 403 agent_scope_denied。非幂等，重试可能创建重复应用。",
            method = "POST",
            path = ApiPaths.APPS,
            bodySchema = createAppBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "get_app",
            title = "读取应用详情",
            description = "读取应用的规范化清单、修订号与大小。入口文件不存在只会影响 run/reload，不在此报错。",
            method = "GET",
            path = ApiPaths.APP_DETAIL,
            pathParams = appId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "delete_app",
            title = "删除应用",
            description = "删除指定用户应用：停止活动会话、清理该应用的本地 WebView 存储与能力授权，并把应用移到回收站保留 7 天（期间可由 list_trash/restore_trash 或用户在手机恢复；恢复后为原 appId 及代码文件，不含 WebView 数据）。模板/演示资源只读，不能删除（403 template_read_only）；用户可在设置关闭“允许 Agent 修改/删除已有应用”（403 agent_scope_denied）；用户可见范围外的应用返回 404 app_not_found。成功返回 deleted=true、appId 与 trashId；过期或清空回收站后永久删除。",
            method = "DELETE",
            path = ApiPaths.APP_DETAIL,
            pathParams = appId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "list_files",
            title = "列出文件",
            description = "列出应用目录的直接子项；recursive=true 返回全部后代。path 省略/空字符串表示根目录；entries[].path 始终相对应用根目录。",
            method = "GET",
            path = ApiPaths.APP_FILES,
            pathParams = appId,
            queryParams = query(
                "path" to ToolSchemas.string(description = "目录路径；省略或空字符串表示应用根目录。", maxLength = 1024),
                "recursive" to ToolSchemas.bool(description = "是否递归列出全部后代；默认 false。", default = false),
            ),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "stat_file",
            title = "获取文件元数据",
            description = "读取单个文件或目录的元数据；文件包含 sha256，目录 sizeBytes=0 且无 sha256。path 必填且非空。",
            method = "GET",
            path = ApiPaths.APP_FILE_STAT,
            pathParams = appId,
            queryParams = query("path" to pathProperty),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "read_file",
            title = "读取文件内容",
            description = "读取文件原始字节；可用 offset/limit 分段。按响应 Content-Type 处理：图片/JSON/文本/二进制。不支持 HTTP Range。",
            method = "GET",
            path = ApiPaths.APP_FILE_CONTENT,
            pathParams = appId,
            queryParams = query(
                "path" to pathProperty,
                "offset" to ToolSchemas.integer(description = "起始字节偏移（≥0，默认 0）；超过文件末尾返回空正文。", minimum = 0),
                "limit" to ToolSchemas.integer(description = "最多读取字节数（≥1）；省略时读到文件末尾。", minimum = 1),
            ),
            resultKind = "text",
            resultMimeTypes = readFileMimeTypes,
            resultVariants = listOf("text", "json", "image"),
        ),
        ToolDefinition(
            name = "write_file",
            title = "写入文件（原始字节）",
            description = "用 PUT 的原始字节原子写入或覆盖文件。请求体不是 JSON（不要发送 JSON 包装）；path 必填。createParents 默认 true；可带 expectedSha256/expectedRevision 条件。",
            method = "PUT",
            path = ApiPaths.APP_FILE_CONTENT,
            pathParams = appId,
            queryParams = query(
                "path" to pathProperty,
                "createParents" to ToolSchemas.bool(description = "自动创建父目录；默认 true。", default = true),
                "expectedSha256" to expectedShaQuery,
                "expectedRevision" to expectedRevisionQuery,
            ),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "write_file_base64",
            title = "写入文件（JSON+Base64）",
            description = "用 JSON+Base64 原子写入或覆盖文件，供只能提交 JSON 的 L1 HTTP 工具使用。解码后上限 32 MiB；path=app.json 时校验清单。",
            method = "POST",
            path = ApiPaths.APP_FILE_WRITE,
            pathParams = appId,
            bodySchema = writeFileBase64Body,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "patch_file",
            title = "文本补丁",
            description = "按 UTF-8 精确文本替换；默认要求 oldText 恰好匹配一次，replaceAll=true 可全部替换。返回新元数据与 replacedCount；不产生部分修改。",
            method = "POST",
            path = ApiPaths.APP_FILE_PATCH,
            pathParams = appId,
            bodySchema = patchFileBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "make_directory",
            title = "创建目录",
            description = "递归创建目录；路径已是目录时成功返回当前元数据且不增加 revision；路径已有普通文件则冲突。",
            method = "POST",
            path = ApiPaths.APP_FILE_MKDIR,
            pathParams = appId,
            bodySchema = mkdirBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "move_file",
            title = "移动/重命名",
            description = "在应用内移动/重命名文件或目录。目标已存在且 overwrite 非 true 返回 file_exists；overwrite=true 仅允许文件覆盖文件；app.json 不可被移走。",
            method = "POST",
            path = ApiPaths.APP_FILE_MOVE,
            pathParams = appId,
            bodySchema = moveFileBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "copy_file",
            title = "复制文件或目录",
            description = "复制文件或目录；复制非空目录必须 recursive=true。目标已存在且 overwrite 非 true 返回 file_exists；overwrite=true 仅允许文件覆盖文件。",
            method = "POST",
            path = ApiPaths.APP_FILE_COPY,
            pathParams = appId,
            bodySchema = copyFileBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "delete_file",
            title = "删除文件或目录",
            description = "删除文件或目录；删除非空目录必须 recursive=true；不可通过文件 API 删除 app.json。成功返回删除后的 revision 与被删除项数。",
            method = "DELETE",
            path = ApiPaths.APP_FILES,
            pathParams = appId,
            queryParams = query(
                "path" to pathProperty,
                "recursive" to ToolSchemas.bool(description = "递归删除非空目录；默认 false。", default = false),
                "expectedSha256" to expectedShaQuery,
                "expectedRevision" to expectedRevisionQuery,
            ),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "search_files",
            title = "搜索文件名",
            description = "按文件名（不区分大小写的子串）搜索应用内的普通文件，最多返回 100 项，按路径排序；不搜索文件内容。query 必填且 1–128 字符。需要应用对当前 Agent 可见；模板/演示只读不可用于此操作。",
            method = "GET",
            path = ApiPaths.APP_FILE_SEARCH,
            pathParams = appId,
            queryParams = query(
                "query" to ToolSchemas.string(description = "文件名搜索串，去除首尾空白后 1–128 字符。", minLength = 1, maxLength = 128),
            ),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "run_app",
            title = "运行应用",
            description = "在真实运行容器中启动应用并等待加载落定；需要宿主前台/解锁。可能返回 200 且 state=error/crashed（load_timeout/renderer_crashed），或 409 host_not_foreground。",
            method = "POST",
            path = ApiPaths.APP_RUN,
            pathParams = appId,
            queryParams = query("waitForForegroundMs" to waitForForeground),
            resultKind = "json",
            foregroundTool = true,
        ),
        ToolDefinition(
            name = "reload_app",
            title = "重新加载应用",
            description = "重新加载当前应用（新 sessionId、新日志缓冲）；要求该应用是活动会话且运行容器可见。入口或清单校验失败不会修改当前会话。",
            method = "POST",
            path = ApiPaths.APP_RELOAD,
            pathParams = appId,
            queryParams = query("waitForForegroundMs" to waitForForeground),
            resultKind = "json",
            foregroundTool = true,
        ),
        ToolDefinition(
            name = "stop_app",
            title = "停止应用",
            description = "结束属于该应用的活动会话并返回 idle；没有会话或属于该应用都成功，后台也可调用。其他应用在运行时返回 app_not_active。",
            method = "POST",
            path = ApiPaths.APP_STOP,
            pathParams = appId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "get_logs",
            title = "读取应用日志",
            description = "读取当前或最近会话日志，支持 sessionId、after（seq > after）与 limit。会话切换时返回 reset=true 和当前会话日志。",
            method = "GET",
            path = ApiPaths.APP_LOGS,
            pathParams = appId,
            queryParams = query(
                "sessionId" to ToolSchemas.string(description = "可选会话 ID；与当前会话不一致时返回当前会话日志与 reset=true。"),
                "after" to ToolSchemas.integer(description = "只返回 seq 大于该值的事件（≥0）。", minimum = 0),
                "limit" to ToolSchemas.integer(description = "最多返回事件数（1–500，默认 200）。", minimum = 1, maximum = 500, default = 200),
            ),
            resultKind = "json",
        ),
        ToolDefinition(
            name = "screenshot_app",
            title = "截取应用画面",
            description = "抓取当前运行应用的实际内容画面；需要应用活动且宿主前台。返回图片字节，不含 AI 浮层、系统栏与权限对话框；截图不返回旧会话图片。",
            method = "GET",
            path = ApiPaths.APP_SCREENSHOT,
            pathParams = appId,
            queryParams = query(
                "format" to ToolSchemas.string(description = "图片格式；默认 jpeg。", enumValues = listOf("jpeg", "png"), default = "jpeg"),
                "quality" to ToolSchemas.integer(description = "JPEG 质量（60–95，默认 80）；PNG 忽略。", minimum = 60, maximum = 95, default = 80),
                "maxSide" to ToolSchemas.integer(description = "最长边最大像素数（320–4096，默认 1280）；只缩小不放大。", minimum = 320, maximum = 4096, default = 1280),
                "waitForForegroundMs" to waitForForeground,
            ),
            resultKind = "image",
            resultMimeTypes = listOf("image/jpeg", "image/png"),
            foregroundTool = true,
        ),
        ToolDefinition(
            name = "eval_js",
            title = "执行 JavaScript",
            description = "在活动应用主上下文中执行一小段 JavaScript 并返回 JSON 可序列化结果；与应用同权，不能读取宿主秘密。代码/Promise 超时返回 eval_timeout，抛错返回 eval_failed。",
            method = "POST",
            path = ApiPaths.APP_EVAL,
            pathParams = appId,
            queryParams = query("waitForForegroundMs" to waitForForeground),
            bodySchema = evalBody,
            resultKind = "json",
            foregroundTool = true,
        ),
        ToolDefinition(
            name = "perf_sample",
            title = "采样帧率",
            description = "向活动应用临时注入 rAF 采样脚本，返回帧数、FPS、帧时间均值/p50/p95/最大值与长帧数；不修改应用文件。需要应用已加载且可见。",
            method = "GET",
            path = ApiPaths.APP_PERF,
            pathParams = appId,
            queryParams = query(
                "seconds" to ToolSchemas.integer(description = "采样秒数（1–5，默认 2）。", minimum = 1, maximum = 5, default = 2),
                "waitForForegroundMs" to waitForForeground,
            ),
            resultKind = "json",
            foregroundTool = true,
        ),
        ToolDefinition(
            name = "clear_app_data",
            title = "清空应用数据",
            description = "停止该应用的活动会话并清空其独立 WebView profile 的本地存储（localStorage/IndexedDB/Cookie/缓存）与相机授权；不修改应用代码、图标、清单、分类/标签或快照。不影响其他应用。模板/演示返回 403 template_read_only；用户关闭修改/删除已有应用许可时返回 403 agent_scope_denied。成功返回 cleared=true 与 appId。",
            method = "DELETE",
            path = ApiPaths.APP_DATA,
            pathParams = appId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "list_snapshots",
            title = "列出快照",
            description = "列出指定应用的快照（自动/恢复前自动/手动），按创建时间从新到旧排序。自动快照在文件修改前最多每 5 分钟创建一次，仅保留最近 20 份自动类快照；手动快照不自动淘汰。快照只包含代码文件，不包含 WebView 应用数据。",
            method = "GET",
            path = ApiPaths.APP_SNAPSHOTS,
            pathParams = appId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "create_snapshot",
            title = "创建手动快照",
            description = "为应用创建一份手动快照并返回 snapshotId、原因 manual、时间、revision、大小；可带 label（≤80 字符）。手动快照不自动淘汰，会占用工作区存储配额。请求体可为 {} 或省略。",
            method = "POST",
            path = ApiPaths.APP_SNAPSHOTS,
            pathParams = appId,
            bodySchema = createSnapshotBody,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "restore_snapshot",
            title = "恢复快照",
            description = "把应用代码文件恢复为指定快照：先停止该应用的活动会话，并自动创建一份 pre_restore 快照保存当前文件，然后恢复文件（revision +1）。不会回滚 WebView 的 localStorage/IndexedDB 等应用数据，恢复后需要重新 run。快照不存在返回 404 snapshot_not_found；模板/许可限制同其他修改操作。",
            method = "POST",
            path = ApiPaths.APP_SNAPSHOT_RESTORE,
            pathParams = appId + snapshotId,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "list_trash",
            title = "列出回收站",
            description = "列出回收站中的已删除用户应用（trashId、appId、name、revision、deletedAt、expiresAt、sizeBytes），按删除时间从新到旧；已过期条目会被清理。仅返回当前 Agent 可见范围内的条目。",
            method = "GET",
            path = ApiPaths.TRASH,
            resultKind = "json",
        ),
        ToolDefinition(
            name = "restore_trash",
            title = "从回收站恢复",
            description = "从回收站恢复指定条目，保留原 appId、代码文件、图标、说明、分类/标签/喜好及 revision；恢复后重新出现在用户启动器。若原 appId 已被占用返回 409 trash_conflict；过期/不存在返回 404 trash_not_found；需在 Agent 可见范围且有修改许可，否则 404/403。WebView 本地数据不随回收站保留。",
            method = "POST",
            path = ApiPaths.TRASH_RESTORE,
            pathParams = trashId,
            resultKind = "json",
        ),
    )

    init {
        validate()
    }

    fun byName(name: String): ToolDefinition? = tools.firstOrNull { it.name == name }

    private fun validate() {
        require(tools.size == 34) { "Tool catalog must contain 34 tools, got ${tools.size}" }
        require(tools.map { it.name }.toSet().size == tools.size) { "duplicate tool name" }
        require(tools.map { it.method to it.path }.toSet().size == tools.size) { "duplicate tool route" }
        val placeholder = Regex("\\{([A-Za-z0-9_]+)\\}")
        tools.forEach { tool ->
            require(tool.name.matches(Regex("^[a-z][a-z0-9_]{1,63}$"))) { "invalid tool name ${tool.name}" }
            require(tool.path.startsWith(ApiContract.API_PREFIX + "/")) { "tool path out of API prefix: ${tool.name}" }
            require(tool.resultKind in setOf("json", "text", "image")) { "invalid result kind: ${tool.name}" }
            if (tool.resultVariants != null) {
                require(tool.resultVariants!!.all { it in setOf("json", "text", "image") }) {
                    "invalid result variant in ${tool.name}"
                }
                require(tool.resultVariants!!.contains(tool.resultKind)) {
                    "variant list must include primary kind in ${tool.name}"
                }
            }
            require(tool.resultKind != "image" || !tool.resultMimeTypes.isNullOrEmpty()) {
                "image result must declare mimeTypes: ${tool.name}"
            }
            val placeholders = placeholder.findAll(tool.path).map { it.groupValues[1] }.toSet()
            require(placeholders == tool.pathParams.keys) {
                "path params mismatch for ${tool.name}: path=$placeholders params=${tool.pathParams.keys}"
            }
            require(!tool.pathParams.containsKey("waitForForegroundMs")) { "invalid path param" }
            if (tool.foregroundTool) {
                require(tool.queryParams.containsKey("waitForForegroundMs")) {
                    "foreground tool ${tool.name} must declare waitForForegroundMs"
                }
            } else {
                require(!tool.queryParams.containsKey("waitForForegroundMs")) {
                    "non-foreground tool ${tool.name} must not declare waitForForegroundMs"
                }
            }
            if (tool.method == "GET" || tool.method == "DELETE") {
                require(tool.bodySchema == null) { "${tool.method} tool ${tool.name} must not have a body schema" }
            }
        }
        val expectedForeground = setOf("run_app", "reload_app", "screenshot_app", "eval_js", "perf_sample")
        require(tools.filter { it.foregroundTool }.map { it.name }.toSet() == expectedForeground) {
            "foreground tool set must be $expectedForeground"
        }
        require(tools.filter { it.bodySchema != null }.map { it.name }.toSet() == setOf(
            "create_app", "write_file_base64", "patch_file", "make_directory",
            "move_file", "copy_file", "eval_js", "create_snapshot",
        )) { "unexpected body schema declaration" }
    }

    /** Documentation table generated from the same registry used by /agent-tools. */
    fun catalogMarkdown(): String = buildString {
        appendLine("| name | method | path | result | annotations |")
        appendLine("| --- | --- | --- | --- | --- |")
        tools.forEach { tool ->
            append("| `").append(tool.name).append("` | ").append(tool.method).append(" | `")
                .append(tool.path).append("` | ").append(tool.resultKind)
                .append(" | ").append(if (tool.foregroundTool) "前台（动态）" else "否").appendLine(" |")
        }
    }

}
