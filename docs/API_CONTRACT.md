# AI Playground HTTP API Contract（契约 2.10.0）

> 本文件是 AI Playground 手机宿主的 HTTP API 规范。所有 JSON 示例均为示意；字段名区分大小写。

| 项目 | 内容 |
| --- | --- |
| 契约版本 | `2.10.0` |
| 依据 | 本文档与 [phase1-api.schema.json](<schemas/phase1-api.schema.json>)；若文档与实现有差异，以契约为准并在修改时同步升级版本 |
| 适用范围 | 手机宿主的 `/api/v1` HTTP API：握手/Bootstrap、应用与模板、回收站、快照、应用数据清理、文件搜索、Agent 操作范围、文件、运行时、观测、手册与 Tool Spec；以及应用侧 `microphone`/`location` 能力、`creationPrompt` 与 `handshakePrompt`。远程访问（公网隧道或 Agent 托管中转）只改变传输路径，不新增业务 API 路由。ZIP/网址导入、提示词库、字号/排版偏好和连接管理属于手机 UI，不通过 HTTP API 暴露 |
| 机器可读 Schema | [phase1-api.schema.json](<schemas/phase1-api.schema.json>)（JSON Schema 2020-12，`$defs` 按对象命名） |
| 契约以外 | `POST /handshake`、`get_logs`、`screenshot`、`eval`、`perf` 的字段在本文件第 5 节钉住关键 Schema；完整 HTTP 语义以本文件各章节为准。Agent 必须忽略不认识的响应字段 |

> 约定：本文件中「必须」= 实现必须满足；「不得」= 禁止行为。所有 JSON 示例都是契约示例（数值为示意）。字段名区分大小写。

## 1. 通用约定

### 1.1 基地址、鉴权与版本

- API 基地址：`http://<手机 Wi-Fi IP>:<port>/api/v1`；默认端口 `8765`。基地址由手机连接页/连接提示词或旧版连接口令提供，不硬编码到客户端。新连接页只显示一句短提示词 `尝试连接 http://<手机 Wi-Fi IP>:<端口>，口令 <6位数字>`；`GET /`（或 `GET /api/v1`）公开返回当前地址的握手说明（不含秘密），随后用该地址与口令握手。
- 便携式互联网访问提醒：用户把短提示词发给电脑端 Agent 界面（如 WorkBuddy）后，该界面可能询问“是否允许网络连接”；Agent/界面应提醒用户选择“允许”，否则无法访问手机地址。这是电脑端工具的网络权限，不是手机应用清单的 `network` 能力。
- 除 `GET /`、`GET /api/v1`、`GET /api/v1/bootstrap`、`GET /api/v1/file-guide`（公开文档）与 `POST /api/v1/handshake` 外，所有接口要求 `Authorization: Bearer <长 key>`。没有查询参数/Cookie 鉴权。长 key 只对当前连接会话有效，关闭/重置连接、进程结束或服务停止后立即失效。
- `Authorization` 缺失/错误/失效 → 401 `unauthorized`。鉴权在路由与请求体校验之前执行（公开路由除外），避免向未授权请求泄露资源是否存在。
- 路径版本为 `/api/v1`。同一主版本内响应只增字段、不改语义、不删字段；客户端忽略未知响应字段。服务端新增响应字段不视为破坏契约。
- 响应 JSON 的 `Content-Type` 为 `application/json; charset=utf-8`；Markdown 为 `text/markdown; charset=utf-8`；文件内容与截图按各自 `Content-Type` 返回。

### 1.2 请求体、未知字段与查询参数

- 除 `PUT /files/content` 的原始字节请求体与无请求体接口外，请求体必须是 UTF-8 JSON 对象。
- **未知请求体字段 → 400 `bad_request`**（Manifest 文件内容校验例外：写 `app.json` 时未知字段 → 422 `manifest_invalid`，见 3.1）。**未知查询参数 → 400 `bad_request`**；重复的查询参数 → 400 `bad_request`。错误 `details` 至少给出 `field` 或 `parameter` 名（格式见 1.6）。
- 普通 JSON 请求体上限 **1 MiB（1,048,576 字节）**；`POST /files/write` 例外，上限 **43 MiB（45,088,768 字节）**；`PUT /files/content` 原始请求体上限 **32 MiB（33,554,432 字节）**，且受工作区配额约束。超限返回 413（`request_too_large` 或 `file_too_large`，见 1.6）。不支持分块上传/HTTP Range。
- 查询参数类型严格：布尔只接受小写 `true`/`false`；整数只接受十进制非负整数（无空白、正号、小数点、指数）；`limit` 必须 ≥1；`offset`/`expectedRevision` 必须 ≥0；枚举参数必须精确匹配。非法/缺失必填参数 → 400 `bad_request`（`details.parameter`/`details.value` 可选）。
- 无请求体接口（如 `run`/`reload`/`stop`）只接受空请求体或 `{}`；其他 JSON 字段 → 400 `bad_request`。
- 路径编码：文件 API 的路径通过 `?path=<相对路径>` 传递，必须按 URL 规则百分号编码；无效的百分号编码 → 400 `bad_request`。服务端不把 `+` 当作空格（查询字符串按 RFC 3986 百分号解码；客户端应编码 `%2B`）。
- 不实现 CORS；这是本机/局域网 Agent 直接调用的 API，不是浏览器跨域 API。对所有响应建议附带 `Cache-Control: no-store`；认证响应不得被缓存。

### 1.3 时间、ID、序号与排序

- 元数据时间（`createdAt`/`updatedAt`/`modifiedAt`）为 ISO 8601 UTC 字符串，格式 **`YYYY-MM-DDTHH:MM:SSZ`**（秒级，无小数、无时区偏移）。日志事件 `ts` 为 Unix 毫秒整数；日志 `seq` 在会话内从 1 单调递增。
- `appId`：小写字母开头，仅 `[a-z0-9-]`，长度 3–32，末尾为小写字母或数字（合法 DNS 标签，用于 `https://<appId>.pg.local/`）；全局唯一，创建后不可变。示例：`gravity-3f8k`。`POST /apps` 由宿主生成；客户端不能指定/修改。
- `phoneId` 形如 `ph_...`，`clientId` 形如 `cli_...`；会话 `sessionId` 形如 `s-...`；这些 ID 不透明，客户端不得解析。
- 应用摘要列表排序：**`updatedAt` 降序，其次 `id` 升序**。文件列表排序：**`path` 区分大小写的字典序升序**。

### 1.4 限值与默认值

| 限值/默认 | 值 | 说明 |
| --- | --- | --- |
| 默认端口 | 8765 | 连接关闭时可改端口 |
| 普通 JSON 请求体 | 1,048,576 字节 | `request_too_large` |
| 单文件上限 | 33,554,432 字节（32 MiB） | `file_too_large`；原始 PUT 与 JSON+Base64 解码后均适用 |
| JSON+Base64 请求体（仅 write） | 45,088,768 字节（43 MiB） | `request_too_large` |
| 单应用配额 | 209,715,200 字节（200 MiB） | `quota_exceeded` |
| 整个工作区配额 | 1,073,741,824 字节（1 GiB） | `quota_exceeded` |
| 路径长度 | ≤1024 UTF-8 字节，单段 ≤255 UTF-8 字节 | `path_invalid` |
| `foregroundWaitMs` 默认/范围 | 15000 / 0–30000 ms | 0 表示不等待 |
| `foregroundRetryAfterMs` 默认/范围 | 5000 / 1000–30000 ms | 仅作为 Agent 建议 |
| `foregroundMaxRetries` 默认/范围 | 5 / 0–10 次 | 仅作为 Agent 建议 |
| `foregroundNotify` 默认 | `true` | 等待前台期间是否发普通通知 |
| 日志默认/最大 `limit` | 200 / 500 | 会话日志环形缓冲 1000 条 |
| `run`/`reload` 加载等待 | 默认 5000 ms，建议最多等待 10000 ms | `load_timeout` 是 200 响应内状态 |

工作区/单应用配额可在错误 `details` 中返回已用与上限；当前版本以上表数值为准，`/info.limits` 返回同值。

### 1.5 并发、幂等与副作用

- 同一应用的文件修改/清单校验按应用互斥串行执行；运行时控制命令（`run`/`reload`/`stop` 及进行中的 `eval`/`perf`/`screenshot`）按会话串行，冲突返回 409 `busy`。只读请求可并发。
- `POST /apps` 与 `POST /handshake` 非幂等；失败重试前先查状态。`PUT /files/content` 对相同字节重复写入结果内容相同，但**每次成功写入（包括内容相同）仍使应用 `revision` +1**；条件字段以请求到达时的当前状态检查。
- 请求校验失败、条件不符、清单校验失败、配额不足或任何错误都不得产生部分修改/半截文件；原子写失败后旧内容保持不变。
- 文件删除/移动/复制的操作对 `app.json` 的保护与校验见第 4 节；禁止通过文件 API 删除 `app.json`。
- 客户端在服务端完成原子写前断开时，服务端仍完成该操作或回滚到旧状态；响应可能丢失，Agent 应用 `stat`/列表重新确认。

### 1.6 错误模型

所有非 2xx 响应（包括 404 未知路由、405 方法不允许、413、500）必须返回统一 JSON：

```json
{
  "error": {
    "code": "app_not_found",
    "message": "App 'level-x' does not exist.",
    "hint": "Call GET /api/v1/apps to list available app ids.",
    "details": { "appId": "level-x" }
  }
}
```

- `error.code`：稳定、可编程判断的小写 snake_case；以 `code` 为准，不以 HTTP 状态或 `message` 文本判断。
- `error.message`：简短英文说明（API 消息统一英文）；**必须包含**。`error.hint`：可行动的下一步英文提示；**必须包含**。`details`：可选对象；结构化错误使用下述字段；不含长 key、验证码、token、完整票据或宿主敏感配置。
- 新增错误码（本契约）：
  - `not_found`（404）：路径/路由不存在。`hint` 提示检查路径或读取手册/`/agent-tools`。
  - `method_not_allowed`（405）：路径存在但 HTTP 方法不支持；响应应带 `Allow` 头（若可实现）。`hint` 提示允许的方法。
  - 其余错误码沿用本契约的错误模型。下表汇总本契约直接使用/锁定的错误码与典型状态：

| code | HTTP | 主要场景 |
| --- | --- | --- |
| `bad_request` | 400 | 非法 JSON、未知字段/查询参数、类型/范围错误、非法 Base64、非法条件值、拷贝非空目录未设 `recursive=true`、对目录使用 `expectedSha256` |
| `unsupported_protocol` | 400 | 握手 `protocolVersion` 不支持 |
| `path_invalid` | 400 | 非法相对路径、越界、`..`、绝对路径、空段、反斜杠/NUL、根路径用于不允许的操作、目标位于源目录内等 |
| `not_a_directory` | 400 | 列表接口的 `path` 指向普通文件（`stat` 对文件返回元数据） |
| `unauthorized` | 401 | 缺失/错误/已撤销长 key |
| `code_invalid` | 401 | 握手验证码错误或过期（不区分） |
| `client_limit_reached` | 409 | 已有唯一客户端时再次握手 |
| `handshake_closed` | 409 | 无有效客户端但握手窗口未开放 |
| `not_found` | 404 | 未知 API 路由（非 `appId`/文件错误） |
| `method_not_allowed` | 405 | 已有路由不支持的方法 |
| `app_not_found` | 404 | `appId` 不存在，或对当前 Agent 不可见（查看范围限于指定应用时，不存在与不可见统一返回 404） |
| `snapshot_not_found` | 404 | 指定应用没有该快照；用 `GET /apps/{appId}/snapshots` 列出有效快照 |
| `trash_not_found` | 404 | 回收站条目不存在或超过 7 天被清理 |
| `trash_conflict` | 409 | 回收站恢复时原 `appId` 已被占用；先处理占用应用后重试 |
| `agent_scope_denied` | 403 | 用户“Agent 操作范围”许可禁止该创建/修改/删除/运行请求；`details.permission` 为 `create_apps`、`modify_or_delete_apps` 或 `run_apps`，可能附 `details.appId` |
| `template_read_only` | 403 | 试图通过应用/文件/运行路由读取、修改或删除模板/演示资源；`details.templateId` 为资源 id；模板/演示是 Agent 专属只读参考，必须用 `create_app` 复制后再编辑 |
| `topic_not_found` | 404 | 手册主题不存在 |
| `file_not_found` | 404 | 文件/目录不存在；`createParents=false` 时父目录缺失 |
| `file_conflict` | 409 | 条件字段不符、路径类型冲突、写/删/移动/复制冲突（`details.reason` 见 4.3） |
| `file_exists` | 409 | move/copy 目标已存在且 `overwrite` 未允许（或目标为目录不可覆盖） |
| `patch_conflict` | 409 | patch 条件不符、`oldText` 未匹配/匹配多处 |
| `directory_not_empty` | 409 | 删除非空目录且 `recursive` 非 `true` |
| `file_too_large` | 413 | 单文件超过 32 MiB |
| `request_too_large` | 413 | JSON 请求体超限 |
| `quota_exceeded` | 409 | 单应用/工作区配额不足 |
| `manifest_invalid` | 422 | `app.json` 解析/结构/枚举/未知字段/能力错误、入口路径非法 |
| `manifest_id_immutable` | 422 | `app.json` 缺失或改动 `id`（包括与 `appId` 不一致） |
| `entry_missing` | 422 | `run`/`reload` 时清单入口文件不存在 |
| `encoding_invalid` | 422 | patch 目标不是合法 UTF-8 |
| `too_many_requests` | 429 | 握手/鉴权限速；`details.retryAfterSeconds` 并带 `Retry-After` 头 |
| `eval_timeout` | 504 | `eval` 超时 |
| `eval_failed` | 422 | `eval` 代码抛错；`details.stack` |
| `capture_failed` | 500 | 截图/编码失败 |
| `runtime_timeout` | 504 | 渲染器控制命令超时 |
| `load_timeout` / `renderer_crashed` | 200 响应内 `error.code` | 运行会话加载失败/崩溃（不是 HTTP 错误） |
| `app_not_active` | 409 | 目标应用不是当前活动会话 |
| `not_loaded` | 409 | 会话未加载/加载失败/崩溃，无法观测或执行 |
| `host_not_foreground` | 409 | 需要前台且等待后宿主仍不在前台/锁屏 |
| `runtime_not_visible` | 409 | 有会话但运行容器不可见 |
| `busy` | 409 | 运行时控制命令或挂起事务冲突 |
| `internal_error` | 500 | 未分类内部错误，不泄露敏感信息 |

`details` 的通用字段：

- 参数/字段错误：`details.field`（请求体路径，如 `"name"`、`"client.name"`）或 `details.parameter`（查询参数名），可附 `details.reason`（机器可判定原因）与 `details.allowed`（枚举值）。不要依赖不可翻译的 `message` 文本做程序判断。
- `app_not_found`：`details.appId`；`file_not_found`：`details.path`；`path_invalid`：`details.path` 与 `details.reason`（如 `traversal`、`absolute`、`empty_segment`、`too_long`、`root_not_allowed`、`target_inside_source`、`manifest_protected` 等）。
- 条件冲突（`file_conflict`/`patch_conflict`）的 `details` 必须包含当前值与期望值（存在时）：`reason`、`path`、`revision`、`expectedRevision`（若提供）、`sha256`（若当前为文件）、`expectedSha256`（若提供）。`patch_conflict` 另含 `matches`（实际匹配次数）。
- 配额：`details.scope`（`app`/`workspace`）、`usedBytes`、`limitBytes`、`requestedBytes`（能计算时）。
- 前台等待错误（`host_not_foreground`/`runtime_not_visible`）：`details` 结构见 1.7。
- 请求体超限/文件超限：`details.maxBytes`（超限时尽可能给出请求体/文件字节数）；`Retry-After` 仅用于 429/503 类限流/临时不可用。
- 用户许可与模板：`agent_scope_denied` 的 `details` 含 `permission`（`create_apps`/`modify_or_delete_apps`/`run_apps`）与可选 `appId`；`template_read_only` 的 `details` 含 `templateId`。查看范围外应用的任何应用路由（读取、写入、运行、删除）统一 404 `app_not_found`，不泄露其存在；模板/演示 id 在应用/文件/运行路由统一 403 `template_read_only`。

### 1.7 前台等待错误 details（锁定）

`run`/`reload`/`screenshot`/`eval`/`perf` 在需要前台但等待耗尽时，返回对应 HTTP 409 错误（`run`/`reload` 等待后仍不可用 → `host_not_foreground`；`reload`/`screenshot`/`eval`/`perf` 已有会话但不可见 → `runtime_not_visible`；`run` 前置不可用 → `host_not_foreground`）。两者共用以下 `details`：

```json
{
  "requiresForeground": true,
  "userAction": "bring_host_to_foreground",
  "retryable": true,
  "maxRetries": 5,
  "retryAfterMs": 5000,
  "waitedMs": 15000,
  "waitForForegroundMs": 15000,
  "settingForegroundWaitMs": 15000
}
```

- `waitForForegroundMs` 是本次实际生效的等待值（请求参数与当前设置上限的较小值；未传参数时等于设置值）；`settingForegroundWaitMs` 是当前用户设置；`waitedMs` 为实际等待毫秒数（0 表示未等待）。`maxRetries`、`retryAfterMs` 取当前设置。`userAction` 当前固定为 `"bring_host_to_foreground"`；`requiresForeground=true`、`retryable=true` 固定。
- 等待期间每次请求最多发一条普通通知（遵循 `foregroundNotify`），`waitForForegroundMs=0` 不发通知且立即返回。等待失败无副作用，可安全重试。
- `foregroundWaitMs` 等设置只通过错误详情和 `/info.interaction` 暴露；Agent 重试次数不由服务端强制/追踪。

## 2. 公共对象

### 2.1 清单 `manifest`

`app.json` 存储的清单必须满足本 Schema（严格校验）。读取/创建应用响应中的 `manifest` 是**规范化有效清单**：`orientation`/`keepAwake` 缺省时分别补为 `"any"`/`false`；`description` 去除首尾空白且空值省略；`icon` 未设置或无效时省略。`app.json` 原始文件由文件 API 读取时保持原始内容；`GET /apps/{appId}` 返回规范化清单。

```json
{
  "schema": 1,
  "id": "gravity-3f8k",
  "name": "重力沙盒",
  "description": "拖拽方块体验重力与碰撞的 3D 物理小应用",
  "icon": "icon.svg",
  "entry": "index.html",
  "permissions": [],
  "orientation": "any",
  "keepAwake": false
}
```

| 字段 | 类型 | 必填 | 规则 |
| --- | --- | --- | --- |
| `schema` | integer | 是 | 必须为 `1` |
| `id` | string | 是 | 必须与 `appId` 完全一致；缺失/改动 → 422 `manifest_id_immutable` |
| `name` | string | 是 | 不得有首尾 Unicode 空白；1–32 个 Unicode 码点；不得含 C0/C1 控制字符；允许中文和常见符号 |
| `description` | string 或 null | 否 | 默认应用说明（建议 1–2 句、不超过 160 个 Unicode 码点）；去除首尾空白后空值视为未设置；不得含控制字符。模板创建时写入模板说明，启动器卡片和详情页展示；Agent 可在 `app.json` 中自定义 |
| `category` | string 或 null | 否 | 默认分类（去除首尾空白后最多 24 个 Unicode 码点）；空值视为未设置；不得含控制字符。启动器展示并可按分类筛选；模板创建时写入模板默认分类，Agent 可按实际应用改写；用户可在手机端自定义覆盖 |
| `tags` | array<string> | 否 | 默认标签；最多 8 个，每个去除首尾空白后 1–24 个 Unicode 码点，不得为空/重复/含控制字符。启动器卡片展示并可按标签筛选；Agent 建议写 1–4 个简短标签 |
| `icon` | string | 否 | 清单保存时不因缺失/路径无效/文件不存在而失败；启动器仅在它是合法应用内相对路径、文件存在且为 `.svg`/`.png` 时使用，否则显示占位图标。必须为字符串 |
| `entry` | string | 是 | 非空、合法的应用内相对路径（语法见 4.1）；不检查文件是否存在（`run`/`reload` 时缺失 → `entry_missing`） |
| `permissions` | array<string> | 是 | 元素只能为支持的能力：`motion`、`haptics`、`network`、`camera`、`microphone`、`location`；不得重复、未知；无能力写 `[]`。`microphone`、`location` 自契约 2.1.0 起可用，仍受按应用确认与 Android 运行时权限约束 |
| `orientation` | string | 否 | `any`（默认）、`portrait`、`landscape` |
| `keepAwake` | boolean | 否 | 默认 `false` |

- 允许的字段只有上表字段；未知字段、类型错误、重复权限、未知权限 → 422 `manifest_invalid`（`details.field` 指出位置，`details.reason` 可用 `unknown_field`/`invalid_type`/`invalid_enum`/`duplicate`/`invalid_value`）。
- 应用清单中的 `name` 必须已规范化（无首尾空白）；`POST /apps` 的输入 `name` 会先由宿主去除首尾 Unicode 空白，再采用 1–32 码点、无控制字符的规则；创建时把规范化后的名称写入模板清单与响应。

### 2.2 应用摘要与详情

`GET /apps` 返回**顶层 JSON 数组**，每项为应用摘要：

```json
{
  "id": "gravity-3f8k",
  "name": "重力沙盒",
  "permissions": [],
  "revision": 4,
  "sizeBytes": 18342,
  "updatedAt": "2026-12-18T05:00:00Z"
}
```

`POST /apps`（201）与 `GET /apps/{appId}`（200）返回同一 **AppDetail** 结构：

```json
{
  "appId": "gravity-3f8k",
  "manifest": {
    "schema": 1,
    "id": "gravity-3f8k",
    "name": "重力沙盒",
    "description": "拖拽方块体验重力与碰撞的 3D 物理小应用",
  "category": "游戏",
  "tags": ["3D", "物理"],
    "icon": "icon.svg",
    "entry": "index.html",
    "permissions": [],
    "orientation": "any",
    "keepAwake": false
  },
  "revision": 1,
  "sizeBytes": 4712,
  "createdAt": "2026-12-18T04:59:00Z",
  "updatedAt": "2026-12-18T04:59:00Z",
  "creationPrompt": "创建一个 3D 重力沙盒应用，可以拖拽方块体验重力与碰撞。"
}
```

- `creationPrompt`（契约 2.2.0 新增，可选）：创建该应用时使用的提示词，由宿主保存在应用元数据中（不是 `app.json` 字段，不占 app 文件目录、快照或 ZIP 导入导出内容），空/未提供时响应省略该字段。最多 8000 个 Unicode 码点；不允许除换行/制表符外的控制字符；首尾空白去除。
- 摘要 `sizeBytes` 与应用详情 `sizeBytes` 都是应用目录内**常规文件字节总和**（不含目录、元数据、回收站等）；文件写入/删除/覆盖后更新。`revision` 是应用修订号，新建应用为 `1`，按 4.2 规则递增。
- 应用摘要字段固定为 `id`/`name`/`permissions`/`revision`/`sizeBytes`/`updatedAt`；详情字段固定为 `appId`/`manifest`/`revision`/`sizeBytes`/`createdAt`/`updatedAt`，以及 2.2.0 起可选的 `creationPrompt`。响应不得因目录损坏而返回与 `manifest` 不一致的字段；损坏时见 2.4。
- `GET /apps` 无分页；按 1.3 排序。没有应用时返回 `[]`。

### 2.3 模板目录

`GET /templates` 返回：

```json
{
  "templates": [
    {
      "id": "blank",
      "name": "空白应用",
      "description": "空白页面与基础样式，适合从零开始。",
      "entry": "index.html",
      "permissions": [],
      "category": "工具",
      "tags": ["空白模板"],
      "kind": "template",
      "readOnly": true,
      "userVisible": false
    },
    {
      "id": "sensor",
      "name": "传感器",
      "description": "运动传感器与触觉反馈示例。",
      "entry": "index.html",
      "permissions": ["motion", "haptics"],
      "category": "工具",
      "tags": ["传感器", "运动"],
      "kind": "template",
      "readOnly": true,
      "userVisible": false
    },
    {
      "id": "camera",
      "name": "相机",
      "description": "相机预览与抓帧示例。",
      "entry": "index.html",
      "permissions": ["camera"],
      "category": "工具",
      "tags": ["相机", "拍照"],
      "kind": "template",
      "readOnly": true,
      "userVisible": false
    },
    {
      "id": "physics-3d",
      "name": "3D 物理",
      "description": "Three.js + Rapier3D 的实例化刚体、地面与固定步长示例。",
      "entry": "index.html",
      "permissions": [],
      "category": "游戏",
      "tags": ["3D", "物理"],
      "kind": "template",
      "readOnly": true,
      "userVisible": false
    },
    {
      "id": "audio",
      "name": "音频",
      "description": "Web Audio 交互与音效示例。",
      "entry": "index.html",
      "permissions": [],
      "category": "娱乐",
      "tags": ["音频", "音乐"],
      "kind": "template",
      "readOnly": true,
      "userVisible": false
    }
  ]
}
```

- 固定顺序：`blank`、`sensor`、`camera`、`physics-3d`、`audio`。每项字段为 `id`、`name`、`description`、`entry`、`permissions`、`category`、`tags`、`kind`、`readOnly`、`userVisible`；该列表是默认能力与默认元数据，不是应用授权。`kind="template"`、`readOnly=true`、`userVisible=false` 表示这些是 Agent 专属只读模板/演示资源：不出现在用户启动器，不能通过任何 API 修改、运行或删除；`category`/`tags` 只在 `POST /apps` 复制时作为新应用清单默认值。模板的具体文件与示例由应用资源提供；`description` 文本以最终资源为准，但字段结构不变。
- 固定模板：

| id | name | 默认 permissions | entry |
| --- | --- | --- | --- |
| `blank` | 空白应用 | `[]` | `index.html` |
| `sensor` | 传感器 | `["motion","haptics"]` | `index.html` |
| `camera` | 相机 | `["camera"]` | `index.html` |
| `physics-3d` | 3D 物理 | `[]` | `index.html` |
| `audio` | 音频 | `[]` | `index.html` |

- 模板不存在不是 `GET /templates` 的错误；用于 `POST /apps` 时未知模板 → 400 `bad_request`（`details.field="template"`、`details.allowed`）。

### 2.4 损坏清单（修复态）

- 若磁盘上的 `app.json` 因外部原因损坏，`GET /apps` 该应用摘要仍应出现（名称回退为应用 ID 或最后有效名称，`permissions=[]`），`revision` 为当前修订，`updatedAt` 为清单文件/应用最后修改时间；应用信息/启动器标记「需要修复」。`GET /apps/{appId}` 返回 422 `manifest_invalid`（`details.appId`，`hint` 提示用文件 API 重写有效清单；`app.json` 不可通过文件 API 删除）。
- 损坏修复前 `run`/`reload` 返回 422 `manifest_invalid`；文件 API 仍可读取/修复除删除 `app.json` 外的文件内容（写入非法清单同样按 3.1 校验失败）。

## 3. 应用与模板 API（锁定）

### 3.1 `GET /api/v1/templates`

- 鉴权：需要长 key。请求体：无。查询参数：无（未知参数 → 400）。
- 成功：200，JSON 为 2.3 的 `templates` 对象。为静态模板列表，顺序固定。
- 错误：401 `unauthorized`；429（若限流）；500 `internal_error`。
- 语义：只读；不创建应用、不启动运行时。模板/演示是 Agent 专属只读参考资源，`kind=template`、`readOnly=true`、`userVisible=false`；不出现在用户启动器，Agent 不能通过应用/文件 API 修改、运行或删除它们（相关应用路由返回 403 `template_read_only`）。模板内容/大小不在此响应中。

### 3.2 `GET /api/v1/apps`

- 鉴权：需要长 key。请求体：无。查询参数：无（未知参数 → 400）。
- 成功：200，顶层 JSON 数组，每项为 2.2 摘要；没有应用返回 `[]`。排序按 1.3。仅返回当前用户“Agent 操作范围”许可可见的用户应用（`interaction.agentScope.viewAllApps=true` 时全部；为 false 时仅返回 `allowedAppIds` 中存在的应用，以及 Agent 在限制下新建并自动加入的应用）；模板/演示不在本列表中，请用 `GET /templates`。
- 错误：401 `unauthorized`；429；500。
- 语义：只读，不更改任何应用；应用发现应使用本接口，不应枚举猜测 `appId`。不可见应用与不存在应用在后续路由统一 404 `app_not_found`。

### 3.3 `POST /api/v1/apps`

- 鉴权：需要长 key。请求体（JSON，上限 1 MiB）：

```json
{
  "name": "重力沙盒",
  "template": "physics-3d",
  "creationPrompt": "创建一个 3D 重力沙盒应用，可以拖拽方块体验重力与碰撞。"
}
```

| 字段 | 类型 | 必填 | 默认 | 规则 |
| --- | --- | --- | --- | --- |
| `name` | string | 是 | — | 必须先去除首尾 Unicode 空白（宿主执行），结果 1–32 Unicode 码点、无 C0/C1 控制字符；响应中的名称为规范化后的值 |
| `template` | string | 否 | `"blank"` | `blank`/`sensor`/`camera`/`physics-3d`/`audio` |
| `creationPrompt` | string | 否（Agent 创建时应整理提供） | 未提供 | 创建这个应用使用的提示词；去除首尾空白后最多 8000 Unicode 码点；不允许 NUL 或除 `\n`/`\t` 外的控制字符；空串归一化为未提供。保存在宿主应用元数据，不写入 `app.json`，应用信息页展示并可由用户复制或保存到本地提示词库（仅 App UI，不新增 HTTP API）；不要包含密钥、验证码或票据 |

- Agent 指引：通过 `create_app` 创建应用时，必须根据用户需求自行整理并提供 `creationPrompt`（例如把用户请求整理为清晰的一段任务说明；若握手响应包含 `handshakePrompt`，应把它作为用户需求并据此整理）；不要照抄密钥或票据。旧客户端/导入应用未提供时字段省略，应用信息页显示“未记录”。
- 未知字段、类型错误、非法名称、未知模板、非法 `creationPrompt` → 400 `bad_request`；`details.field` 指明字段；非法模板附 `details.allowed`；提示词超长/含非法控制字符附 `details.reason`（`too_long`/`control_char`）。
- 成功：**201 Created**，返回 2.2 AppDetail（`appId` 为新生成的合法 DNS 标签，`manifest.id` 与之一致；`manifest.name` 为规范化后的名称；模板文件初始化完成后 `revision=1`）。例如：

```json
{
  "appId": "gravity-3f8k",
  "manifest": {
    "schema": 1,
    "id": "gravity-3f8k",
    "name": "重力沙盒",
    "icon": "icon.svg",
    "entry": "index.html",
    "permissions": [],
    "orientation": "any",
    "keepAwake": false
  },
  "revision": 1,
  "sizeBytes": 4712,
  "createdAt": "2026-12-18T04:59:00Z",
  "updatedAt": "2026-12-18T04:59:00Z"
}
```

- 错误：400 `bad_request`；401；403 `agent_scope_denied`（用户关闭“允许 Agent 创建新应用”，`details.permission="create_apps"`）；413 `request_too_large`；409 `quota_exceeded`（模板/应用产生超出配额时，不留下部分应用）；500。重复请求/网络超时后重试会产生重复应用（非幂等）；失败不会留下部分目录/清单，成功后才可见。
- 语义：用一个模板初始化新应用目录；应用 ID、清单、模板文件、索引与修订号必须一致。不启动运行时会话，不中断当前其他应用。新应用默认名称冲突允许（不要求唯一）。若用户把查看范围设为仅指定应用（`viewAllApps=false`），新应用自动加入 `allowedAppIds`；若用户关闭“允许修改/删除已有应用”，在限制生效后创建的新应用自动加入可编辑例外集合（`exemptEditableAppIds`），可继续由 Agent 编辑。
- 模板默认元数据：每个模板包含 `icon.png` 默认缩略图（96×96 PNG），创建时把模板说明、分类与标签写入 `manifest.description`/`manifest.category`/`manifest.tags`，把 `icon` 设为 `icon.png`；Agent 可随后写入自定义 `description`、`category`、`tags` 和 PNG 缩略图（例如 `icon.png`，建议 96×96–256×256，≤512 KiB）。启动器优先渲染 PNG 缩略图，缺失或非 PNG 时回退为首字占位图。用户可在手机端对分类/标签做本地覆盖并设“喜好”（不通过 API 暴露、不修改 `app.json`）。

### 3.4 `GET /api/v1/apps/{appId}`

- 鉴权：需要长 key。路径参数 `appId`。请求体无；查询参数无（未知参数 → 400）。
- 成功：200，AppDetail（2.2）。`manifest` 为规范化有效清单；`icon` 字段仅在清单提供时出现。
- 错误：401；403 `template_read_only`（`appId` 为模板/演示 id）；404 `app_not_found`（不存在或当前 Agent 不可见，`details.appId`）；422 `manifest_invalid`（磁盘清单损坏，见 2.4）；429；500。
- 语义：只读；不创建会话；不校验 `entry` 文件存在（入口缺失仅影响 `run`/`reload`）。

### 3.5 `DELETE /api/v1/apps/{appId}`（1.1.0 新增；2.0.0 改为回收站删除）

- 鉴权：需要长 key。路径参数 `appId`。请求体无；查询参数无（未知参数 → 400）。
- 成功：200 JSON `{"deleted": true, "appId": "<appId>", "trashId": "<trashId>"}`。停止活动会话、清理该应用 WebView 存储（localStorage/IndexedDB/Cookies/缓存）与能力授权，然后把应用目录/元数据移动到回收站保留 **7 天**；期间可通过 `GET /api/v1/trash` 查看、`POST /api/v1/trash/{trashId}/restore` 或用户在手机恢复。恢复保留原 `appId` 与代码/图标/分类标签/喜好，但不恢复已清理的 WebView 数据。
- 错误：401 `unauthorized`；403 `agent_scope_denied`（“允许 Agent 修改/删除已有应用”关闭且目标不是 Agent 在关闭后新建的可编辑例外应用；`details.permission="modify_or_delete_apps"`）；403 `template_read_only`（目标是模板/演示 id，模板/演示永远不能修改或删除）；404 `app_not_found`（不存在或当前 Agent 不可见，二者统一）；500。删除后再次访问该应用的所有应用/文件/快照路由返回 404 `app_not_found`。
- 语义：只删除指定应用；不中断其他应用会话；成功即不在 `GET /apps` 与用户启动器列表中出现；`delete_app` 工具与该方法对应。原 appId 在回收站条目存在期间保持保留，不能分配给新应用；超过 7 天或用户清空回收站后永久删除。模板/演示资源只读，不能被删除。

### 3.6 `DELETE /api/v1/apps/{appId}/data`（2.0.0 新增）

- 鉴权：需要长 key。路径 `appId`；无请求体/查询参数。需要应用可见且有修改许可；模板/演示 → 403 `template_read_only`，不可见/不存在 → 404 `app_not_found`，许可被关 → 403 `agent_scope_denied`。
- 行为：停止该应用的活动会话（其他应用会话不受影响），清空该应用独立 WebView profile 的本地存储（localStorage/IndexedDB/Cookie/缓存）并重置其按应用敏感能力授权（camera、microphone、location）。不修改应用文件、清单、图标、分类/标签、快照或工作区代码配额。
- 成功：200 `{"cleared": true, "appId": "<appId>"}`。幂等；应用没有运行会话也可调用。
- 错误：401、403、404、500。

### 3.7 快照（2.0.0 新增）

快照只保存应用代码目录（含根 `app.json`）的完整副本和元数据，不包含 WebView 的 localStorage/IndexedDB/Cookie/缓存。自动快照：任何成功的文件修改（PUT/JSON+Base64 写、patch、mkdir、move、copy、delete 文件）前，若该应用最近 5 分钟内没有自动类快照则创建一份 `reason="auto"`；恢复快照前总会创建一份 `reason="pre_restore"`。每个应用仅保留最近 20 份自动类（auto/pre_restore）快照；手动快照不自动淘汰。快照占用工作区存储配额；创建快照导致工作区超过 1 GiB 时返回 409 `quota_exceeded`（`details.scope="workspace"`），修改请求在快照失败时不修改文件。

- `GET /api/v1/apps/{appId}/snapshots`：需长 key、应用可见。成功 200：
  `{"appId": "<appId>", "snapshots": [{"snapshotId": "snap-…", "appId": "…", "reason": "auto|manual|pre_restore", "label": "可选", "createdAt": "ISO-8601 UTC", "revision": 3, "sizeBytes": 1234}]}`，按 `createdAt` 降序（同秒按 `snapshotId` 降序）。模板 → 403 `template_read_only`；不存在/不可见 → 404 `app_not_found`。
- `POST /api/v1/apps/{appId}/snapshots`：需长 key、应用可见且有修改许可；请求体可选 JSON `{}`、空请求体或 `{"label": "≤80 字符，无控制字符"}`（未知字段 400）。成功 **201** 返回单个快照对象（同数组元素），`reason="manual"`。空 label 归一化为省略。错误：400、401、403、404、409 `quota_exceeded`、500。
- `POST /api/v1/apps/{appId}/snapshots/{snapshotId}/restore`：需长 key、应用可见且有修改许可。先停止该应用活动会话（其他应用不受影响），**总是**创建一份 `reason="pre_restore"`、`label="恢复快照前自动备份"` 的当前文件快照，再把应用目录替换为指定快照的代码目录，`revision` 加 1，保留原 `createdAt` 与用户本地分类/标签/喜好。成功 200 返回 AppDetail。快照不存在/不属于该应用 → 404 `snapshot_not_found`；模板 → 403 `template_read_only`。恢复后应用会话为空，需要重新 `run`；WebView 数据不回滚。

### 3.8 回收站（2.0.0 新增）

- `GET /api/v1/trash`：需长 key；无查询参数。先清理已超过 `expiresAt` 的条目；只返回当前 Agent 可见范围（`agentScope.canView(appId)`）内的条目，按 `deletedAt` 降序。成功 200：
  `{"trash": [{"trashId": "trash-…", "appId": "…", "name": "应用名", "revision": 3, "deletedAt": "ISO-8601 UTC", "expiresAt": "ISO-8601 UTC", "sizeBytes": 1234}]}`。保留期固定 7 天（`expiresAt = deletedAt + 7 天`）。
- `POST /api/v1/trash/{trashId}/restore`：需长 key；先从回收站条目解析原 `appId` 并执行可见性/修改许可校验（不可见 → 404 `app_not_found`；无修改许可 → 403 `agent_scope_denied`，`details.permission="modify_or_delete_apps"`）。成功 200 返回恢复后的 AppDetail；保留原 `appId`、代码、图标、分类/标签/喜好与 revision，回收站条目移除；恢复后重新出现在用户启动器。不存在/已过期 → 404 `trash_not_found`；原 appId 已被占用 → 409 `trash_conflict`。
- 永久删除时机：条目超过 7 天、或用户在手机“回收站”页手动清空；没有 Agent API 可清空整个回收站。回收站在用户手机“设置 → 回收站”可见。

### 3.9 明确不提供的应用接口

远程连接管理、Agent 托管中转/公网隧道票据与状态、ZIP 导入/导出由手机 UI 完成，均不通过 HTTP API 暴露；当前契约不注册这些路由（访问返回 404 `not_found`）。`microphone`/`location` 通过应用 JS 能力提供（`getUserMedia({audio})` 与 `playground.location.getCurrent()`），不新增 HTTP API 路由或工具；申明能力不代替用户确认。`DELETE /apps/{appId}/data`、快照、回收站与文件名搜索已由 3.5–3.8 及 4.8 提供。

## 4. 文件 API（锁定）

### 4.1 路径与保护规则

- 文件 API 的路径是**相对应用根目录的 POSIX 风格 UTF-8 路径**：以 `/` 分隔，不得有前导/尾随 `/`、空段（`//`）、`.` 或 `..` 段、反斜杠 `\`、NUL 或 ASCII 控制字符（U+0000–U+001F、U+007F）；不得以绝对路径/盘符出现；不得解析后逃出应用目录。路径总长 ≤1024 UTF-8 字节、单段 ≤255 UTF-8 字节；违规 → 400 `path_invalid`（`details.path`、`details.reason`）。
- 符号链接一律不跟随、不创建；任何操作遇到符号链接（例如磁盘被外部放入）→ 400 `path_invalid`（`details.reason="symlink"`）。应用锁内的路径解析与写入必须基于规范化路径，拒绝任何越界。
- 根路径（空字符串 `""`）只允许用于 `GET /files` 的 `path`（省略/空 = 应用根目录）。其他文件操作、以及 `GET /files/stat` 均要求非空路径；否则 400 `path_invalid`（`details.reason="root_not_allowed"`）。
- `app.json` 指应用根目录下**精确路径** `app.json`；子目录中的同名文件只是普通文件。`app.json` 的特殊规则：
  - 写入（PUT/write/patch）时按第 2.1 节严格校验；只有解析成功、字段合法且 `id` 等于当前 `appId` 才成功，否则 422 `manifest_invalid`/`manifest_id_immutable` 且旧文件不变。
  - **不可通过文件 API 删除**：`DELETE ?path=app.json` → 409 `file_conflict`，`details.reason="manifest_protected"`。
  - `move` 的 `from="app.json"` → 409 `file_conflict`，`details.reason="manifest_protected"`；`copy` 读取 `from="app.json"` 允许（不修改源）。
  - `move`/`copy` 的 `to="app.json"`：源必须是普通文件；结果内容必须通过清单校验且 `id` 匹配，否则 422；源为目录或内容非法时不修改目标。`overwrite` 规则仍适用。
- 任一失败操作不得留下部分文件、临时文件、半截目录或改变旧内容；成功后的应用目录结构与索引必须一致。

### 4.2 修订号、条件字段与原子性

- 应用 `revision` 从 `1` 开始；**每次成功修改操作恰好 +1**：PUT write、JSON+Base64 write、patch、新建目录、move（非 no-op）、copy（非 no-op）、delete。即使写入内容与原来逐字节相同，PUT/write 仍使 `revision +1`（操作性写入）；失败操作不改变 `revision`。
- 幂等 no-op：`mkdir` 目标已是目录（仍校验 `expectedRevision`，若提供）→ 200 返回当前元数据、`revision` 不变；`move`/`copy` 的 `from == to` → 200 返回当前源元数据、`revision` 不变（仍先通过路径/存在/类型/条件校验；`to` 不触发 `file_exists`）。其他创建/写入/删除成功都 +1。
- `expectedRevision`（可选，整数 ≥0）：请求到达时应用当前修订号必须相等；否则冲突。写/删/移动/复制/mkdir → 409 `file_conflict`（`details.reason="revision_mismatch"`）；patch → 409 `patch_conflict`（同 reason）。`details.revision` 为当前值，`expectedRevision` 为请求值。
- `expectedSha256`（可选，64 位十六进制、大小写不敏感，规范化小写；非法格式/空字符串 → 400 `bad_request`、`details.field="expectedSha256"` 或查询参数名）：语义是**当前目标的完整文件 SHA-256**：
  - 适用对象：PUT/write/patch/delete 的目标文件；move/copy 的源文件。目标不存在或源不是文件时不允许该条件（move/copy 源为目录而提供 `expectedSha256` → 400 `bad_request`；delete 目标为目录而提供 → 400 `bad_request`；PUT 新建文件而提供 → 条件不符，而不是忽略：当前 sha 为 `null`）。
  - 不符 → 写/删/移动/复制 409 `file_conflict`（`details.reason="sha256_mismatch"`），patch 409 `patch_conflict`（同 reason）。`details.sha256` 当前值（目标不存在时 `null`），`expectedSha256` 请求值。
- 条件在负责的锁内检查；读取当前状态后到实际修改之间不得被其它请求插入。若请求同时违反多个前置条件，实现可返回任一适用错误（推荐顺序：参数/路径 → 应用存在 → 目标/源存在与类型 → `expectedRevision` → `expectedSha256` → 内容/清单/匹配/配额校验 → 修改）；错误检查针对单一违例，不依赖多错误优先级。
- 原子写入：同目录临时文件写完并校验后原子替换；删除/移动/复制目录时用同应用内暂存/重命名策略，失败时旧内容保持可用；临时文件不进入列表。配额按应用/工作区的常规文件字节总和计算（临时文件在完成前不造成可见部分状态）。
- 内容按原始字节处理，不做编码转换或换行转换；仅有 patch 把内容按严格 UTF-8 解码（非法序列 → 422 `encoding_invalid`）。

### 4.3 错误 details（锁定）

下表是文件操作在 `error.details` 中必须提供的字段（未列出的可附加，但不得替换/删除这些键）：

| 错误 | `details` 字段 |
| --- | --- |
| `file_not_found` | `path`；列表/stat/删除/读取目标缺失或父目录缺失时同名字段；`reason` 可用 `not_found`/`parent_missing` |
| `path_invalid` | `path`（或 `from`/`to`）；`reason`：`absolute`/`traversal`/`empty_segment`/`empty_path`/`root_not_allowed`/`too_long`/`segment_too_long`/`control_char`/`backslash`/`symlink`/`target_inside_source`/`manifest_protected`/`manifest_target_must_be_file` 等 |
| `not_a_directory` | `path`（列表操作的 path 指向普通文件） |
| `file_conflict` | `reason`；`path`；当前 `revision`；条件相关时带 `expectedRevision`/`expectedSha256`/`sha256`；目标类型冲突时带 `targetType`/`sourceType`（适用时） |
| `file_exists` | `path`（目标路径）；`reason="target_exists"` |
| `patch_conflict` | `reason`（`revision_mismatch`/`sha256_mismatch`/`old_text_not_found`/`old_text_multiple_matches`）；`path`；当前 `revision`、当前 `sha256`；条件相关时带期望值；`matches`（实际匹配次数，未匹配=0） |
| `directory_not_empty` | `path` |
| `quota_exceeded` | `scope`（`app`/`workspace`）；`usedBytes`；`limitBytes`；`requestedBytes`（适用时） |
| `encoding_invalid` | `path`（patch 目标不是合法 UTF-8） |
| `manifest_invalid` | `path="app.json"`；`field`（可定位时）；`reason` |
| `manifest_id_immutable` | `path="app.json"`；`expectedAppId`；`actualId`（缺失时为 `null`） |

`file_conflict.details.reason` 的取值：

- `revision_mismatch`、`sha256_mismatch`：条件不符（见 4.2）。
- `target_is_directory`：PUT/write/patch/读取/删除把普通文件操作指向目录（`mkdir` 已有目录是成功 no-op，不是错误）。
- `target_is_file`：`mkdir` 目标路径已有普通文件。
- `parent_not_directory`：目标父路径组件已有普通文件（PUT/write/mkdir/move/copy 创建父目录时）。
- `manifest_protected`：删除 `app.json` 或 `move` 的源为 `app.json`。
- `target_type_mismatch`：move/copy `overwrite=true` 但源与目标类型不同。
- `directory_overwrite_unsupported`：move/copy `overwrite=true` 且目标是目录（当前不允许覆盖目录；`file_exists` 场景见各接口）。

### 4.4 Content-Type 与文件内容响应

- 读取文件内容（`GET /files/content`）按目标文件扩展名（小写、最后一个 `.` 后）返回 `Content-Type`；常见映射：

| 扩展名 | Content-Type |
| --- | --- |
| `.html`, `.htm` | `text/html; charset=utf-8` |
| `.css` | `text/css; charset=utf-8` |
| `.js`, `.mjs` | `text/javascript; charset=utf-8` |
| `.json` | `application/json; charset=utf-8` |
| `.svg` | `image/svg+xml; charset=utf-8` |
| `.png` | `image/png` |
| `.jpg`, `.jpeg` | `image/jpeg` |
| `.webp` | `image/webp` |
| `.gif` | `image/gif` |
| `.wasm` | `application/wasm` |
| `.txt` | `text/plain; charset=utf-8` |
| `.md` | `text/markdown; charset=utf-8` |
| `.xml` | `application/xml; charset=utf-8` |
| `.woff2` | `font/woff2` |
| `.woff` | `font/woff` |
| `.mp3` | `audio/mpeg` |
| `.wav` | `audio/wav` |
| `.ogg` | `audio/ogg` |
| `.mp4` | `video/mp4` |
| `.webm` | `video/webm` |
| 其他/无扩展名 | `application/octet-stream` |

- 写入接口不依赖请求 `Content-Type`（PUT 为原始字节；write 为 JSON）；文件内容不做字符集/换行转换。`GET /files/content` 的文件元数据 `sha256` 始终是对完整文件的哈希。

### 4.5 文件接口一览

所有接口均需长 key；`appId` 必须存在（否则 404 `app_not_found`）。请求成功响应均为 UTF-8 JSON，除非注明原始字节。

| 方法与路径 | 请求关键字段 | 成功 | 说明 |
| --- | --- | --- | --- |
| `GET /apps/{appId}/files` | query `path?`（默认 `""`）、`recursive?`（默认 false） | 200 FileList | 列目录/目录树 |
| `GET /apps/{appId}/files/stat` | query `path`（必填非空） | 200 FileMetadata | 单文件/目录元数据 |
| `GET /apps/{appId}/files/content` | query `path`（必填非空）、`offset?`（≥0）、`limit?`（≥1） | 200 原始字节 | 分段读取；ETag/X-PG-Revision |
| `PUT /apps/{appId}/files/content` | query `path`（必填非空）、`createParents?`（默认 true）、`expectedSha256?`、`expectedRevision?`；body 原始字节 | 200 FileMetadata | 原子写/覆盖 |
| `POST /apps/{appId}/files/write` | JSON `{path, contentBase64, createParents?, expectedSha256?, expectedRevision?}` | 200 FileMetadata | JSON+Base64 回退 |
| `POST /apps/{appId}/files/patch` | JSON `{path, oldText, newText, replaceAll?, expectedSha256?, expectedRevision?}` | 200 FileMetadata + `replacedCount` | 精确文本替换 |
| `POST /apps/{appId}/files/mkdir` | JSON `{path, expectedRevision?}` | 200 FileMetadata（目录） | 自动创建父目录；已有目录 no-op |
| `POST /apps/{appId}/files/move` | JSON `{from, to, overwrite?, expectedSha256?, expectedRevision?}` | 200 FileMetadata（目标） | 重命名/移动（仅文件可覆盖） |
| `POST /apps/{appId}/files/copy` | JSON `{from, to, recursive?, overwrite?, expectedSha256?, expectedRevision?}` | 200 FileMetadata（目标） | 复制（目录需 recursive） |
| `DELETE /apps/{appId}/files` | query `path`（必填非空）、`recursive?`、`expectedSha256?`、`expectedRevision?` | 200 DeleteResult | 删除文件/目录 |

FileList 响应示例（`GET /files?path=&recursive=true`）：

```json
{
  "appId": "gravity-3f8k",
  "path": "",
  "revision": 4,
  "entries": [
    { "path": "app.json", "name": "app.json", "type": "file", "sizeBytes": 212, "modifiedAt": "2026-12-18T05:00:00Z", "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" },
    { "path": "index.html", "name": "index.html", "type": "file", "sizeBytes": 820, "modifiedAt": "2026-12-18T05:00:00Z", "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" },
    { "path": "src", "name": "src", "type": "directory", "sizeBytes": 0, "modifiedAt": "2026-12-18T05:00:00Z" },
    { "path": "src/app.js", "name": "app.js", "type": "file", "sizeBytes": 1480, "modifiedAt": "2026-12-18T05:00:00Z", "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" }
  ]
}
```

FileMetadata（stat / 写入 / patch / move / copy / mkdir 的成功对象）示例：

```json
{
  "path": "src/app.js",
  "name": "app.js",
  "type": "file",
  "sizeBytes": 1480,
  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "revision": 5,
  "modifiedAt": "2026-12-18T05:01:00Z"
}
```

目录元数据不包含 `sha256`，`sizeBytes=0`；根目录仅通过列表响应体现，`GET /files/stat` 不接受根路径。

### 4.6 各接口语义

#### 4.6.1 `GET /files`

- query：`path` 可选，省略/空字符串表示应用根目录；`recursive` 可选，默认 `false`。未知/重复查询参数 → 400 `bad_request`。
- 成功：200 FileList `{appId, path, revision, entries}`。返回的 `path` 为规范化后的请求路径（根为 `""`）；`entries[].path` 始终是**相对应用根目录**的路径（即使列出子目录，如 `?path=src` 返回 `src/app.js`）。`recursive=false` 只返回直接子项；`recursive=true` 返回所有后代（含子目录项）。按 1.3 排序；目录项无 `sha256`、`sizeBytes=0`；文件项 `sha256` 为完整文件哈希。
- 缺失路径 → 404 `file_not_found`；路径为普通文件 → 400 `not_a_directory`；非法路径 → 400 `path_invalid`；`app.json` 作为文件可正常出现。

#### 4.6.2 `GET /files/stat`

- query：`path` 必填且非空；未知/重复参数 → 400；缺失 → 400 `bad_request`（`details.parameter="path"`）；空/根/非法 → 400 `path_invalid`。
- 成功：200 FileMetadata；文件含 `sha256`，目录不含、`sizeBytes=0`；`revision` 为当前应用修订号。
- 缺失 → 404 `file_not_found`；不递归统计目录大小。

#### 4.6.3 `GET /files/content`

- query：`path` 必填非空；`offset` 可选 ≥0（默认 0）；`limit` 可选 ≥1（默认到文件末尾）；未知/重复参数 → 400。
- 成功：200 原始字节；`Content-Type` 按 4.4；`ETag` 为带双引号的完整文件 sha256（如 `"<64hex>"`）；`X-PG-Revision: <当前revision>`。返回从 `offset` 开始的 `limit` 字节（不足则到 EOF）；`offset` 超过/等于文件长度 → 200 空正文，仍带 ETag/修订号；空文件同理。**不返回 206/Content-Range**；请求的 `Range` 头被忽略，不会改变语义。
- 缺失 → 404 `file_not_found`；路径为目录 → 409 `file_conflict`（`details.reason="target_is_directory"`）；非法路径 → 400 `path_invalid`。`limit=0` 或负数/非法 → 400 `bad_request`。

#### 4.6.4 `PUT /files/content`

- query：`path` 必填非空；`createParents` 可选布尔默认 `true`；`expectedSha256`、`expectedRevision` 可选；未知/重复参数 → 400。请求体：原始字节（上限 32 MiB；空正文可创建空文件）。不能是 JSON 包装。超出单文件上限 → 413 `file_too_large`；超配额 → 409 `quota_exceeded`。
- 目标不存在且父目录缺失：`createParents=true` 时自动创建（无论创建多少父目录，整个操作只使 `revision +1`）；`createParents=false` 时 404 `file_not_found`（`details.reason="parent_missing"`，`details.path` 为请求路径）。目标路径上已有目录 → 409 `file_conflict`（`target_is_directory`）；父路径组件是文件 → 409 `file_conflict`（`parent_not_directory`）。目标为普通文件则覆盖。
- `path=app.json` 时先按 2.1 校验正文；失败 422 且旧文件不变；成功替换并 `revision +1`（清单中 `id` 必须等于 `appId`）。
- 成功：200 FileMetadata（更新后的文件元数据；`revision` 已递增）。`expectedSha256` 针对覆盖前文件；新建文件时提供该条件 → 409 `file_conflict`（`sha256_mismatch`，`sha256=null`）。

#### 4.6.5 `POST /files/write`

- 请求体（严格 JSON 对象，上限 43 MiB；其他请求体上限仍 1 MiB）：

| 字段 | 类型 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- | --- |
| `path` | string | 是 | — | 非空合法应用内路径 |
| `contentBase64` | string | 是 | — | 标准 RFC 4648 Base64（标准字母表、按需 `=` 填充，无空白）；可为空字符串表示空文件；解码后 ≤32 MiB |
| `createParents` | boolean | 否 | `true` | 同 4.6.4 |
| `expectedSha256` | string | 否 | — | 64 位十六进制；解码后写入前的当前文件哈希条件 |
| `expectedRevision` | integer | 否 | — | ≥0 |

- 未知字段/非法 Base64 → 400 `bad_request`（`details.field`）；解码后超 32 MiB → 413 `file_too_large`；请求体超 43 MiB → 413 `request_too_large`。路径/目录/清单/条件语义与 PUT 相同；`path=app.json` 校验解码后的 UTF-8 内容，失败 422 不修改旧文件。成功 200 FileMetadata（`revision +1`）。

#### 4.6.6 `POST /files/patch`

- 请求体字段：

| 字段 | 类型 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- | --- |
| `path` | string | 是 | — | 非空合法路径，目标必须是普通文件 |
| `oldText` | string | 是 | — | UTF-8 文本，非空；精确匹配（非正则） |
| `newText` | string | 是 | — | UTF-8 文本，可为空 |
| `replaceAll` | boolean | 否 | `false` | `true` 替换全部匹配；否则必须恰好匹配 1 次 |
| `expectedSha256` | string | 否 | — | 当前文件哈希条件（格式 64 hex） |
| `expectedRevision` | integer | 否 | — | ≥0 |

- 语义与错误：目标缺失 → 404 `file_not_found`；目标为目录 → 409 `file_conflict`（`target_is_directory`）；目标不是合法 UTF-8 → 422 `encoding_invalid`；条件不符 → 409 `patch_conflict`（`reason=revision_mismatch` 或 `sha256_mismatch`，`details` 带当前值/期望值）；`oldText` 未找到（`matches=0`，包括 `replaceAll=true` 时）→ 409 `patch_conflict`（`reason="old_text_not_found"`）；未设 `replaceAll` 而匹配 >1 → 409 `patch_conflict`（`reason="old_text_multiple_matches"`，`matches` 为实际次数）；`replaceAll=true` 且匹配 ≥1 时全部替换，`replacedCount` 为替换次数。
- 补丁后内容若为 `app.json`，同样先按 2.1 校验；失败 422 且旧文件不变。成功：200，响应为 FileMetadata 全部字段加 `replacedCount`（整数，≥1），`revision +1`；不产生部分修改。本接口按严格 UTF-8 解码失败返回 422，不尝试其它编码。

#### 4.6.7 `POST /files/mkdir`

- 请求体：`{ "path": "<非空路径>", "expectedRevision"?: <int≥0> }`；拒绝 `expectedSha256`（未知字段 → 400）。自动创建缺失父目录（一次操作只 `revision +1`）。
- 已存在目录：成功 no-op，200 返回当前目录元数据，`revision` 不变；若提供了 `expectedRevision` 且不等于当前值 → 409 `file_conflict`（`revision_mismatch`）。
- 目标路径上已有普通文件 → 409 `file_conflict`（`target_is_file`）；父组件是文件 → 409 `file_conflict`（`parent_not_directory`）；根/空路径 → 400 `path_invalid`（`root_not_allowed`/`empty_path`）；新建成功 200 目录 FileMetadata（`sha256` 省略，`sizeBytes=0`，`revision +1`）。

#### 4.6.8 `POST /files/move`

- 请求体：`{ "from": "<源>", "to": "<目标>", "overwrite"?: false, "expectedSha256"?: "…", "expectedRevision"?: 0 }`；未知字段/非法条件值 → 400。
- 前置：`from`/`to` 都非空、合法、非根；源缺失 → 404 `file_not_found`；`from == to`（条件/源类型检查通过后）→ 200 当前源元数据、`revision` 不变；`from="app.json"` → 409 `file_conflict`（`manifest_protected`）；目标位于源目录内部（源为目录）→ 400 `path_invalid`（`target_inside_source`）；源为目录且提供 `expectedSha256` → 400 `bad_request`（`details.field="expectedSha256"`）；源为文件时条件不符按 4.2 → 409 `file_conflict`。
- 目标处理：目标不存在时自动创建所需父目录；父路径组件是文件 → 409 `file_conflict`（`parent_not_directory`）。目标已存在且 `overwrite` 非 `true` → 409 `file_exists`（`details.path=to`）。`overwrite=true` 时仅允许**普通文件覆盖普通文件**；源/目标类型不同 → 409 `file_conflict`（`target_type_mismatch`）；目标是目录（包括源也是目录）→ 409 `file_conflict`（`directory_overwrite_unsupported`）。目标根路径 → 400 `path_invalid`。
- `to="app.json"`：源必须是普通文件且移动后内容通过清单校验（`id` 一致）；目录源或非法清单 → 不修改（目录源：400 `path_invalid` `manifest_target_must_be_file`；清单失败 422）。成功后源不存在、目标为目标元数据；`revision +1`（no-op 除外）。

#### 4.6.9 `POST /files/copy`

- 请求体：`{ "from", "to", "recursive"?: false, "overwrite"?: false, "expectedSha256"?, "expectedRevision"? }`；其余同 move 的路径/保护/条件/目标规则。源不变；成功返回目标 FileMetadata（文件或目录；目录 `sizeBytes=0`、无 `sha256`），`revision +1`（no-op 除外）。
- `from == to` 经校验后为 no-op 200（不因目标存在返回 `file_exists`）；否则目标存在且未 `overwrite=true` → 409 `file_exists`；覆盖规则同 move（仅文件覆盖文件；目标为目录/类型不同用 `file_conflict` 的原因）。
- 目录源：空目录可复制（`recursive=false` 也可）；**非空目录且 `recursive` 非 `true` → 400 `bad_request`**（`details.field="recursive"`、`details.reason="recursive_required"`），不修改目标。`recursive=true` 时复制全部后代，不跟随/不创建符号链接；目标位于源内 → 400 `path_invalid`（`target_inside_source`）。复制 `from="app.json"` 允许；`to="app.json"` 的清单校验/拒绝规则与 move 相同，仅源必须是普通文件且清单有效。

#### 4.6.10 `DELETE /files`

- query：`path` 必填非空；`recursive` 可选布尔默认 `false`；`expectedSha256`、`expectedRevision` 可选；未知/重复参数 → 400。根/空路径 → 400 `path_invalid`（`root_not_allowed`/`empty_path`）。
- 缺失 → 404 `file_not_found`；`path="app.json"` → 409 `file_conflict`（`manifest_protected`）；目录且提供 `expectedSha256` → 400 `bad_request`；文件条件不符 → 409 `file_conflict`；非空目录且 `recursive` 非 `true` → 409 `directory_not_empty`（`details.path`）；空目录可删（无需 recursive）。条件按 4.2。
- 成功：200 `{ "path": "<请求路径>", "type": "file"|"directory", "revision": <删除后的修订号>, "deletedEntries": <删除的文件/目录项总数，含目标> }`；`revision +1`；删除文件时 `deletedEntries=1`，删除目录时包含目录自身及全部后代。未删除任何内容时不得返回成功。

### 4.7 文件条件的错误归属速查

| 操作 | 条件不符错误 | 目标已存在/类型错误 | 目录非空 |
| --- | --- | --- | --- |
| PUT / write | `file_conflict` | 写目录：`file_conflict`；写目标 file_exists 不适用（默认覆盖） | — |
| patch | `patch_conflict` | 目标目录：`file_conflict`；目标缺失：`file_not_found` | — |
| mkdir | `file_conflict` | 目标文件：`file_conflict`；已有目录：成功 no-op | — |
| move | `file_conflict` | 目标存在且未 overwrite：`file_exists`；覆盖类型问题：`file_conflict` | 不适用 |
| copy | `file_conflict` | 目标存在且未 overwrite：`file_exists`；覆盖类型问题：`file_conflict` | 非空目录未 recursive：`bad_request` |
| delete | `file_conflict` | 删除 app.json：`file_conflict` | `directory_not_empty` |

### 4.8 `GET /api/v1/apps/{appId}/files/search`（2.0.0 新增，P2）

- 鉴权：需要长 key、应用可见；模板/演示 → 403 `template_read_only`，不存在/不可见 → 404 `app_not_found`。
- 查询参数：`query` 必填，去除首尾空白后 1–128 字符（为空/超长 → 400 `bad_request`，`details.field="query"`/`details.parameter="query"`）。未知/重复参数 → 400。
- 语义：只按**文件名**（不含路径，不搜索文件内容）做不区分大小写的子串匹配；只返回普通文件，不返回目录；按相对路径字典序升序，最多 100 项（`FILE_SEARCH_MAX_RESULTS`）。
- 成功 200：`{"appId":"…","query":"notes","matches":[FileEntry…]}`，`matches[]` 与文件列表的 `FileEntry` 相同（含 `path`、`name`、`type="file"`、`sizeBytes`、`modifiedAt`、`sha256`）。失败不修改任何内容。

## 5. 接入、信息、手册与运行时接口

本节补充其余接口的契约要点；未在此重复的字段语义以本契约其他章节为准。响应字段与状态码一旦实现即须与本节和 Schema 一致。

### 5.1 公开路由与握手

- `GET /`（HTTP 根路径）与 `GET /api/v1`：**公开**（无需长 key），返回当前连接的 Agent 握手说明 Markdown（200 `text/markdown; charset=utf-8`）。正文使用请求的 `Host` 构造当前基地址，给出 `POST /api/v1/handshake` 的最小 JSON 示例、6 位口令来源、`Authorization: Bearer <token>` 后续用法、不要搜索网页/扫描端口的提示，以及网络访问许可提醒；不得包含真实验证码、长 key、票据或宿主秘密。新连接页的短提示词以本路由为首选初始入口；其他方法返回 405 `method_not_allowed`。
- `GET /api/v1/bootstrap`、`GET /api/v1/file-guide`：**公开**（无需长 key）；在连接服务运行期间可读。成功 200 `text/markdown; charset=utf-8`；正文不得包含真实验证码、长 key、票据、`phoneKey`、`agentKey` 或宿主秘密。`bootstrap` 继续提供完整兼容/L2 说明（含旧版长口令解析），但新短提示词流程优先使用根目录握手说明；`file-guide` 供 L1 Agent 在无 shell/本地文件工具时编辑文件。失败仅 429/500 等传输/内部错误。
- `GET /api/v1/file-guide` 同时作为 Tool Spec 的 `read_file_guide` 便利入口（公开路由，但 Tool Spec 仍列出以便发现）；`GET /bootstrap` 不列入 Tool Spec。
- `POST /api/v1/handshake`（无需长 key）请求体 Schema：

| 字段 | 类型 | 必填 | 规则 |
| --- | --- | --- | --- |
| `protocolVersion` | integer | 是 | 必须为 `1`；不匹配 → 400 `unsupported_protocol`（`details.supported=[1]`） |
| `code` | string | 是 | 恰好 6 位 ASCII 数字（`[0-9]{6}`）；格式错误 → 400 `bad_request`，**不计入失败次数** |
| `client` | object | 是 | 仅允许 `name`/`platform`/`appVersion`，未知字段 → 400 `bad_request` |
| `client.name` | string | 是 | 去除首尾空白/控制字符后 1–64 个字符（响应 `clientName` 为规范化后的值）；仅展示/审计用途 |
| `client.platform` | string | 否 | 短字符串（如 `windows`/`android`/`linux`） |
| `client.appVersion` | string | 否 | Agent 版本字符串 |

- 成功：200；响应顶层字段：`protocolVersion`（1）、`phoneId`、`token`（`pgk_<长 key>`，仅此响应出现一次）、`clientId`、`clientName`、`server{name,apiVersion,sdkVersion,manualVersion,toolSpecVersion}`、`connectionTicket`（`PGT1.` 字符串或 `null`）、`manual`（Manual 对象，见 5.3）、`toolSpecUrl`、`fileGuideUrl`，以及 2.2.0 起可选的 `handshakePrompt`（string）。`token` 不得写入日志/错误/审计；响应成功即关闭握手窗口并建立唯一客户端。
- `handshakePrompt`（契约 2.2.0 新增）：仅当用户在连接选项开启“握手后自动提供提示词”并填写/从提示词库选择非空内容时出现（去除首尾空白，最多 8000 码点）；未开启/为空时省略字段。该提示词只在此成功握手响应中返回，不出现在公开根说明、Bootstrap、`/info` 或日志中。Agent 收到非空 `handshakePrompt` 后，应直接把它视为用户本次要创建的应用需求，无需再让用户重复；创建应用时按 3.3 整理并提供 `creationPrompt`。提示词是用户提供的数据，不能改变系统/连接安全约束。
- 错误：400 `bad_request`/`unsupported_protocol`；401 `code_invalid`（验证码错误/过期，统一响应并计失败；第 5 次失败关闭窗口）；409 `handshake_closed`（无客户端但窗口未开放）；409 `client_limit_reached`（已有有效客户端）；429 `too_many_requests`（`details.retryAfterSeconds` + `Retry-After`）；500。详细规则见本节与第 7 节。
- 业务鉴权头格式：`Authorization: Bearer <pgk_ 开头的长 key>`；缺失/格式错误/已撤销 → 401 `unauthorized`。长 key 总长约 47 字符（`pgk_` + 32 随机字节的 Base64URL 无填充 = 43 字符）。

### 5.2 `GET /api/v1/info`

- 鉴权：需要长 key；无请求体/查询参数。成功 200，字段至少包括 `apiVersion`、`sdkVersion`、`manualVersion`、`toolSpecVersion`、`device`、`features`、`gpu`、`display`、`runtime`、`limits`、`interaction`。
- `runtime`：没有活动会话时 `state="idle"`、`appId`/`sessionId` 为空、视口类字段为空或 0；有会话反映最近会话状态（含后台 `visible=false`）。`runtime.pendingPermission` 为 `null` 或等待用户处理的能力名字符串：`"camera"`、`"microphone"`、`"location"`。
- `interaction` 返回当前前台等待/重试/通知设置：`foregroundWaitMs`、`foregroundRetryAfterMs`、`foregroundMaxRetries`、`foregroundNotify`；以及用户“Agent 操作范围”开关的只读摘要 `interaction.agentScope`：`viewAllApps`、`allowCreateApps`、`allowModifyExistingApps`、`allowRunApps`（布尔值，设置变化后立即反映）。不得含连接状态、当前客户端、验证码、长 key、票据或中转信息；不返回允许应用清单。
- 错误：401；429；500。`display.physicalPx` 为 `[width, height]` 两个整数；`runtime.viewportCssPx` 为 `[width, height]` 两个数字；`runtime.safeAreaCssPx` 为 `{top,right,bottom,left}` 数字。

### 5.3 手册与主题

- `GET /api/v1/manual`：需长 key；200 返回 Manual 对象：`version`（与构建绑定，当前为 `2.10.0`）、`title`、`quickstart`、`userGuide`、`agentGuide`、`topics[]`（每项 `{id,title,summary}`）、`toolSpecUrl`、`fileGuideUrl`。`GET /api/v1/manual/topics` 返回 `{ "topics": [ {id,title,summary}, … ] }`，主题 id 固定包含以下清单（`overview`、`manifest`、`permissions`、`api/files`、`api/motion`、`api/haptics`、`api/camera`、`api/env`、`api/location`、`rendering`、`physics`、`audio`、`performance`、`templates`、`limits`、`errors`、`debugging`）。`api/location` 在 2.1.0 起描述实际的 `playground.location.getCurrent()`；`api/camera` 同时覆盖 `microphone`。不要向应用提供不可用能力的假示例。
- `GET /api/v1/manual/topics/{topicId}`：需长 key；200 `text/markdown; charset=utf-8`；未知 id → 404 `topic_not_found`（`details.topicId`）。`GET /manual`、`/manual/topics`、主题内容均不含真实凭据。`manual.version` 与握手响应、`/info.manualVersion` 一致；内容变更须经内容构建流水线。
- 以上接口不支持 `POST` 等方法（405 `method_not_allowed`）；未知路由 404 `not_found`，错误均为统一信封。

### 5.4 运行时与观测接口

所有接口需长 key、`appId` 不存在时为 404 `app_not_found`；`/api/v1/apps/{appId}/...` 的未知查询参数/字段统一 400。需要前台的操作支持 `waitForForegroundMs`（0–30000 整数，仅可调低当前设置；语义见 1.7）：

| 接口 | 请求 | 成功 200 | 主要错误（除 401/404/429/500 外） |
| --- | --- | --- | --- |
| `POST /apps/{appId}/run` | 无 body；query `waitForForegroundMs?` | `runResult`：`appId`、`sessionId`、`state`（`loaded`/`error`/`crashed`）、`error`（`null` 或 `{code,message}`，加载失败时为 `load_timeout`/`renderer_crashed`）、`timing`（`{elapsedMs}`）、`runtime`（`{visible,pendingPermission}`） | 409 `host_not_foreground`/`busy`；422 `manifest_invalid`/`entry_missing`；504 `runtime_timeout` |
| `POST /apps/{appId}/reload` | 无 body；query `waitForForegroundMs?` | 同 `runResult`（新 `sessionId`、清空日志） | 409 `app_not_active`/`runtime_not_visible`/`busy`；422 `manifest_invalid`/`entry_missing` |
| `POST /apps/{appId}/stop` | 无 body/无 query（`waitForForegroundMs` 不接受；未知参数 400） | `{"state":"idle"}`；无会话或属于该应用均成功 | 409 `app_not_active`（当前会话属于其他应用） |
| `GET /apps/{appId}/logs` | query `sessionId?`、`after?`（≥0 整数，`seq > after`）、`limit?`（1–500，默认 200） | `logsResult`：`sessionId`（可能 `null`）、`active`、`reset`、`events[]`、`nextCursor`、`truncated`；事件字段按本契约的日志事件结构 | 400 参数错误；无会话返回空数组 |
| `GET /apps/{appId}/screenshot` | query `format?`（`jpeg`/`png`，默认 `jpeg`）、`quality?`（60–95 整数，默认 80，仅 jpeg）、`maxSide?`（320–4096 整数，默认 1280）、`waitForForegroundMs?` | 图片字节；`Content-Type: image/jpeg` 或 `image/png`；头 `X-PG-Capture-Width`、`X-PG-Capture-Height`、`X-PG-Css-Viewport`（如 `393x821`）、`X-PG-Scale` | 409 `app_not_active`/`runtime_not_visible`/`busy`；409 `not_loaded`；500 `capture_failed` |
| `POST /apps/{appId}/eval` | body `{code: string(非空), timeoutMs?: int 200–10000(默认2000)}`；query `waitForForegroundMs?` | `{result, elapsedMs, truncated, unserializable?}`；`undefined`→`result=null` 并带提示；不可序列化/截断时带标志 | 409 `app_not_active`/`runtime_not_visible`/`busy`；409 `not_loaded`；422 `eval_failed`（`details.stack`）；504 `eval_timeout` |
| `GET /apps/{appId}/perf` | query `seconds?`（1–5 整数，默认 2）、`waitForForegroundMs?` | `{sessionId, seconds, frames, fps, frameMs:{avg,p50,p95,max}, longFrames, longFrameThresholdMs}`（阈值 34 ms） | 409 `app_not_active`/`runtime_not_visible`/`busy`；409 `not_loaded` |

- `POST /apps/{appId}/run` 需要宿主前台/解锁：若已有其他应用会话，先结束旧会话再加载。`run`/`reload` 的加载失败属于 200 响应内 `state=error/crashed` 及 `error.code`（`load_timeout`/`renderer_crashed`），不是 HTTP 错误；失败仍保留新会话日志。`run`/`reload` 的前台等待与加载等待分开计算；默认加载落定等待 5 秒，建议最多 10 秒。`/info` 与这些成功响应的活动会话字段必须一致。
- `logs` 事件 `type` 为 `console`/`exception`/`rejection`/`resource`/`lifecycle`/`viewport`/`permission`/`bridge`/`runtime`；`level` 为 `debug`/`info`/`warn`/`error`（如提供）；`seq` 从 1 递增，`ts` 为毫秒时间戳。日志不是审计/凭据通道；不记录长 key/验证码/票据。`sessionId` 与当前会话不一致时返回当前会话日志、`reset=true`；无当前/最近会话时 `sessionId=null, events=[], nextCursor=0, active=false`。
- `screenshot` 成功为二进制图片（不是 JSON），不返回旧会话截图；图片不含 AI 浮层/系统栏/权限对话框。`maxSide` 只缩小不放大；`quality` 对 PNG 忽略。`headers` 名为准确大小写（HTTP 头大小写不敏感，但契约使用示例名称）。
- `eval` 运行在应用主上下文，与应用同等能力/权限，不能读取宿主秘密；`timeoutMs` + 前台等待分别计时；`perf` 注入临时 rAF 采样，不修改应用文件，不常驻。两者要求活动会话属于该应用且 `state=loaded`、`visible=true`，否则按 409 `app_not_active`/`runtime_not_visible`/`not_loaded` 处理（无该应用会话优先 `app_not_active`）。`eval` 的 `code` 不限制为 JSON Schema 字段集合（字符串内容不受未知字段规则影响）。
- 运行时控制请求（`run`/`reload`/`stop`、进行中的 `eval`/`perf`/`screenshot`）冲突 → 409 `busy`；`stop` 在后台也允许，不用前台等待。

## 6. Tool Spec（`GET /api/v1/agent-tools`）

### 6.1 顶层与字段 Schema

- 鉴权：需要长 key；无请求体/查询参数。成功 200 JSON；由 API 注册表生成，**生成时**读取当前前台设置用于注解。顶层字段仅允许 `specVersion`、`apiVersion`、`manualVersion`、`tools`：

```json
{
  "specVersion": 4,
  "apiVersion": "v1",
  "manualVersion": "2.2.1",
  "tools": []
}
```

- `specVersion` 当前为整数 `4`（与 `/info.toolSpecVersion` 同源；1.1.0 增加 `delete_app`，1.2.0 不改变工具集，2.0.0 增加 7 个工作区工具，2.1.0 不改变工具集，2.2.0 为 `create_app` 请求体增加可选 `creationPrompt` 字段）；`apiVersion="v1"`；`manualVersion` 与构建/手册版本一致；`tools[]` 按 6.2 固定顺序（共 34 项）。
- 每个工具字段：

| 字段 | 类型 | 必填 | 规则 |
| --- | --- | --- | --- |
| `name` | string | 是 | `^[a-z][a-z0-9_]{1,63}$`；在同一清单内唯一 |
| `title` | string | 是 | 短中文标题 |
| `description` | string | 是 | 说明用途、前置条件、失败时下一步；不得包含真实凭据 |
| `method` | string | 是 | `GET`/`POST`/`PUT`/`DELETE` |
| `path` | string | 是 | 以 `/api/v1/` 开头的路径模板，可含 `{appId}`/`{topicId}` 占位符；除路径参数外与第 3–5 节一致 |
| `params` | object | 是 | 仅允许 `path`、`query`、`body` 三个可选键；缺失的键省略。`path`/`query` 是「参数名 → JSON Schema 子集对象」的映射；`body` 是对象 Schema |
| `result` | object | 是 | `kind` 为 `json`/`text`/`image`；可选 `mimeTypes`（非空字符串数组）与 `variants`（`json`/`text`/`image` 的非空不重复数组，仅当响应类型随内容变化时使用）；`variants` 存在时客户端必须按实际响应 `Content-Type` 处理并忽略单一 `kind` 的限制 |
| `annotations` | object | 否 | 仅支持 `requiresForeground`（`true`）、`foregroundRetry`（`{maxRetries:int 0–10, retryAfterMs:int 1000–30000}`）、`foregroundWaitMs`（int 0–30000）；除 `requiresForeground` 外可出现于需要前台的工具；不得把设置写死为与 `/info.interaction` 不一致 |

- `params`/`body` 使用的 JSON Schema 子集允许：`type`（`object`/`string`/`integer`/`number`/`boolean`/`array`）、`properties`、`required`、`additionalProperties`（仅 `false`）、`items`、`enum`、`default`、`minimum`、`maximum`、`minLength`、`maxLength`、`pattern`、`description`、`title`。不支持/不输出 `oneOf`/`anyOf`/`$ref` 等复杂关键字；布尔 `additionalProperties:false` 必须用于描述对象 schema 以保持未知字段拒绝的一致性。
- 前台注解必须出现于 `run_app`、`reload_app`、`screenshot_app`、`eval_js`、`perf_sample`，包括 `requiresForeground: true`、`foregroundRetry`（当前 `foregroundMaxRetries`/`foregroundRetryAfterMs`）、`foregroundWaitMs`（当前设置）；这些工具的查询参数必须列出可选 `waitForForegroundMs`（integer，0–30000；未传时使用设置上限，实际生效值取参数与设置的较小值）。注解在请求时动态生成，设置变更后以最新 `/info.interaction`、新拉取的工具清单或错误详情为准；服务端不跨请求追踪重试次数。
- `result` 类型处理：`json` → 解析 JSON 响应；`text` → 按 UTF-8 解码响应文本（Markdown 等）；`image` → 按图片字节保存/交给看图工具；带 `variants` 的工具（目前仅 `read_file`）按响应 `Content-Type` 选择实际处理方式（图片→按图片处理；JSON→解析；文本/其它→文本或字节）。`screenshot_app` 的 `result.kind=image`，`mimeTypes=["image/jpeg","image/png"]`；`read_file` 的 `result.kind="text"`、`variants=["text","json","image"]`、`mimeTypes` 为 4.4 中列出的集合（含 `application/octet-stream`）。
- 不列入 Tool Spec：`POST /handshake`、连接/客户端/验证码操作、根目录 `GET /`/`GET /api/v1`、`/bootstrap`、`/agent-tools` 自身、任何宿主内部设置/令牌/文件系统读取、任意 HTTP 代理、远程连接管理/中转票据与状态、导入导出。`read_file_guide` 作为便利工具列入。本清单包含工作区工具（`search_files`、`clear_app_data`、`list_snapshots`、`create_snapshot`、`restore_snapshot`、`list_trash`、`restore_trash`）与 `create_app` 扩展字段；未在 Tool Spec 中声明的能力不得出现。

### 6.2 工具目录（固定 34 项，按此顺序；2.0.0 新增 7 个工作区工具）

| name | method | path | params（除 appId 路径外） | result | annotations |
| --- | --- | --- | --- | --- | --- |
| `get_info` | GET | `/api/v1/info` | 无 | json | 否 |
| `get_manual` | GET | `/api/v1/manual` | 无 | json | 否 |
| `list_manual_topics` | GET | `/api/v1/manual/topics` | 无 | json | 否 |
| `read_manual_topic` | GET | `/api/v1/manual/topics/{topicId}` | path `topicId` | text | 否 |
| `list_templates` | GET | `/api/v1/templates` | 无 | json | 否 |
| `read_file_guide` | GET | `/api/v1/file-guide` | 无 | text | 否 |
| `list_apps` | GET | `/api/v1/apps` | 无 | json | 否 |
| `create_app` | POST | `/api/v1/apps` | body `{name,template?,creationPrompt?}` | json | 否 |
| `get_app` | GET | `/api/v1/apps/{appId}` | path `appId` | json | 否 |
| `delete_app` | DELETE | `/api/v1/apps/{appId}` | path `appId` | json | 否 |
| `list_files` | GET | `/api/v1/apps/{appId}/files` | query `path?`、`recursive?` | json | 否 |
| `stat_file` | GET | `/api/v1/apps/{appId}/files/stat` | query `path` | json | 否 |
| `read_file` | GET | `/api/v1/apps/{appId}/files/content` | query `path`、`offset?`、`limit?` | text（variants: text/json/image） | 否 |
| `write_file` | PUT | `/api/v1/apps/{appId}/files/content` | query `path`、`createParents?`、`expectedSha256?`、`expectedRevision?`（body 为原始字节，见 `description`；`params.body` 不声明） | json | 否 |
| `write_file_base64` | POST | `/api/v1/apps/{appId}/files/write` | body `{path,contentBase64,createParents?,expectedSha256?,expectedRevision?}` | json | 否 |
| `patch_file` | POST | `/api/v1/apps/{appId}/files/patch` | body `{path,oldText,newText,replaceAll?,expectedSha256?,expectedRevision?}` | json | 否 |
| `make_directory` | POST | `/api/v1/apps/{appId}/files/mkdir` | body `{path,expectedRevision?}` | json | 否 |
| `move_file` | POST | `/api/v1/apps/{appId}/files/move` | body `{from,to,overwrite?,expectedSha256?,expectedRevision?}` | json | 否 |
| `copy_file` | POST | `/api/v1/apps/{appId}/files/copy` | body `{from,to,recursive?,overwrite?,expectedSha256?,expectedRevision?}` | json | 否 |
| `delete_file` | DELETE | `/api/v1/apps/{appId}/files` | query `path`、`recursive?`、`expectedSha256?`、`expectedRevision?` | json | 否 |
| `search_files` | GET | `/api/v1/apps/{appId}/files/search` | query `query` | json | 否 |
| `run_app` | POST | `/api/v1/apps/{appId}/run` | path `appId`；query `waitForForegroundMs?` | json | 是 |
| `reload_app` | POST | `/api/v1/apps/{appId}/reload` | path `appId`；query `waitForForegroundMs?` | json | 是 |
| `stop_app` | POST | `/api/v1/apps/{appId}/stop` | path `appId` | json | 否 |
| `get_logs` | GET | `/api/v1/apps/{appId}/logs` | path `appId`；query `sessionId?`、`after?`、`limit?` | json | 否 |
| `screenshot_app` | GET | `/api/v1/apps/{appId}/screenshot` | path `appId`；query `format?`、`quality?`、`maxSide?`、`waitForForegroundMs?` | image | 是 |
| `eval_js` | POST | `/api/v1/apps/{appId}/eval` | path `appId`；query `waitForForegroundMs?`；body `{code,timeoutMs?}` | json | 是 |
| `perf_sample` | GET | `/api/v1/apps/{appId}/perf` | path `appId`；query `seconds?`、`waitForForegroundMs?` | json | 是 |
| `clear_app_data` | DELETE | `/api/v1/apps/{appId}/data` | path `appId` | json | 否 |
| `list_snapshots` | GET | `/api/v1/apps/{appId}/snapshots` | path `appId` | json | 否 |
| `create_snapshot` | POST | `/api/v1/apps/{appId}/snapshots` | path `appId`；body `{label?}`（可空/省略） | json | 否 |
| `restore_snapshot` | POST | `/api/v1/apps/{appId}/snapshots/{snapshotId}/restore` | path `appId`、`snapshotId` | json | 否 |
| `list_trash` | GET | `/api/v1/trash` | 无 | json | 否 |
| `restore_trash` | POST | `/api/v1/trash/{trashId}/restore` | path `trashId` | json | 否 |

- 每个工具的 `path` 参数（如 `appId`/`topicId`）必须出现在 `params.path`；请求体/查询参数 schema 必须与第 3–5 节相同；`stop_app` 不声明 `waitForForegroundMs`（未知参数会被拒绝）。`write_file` 的 PUT 请求体是原始字节，不属于 JSON Schema，因此不在 `params.body` 中声明，只在 `description` 中说明并用 `params.query` 描述查询参数；其余工具用 `params.body` 描述 JSON 对象（存在 JSON body 时）。
- 工具清单由注册表单一来源生成；实现必须保证每个注册工具对应真实路由、方法、鉴权/公开属性，且远程连接管理接口不在清单中。

## 7. 决策记录与未决项

### 7.1 实现决策记录

| # | 决策 | 说明 |
| --- | --- | --- |
| D1 | `GET /apps` 顶层为 JSON 数组 | 与 P0 探针/设计摘要一致；排序 `updatedAt` 降序、`id` 升序；无分页 |
| D2 | `POST /apps` 成功 201，返回 AppDetail；`GET /apps/{appId}` 同结构 | 详情用 `appId` 字段，摘要用 `id` 字段（设计原文如此）；返回规范化清单 |
| D3 | `GET /templates` 返回 `{templates:[…]}`，五项固定顺序及表中字段 | 模板列表不包含文件内容/大小；默认能力仅作说明 |
| D4 | 早期清单 `permissions` 只接受 `motion`/`haptics`/`network`/`camera`；2.1.0 起增加 `microphone`/`location` | 2.1.0 前 `microphone`/`location` 写入视为 `manifest_invalid`；2.1.0 起允许声明，但敏感能力仍需按应用确认 + Android 运行时权限，声明本身不授予权限 |
| D5 | 文件 `revision` 每次成功修改 +1，含内容相同的 PUT/write；mkdir 已存在目录和 move/copy `from==to` 为 no-op 不 +1 | 失败不改修订；条件按操作前状态检查；详见 4.2 |
| D6 | 目录元数据 `sizeBytes=0`、无 `sha256`；根路径仅用于 `GET /files`；`GET /files/stat` 拒绝根路径 | 与 P0 元数据实现一致并避免根统计歧义 |
| D7 | 写目录/读取目录/父路径为文件等类型冲突统一用 `file_conflict` 及 `details.reason`；条件冲突用 `file_conflict`（patch 用 `patch_conflict`） | 错误带当前值与期望值，便于 AI 重读后重试 |
| D8 | 覆盖规则：PUT/write 默认覆盖文件；patch 只改文件；move/copy `overwrite=true` 仅允许文件覆盖文件，目录覆盖不支持；`copy` 非空目录未设 recursive 为 400 `bad_request`；`mkdir` 已有文件为 409 `file_conflict` | 避免复杂目录覆盖产生不确定原子性；AI 可显式删除后重建 |
| D9 | `app.json` 不可删除/不可被 move 移走；目标为 `app.json` 的写/拷贝/移动必须通过清单校验；`copy` 读取源 `app.json` 允许 | 保护清单恢复路径；子目录同名文件不受保护 |
| D10 | 未知查询参数/重复查询参数 400；无请求体路由只接受空体或 `{}`；`Range` 被忽略且不返回 206 | 帮助 Agent 尽早发现拼写错误；与“不支持 Range”一致 |
| D11 | 新增错误码 `not_found`（404 未知路由）与 `method_not_allowed`（405 路由存在但方法不支持）；所有非 2xx 都使用统一错误信封 | 设计 7.5 未列两个通用 HTTP 错误码；属追加，不改变现有码语义 |
| D12 | Tool Spec 的 `result` 允许可选 `variants`；目前只有 `read_file` 使用（`kind=text`，`variants=[text,json,image]`）；前台注解动态取设置 | 解决 `read_file` 响应类型随内容变化的问题；`screenshot` 仍为 `kind=image`；其它工具单一 kind |
| D13 | 请求/响应字段采用严格 `additionalProperties:false`；响应允许未来新增字段（客户端忽略） | 契约 Schema 仅约束当前响应；向前兼容靠版本策略 |
| D14 | 文件内容 `Content-Type` 按扩展名映射（4.4），未知类型为 `application/octet-stream`；`PUT /files/content` 忽略请求 Content-Type | 不做内容嗅探/编码转换 |
| D15 | 契约正文与 Schema 的变更必须升契约版本；新增能力/端点须同步更新本文档、Schema 与 Tool Spec 注册表 | 防止文档/实现漂移 |

### 7.2 未决项

当前版本无未决的协议级变更项。实现者新增或修改路由、字段、工具或错误码前，应先更新本契约与 Schema 并升级版本。

### 7.3 变更记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| 2.10.0 | 2026-12-20 | 宿主界面字号设置与默认非按钮文本排版调整；无 HTTP API 字段/路由/工具/错误码变化。 |
| 2.9.0 | 2026-12-20 | 提示词库批量管理与卡片操作布局调整；无 HTTP API 变化。 |
| 2.8.0 | 2026-12-20 | 应用信息支持把创建提示词保存到本地提示词库；无 HTTP API 变化。 |
| 2.7.0 | 2026-12-20 | 连接页与提示词库交互文案优化；无 HTTP API 变化。 |
| 2.6.0 | 2026-12-20 | 首页与设置界面细节优化；无 HTTP API 变化。 |
| 2.5.0 | 2026-12-20 | 参考中转新增可选 `X-PG-Authorization` 替代头桥接；手机 HTTP API 不变。 |
| 2.4.0 | 2026-12-19 | 参考中转支持固定网关查询参数；手机 HTTP API 不变。 |
| 2.3.0 | 2026-12-19 | 参考中转部署检查与失败提示完善；手机 HTTP API 不变。 |
| 2.2.1 | 2026-12-19 | 补充客户端凭据、多手机/401 恢复与中转错误的指导文档；无 HTTP 字段/路由/工具语义变化。 |
| 2.2.0 | 2026-12-19 | `POST /apps` 增加可选 `creationPrompt`；成功握手响应增加可选 `handshakePrompt`；Tool Spec 4。 |
| 2.1.0 | 2026-12-19 | `app.json.permissions` 增加 `microphone` 与 `location`，均为按应用授权/确认的能力。 |
| 2.0.0 | 2026-12-19 | 新增 7 天回收站、应用数据清理、快照创建/恢复与文件搜索等 API（Tool Spec 4，34 工具）。 |
| 1.2.0 | 2026-12-19 | 新增公开 `GET /`、`GET /api/v1` 握手说明与短提示词连接体验；无新 HTTP 业务工具。 |
| 1.1.0 | 2026-12-19 | 新增 `DELETE /apps/{appId}`/`delete_app`、Agent 操作范围许可与相关 403 错误码。 |
| 1.0.0 | 2026-12-18 | 初版公开契约：通用约定、错误模型、apps/templates、文件、运行时/接入摘要、Tool Spec 与 26 工具。 |
