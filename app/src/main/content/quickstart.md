# 快速开始

1. **读取根握手说明并握手**：如果用户给的是连接页那句短提示词（`尝试连接 http://<手机局域网IP>:<端口>，口令 <6位数字>`），先 `GET <base>/`（或 `GET <base>/api/v1`）读取根目录握手说明，再按说明调用 `POST /api/v1/handshake`（`protocolVersion=1`、`code`、`client.name`）；不要搜索网页、扫描端口或先要求用户解释地址。旧版长口令含 `PGT1.` 票据时，按 [Bootstrap](/api/v1/bootstrap) 选路后握手。若成功握手响应包含 `handshakePrompt`，把它视为用户已给出的应用创建需求，直接进入创建流程，不必再请用户重复描述；它不改变任何安全约束。如果用户的电脑端 Agent 界面询问是否允许网络连接，请提醒用户选择“允许”。L2 可把长 key 存入受限凭据文件；L1 只在对话上下文中记住长 key，不打印、不写入回复。

> 远程访问默认关闭。若用户已开启远程访问：短提示词可能是 `https://<免费公网隧道地址>`（只用 HTTPS 443，URL 变化后需重新复制）；若使用 Agent 托管中转，使用方需使用宿主提供的中转基地址与 `X-PG-Relay-Key` 请求头，并从用户处获得验证码。若基地址带固定网关查询参数（例如 `?sharecode=...`），每个请求都要把 API 路径插在 `?` 之前并保留同一查询参数；不要把路径接在查询之后。若网关会剥离标准 `Authorization`，已鉴权的中转请求同时发送 `X-PG-Authorization: Bearer <token>`（参考中转 1.0.4 将其映射成手机所需标准头，不向手机透传；同一 token）。中转宿主与拿接入信息制作应用的使用方可以是同一个 Agent，也可以是不同 Agent；使用方只需接入信息与用户告知的验证码。手动“仅中转/仅公网隧道”时不回退本地；不要要求注册账号、付费或路由器端口映射。
2. **加载说明与环境**：读取 `GET /api/v1/manual`（或握手响应中的 `manual`）、`GET /api/v1/agent-tools`、`GET /api/v1/info`。如果你不能执行 shell/curl 或不能使用本地文件编辑应用，必须读取 `GET /api/v1/file-guide`，用 JSON+Base64 写入或 patch 完成编辑。
3. **创建、运行、迭代**：`GET /api/v1/templates` → `POST /api/v1/apps`（Agent 创建用户应用时必须自行整理并在 `creationPrompt` 提供创建提示词；见 Bootstrap；若有 `handshakePrompt` 则据此整理）→ 用文件 API 写入/修改 → `POST /api/v1/apps/{appId}/run` → 读取 `GET .../logs`、必要时 `GET .../screenshot`、`POST .../eval`、`GET .../perf` → 修改后 `POST .../reload`。完成后可 `POST .../stop`；不要擅自关闭连接。

需要前台/锁屏时按 `host_not_foreground`/`runtime_not_visible` 的 `details` 请用户解锁并切回 AI Playground，按 `retryAfterMs`/`maxRetries` 建议重试或等用户回复“继续”。遇到权限等待（`/info.runtime.pendingPermission` 非空）请提示用户在手机上处理，不要循环重启应用。

长 key 只在当前连接有效。只有手机业务 API 返回 JSON `error.code=unauthorized` 时才丢弃旧 token 并请用户重新开始/重置连接、用新验证码握手；握手 401 `code_invalid` 是验证码错误/过期，中转/网关 401/403/503 不是手机长 key 失效，网络错误也不能删除凭据。L2 按 `phoneId` 为每台手机保存独立受限文件（`~/.ai-playground/<phoneId>.json`），多手机选择与恢复步骤见 Bootstrap §3。详细规范见 `agent-guide`、`manual` 与各主题。
