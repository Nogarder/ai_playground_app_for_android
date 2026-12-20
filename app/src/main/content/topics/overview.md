# 平台概览

AI Playground 在 Android 手机上运行本地（WLAN）HTTP 服务与 WebView 应用运行时。用户把连接页的一句短提示词（如 `尝试连接 http://192.168.1.36:8765，口令 574969`）发给 Agent；Agent 访问该地址的根目录（`GET /`）读取握手说明，用 6 位口令完成握手，获得仅在当前连接会话有效的长 key，再用普通 HTTP 创建应用、读写文件、运行与观测。

## 角色与边界

| 角色 | 职责 |
| --- | --- |
| 用户 | 在手机上开始/关闭/重置连接，复制连接提示词发给 Agent，允许 Agent 的网络访问请求，处理相机等权限确认，保持手机解锁与宿主前台 |
| 外部 Agent | 使用自身已有的 HTTP（L1）或 HTTP + shell/本地文件（L2）能力按 Bootstrap 操作；不需要 helper、命令行工具、插件或 MCP |
| 手机宿主 | 管理连接与单客户端、文件工作区、WebView 运行时、离线共享库、日志与截图；界面与手册为中文，API 消息为英文 |

## 连接与能力范围

- 连接方式可选“自动”或“仅本地（WLAN）”；远程访问默认关闭，仅在连接页手动开启并配置中转或公网隧道后生效。
- 能力清单：`motion`、`haptics`、`network`、`camera`、`microphone`（标准 `getUserMedia({audio})`）与 `location`（`playground.location.getCurrent()` 单次定位，需按应用确认与 Android 权限）。
- 当前内容版本：Manual `{{MANUAL_VERSION}}`、SDK `{{SDK_VERSION}}`、API `{{API_VERSION}}`、契约 `{{CONTRACT_VERSION}}`、Tool Spec `{{TOOL_SPEC_VERSION}}`（共 {{TOOL_COUNT}} 项工具）。

## Agent 工作闭环

1. 按 `bootstrap` 口令解析连接票据（`PGT1.`），尝试 `lan` 地址，读取本机凭据或直接握手。
2. 握手成功后读取 `GET /api/v1/manual`、`GET /api/v1/agent-tools`、`GET /api/v1/info`；不能执行 shell 或不能编辑本地文件时读取 `GET /api/v1/file-guide`。成功握手响应若包含可选的 `handshakePrompt`（契约 2.2.0），把它视为用户已给出的本次应用需求，直接开始创建；未收到则按用户消息中的实际请求。
3. `GET /api/v1/templates` → `POST /api/v1/apps`（由 Agent 自行整理并提供 `creationPrompt`）→ 文件 API 写入 → `POST /api/v1/apps/{appId}/run`。
4. 用 `GET /api/v1/apps/{appId}/logs`、`GET .../screenshot`、`POST .../eval`、`GET .../perf` 观察，修改后 `POST .../reload`，完成后可 `POST .../stop`。
5. 遇到前台/锁屏错误按结构化 `details` 提醒用户并重试；遇到权限弹窗参考 `runtime.pendingPermission` 与 `permission` 日志请用户处理。

诊断入口见 `debugging` 主题，完整错误见 `errors` 主题。
