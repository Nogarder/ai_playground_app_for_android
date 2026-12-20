# AI Playground 中转协议 v1（Agent 托管中转）

状态：**v1.0（参考实现 1.0.4，依赖 `ws` 8.23.3）**。本文件定义 Agent 托管中转与手机 App 客户端（`com.aiplayground.host.remote`）之间的线协议，以及使用方通过中转访问手机 HTTP API 的约定。

范围：**Agent 托管中转**。配对方式为用户手动转述手机屏幕上的 6 位一次性验证码。手机 HTTP API 的业务语义以 [API_CONTRACT.md](<API_CONTRACT.md>) 为准；中转只改变传输路径，不改变业务语义。

## 1. 角色与基地址

- **中转宿主**：部署参考 Node 服务的 Agent/环境，持有 `agentKey` 和 `phoneKey`，生成并交付 `PGR1.` 票据与对使用方的接入信息。中转 URL 必须在公网使用 HTTPS 443（WSS 也是 443）；可带部署路径，例如 `https://relay-host.example/r/abc123`。本地联调仅在回环地址允许 `http://`/`ws://`。
- **手机 App**：用 `PGR1.` 中的 `phoneKey` 主动出站，优先 WSS，失败或断开后改用 HTTPS 长轮询；把收到的每个请求转发给本机 `127.0.0.1:<localPort>` 的手机 API，并把原始状态码/响应头/响应体返回中转。
- **使用方 Agent**：只需 L1 HTTP，以 `X-PG-Relay-Key: <agentKey>` 访问 `<relayUrl><手机 API 路径>`（例如 `<relayUrl>/api/v1/bootstrap`、`<relayUrl>/api/v1/handshake`）。与宿主可以是同一个 Agent，也可以是另一个 Agent。
- **固定内部路径**（相对于 `relayUrl`，以斜杠开头）：
  - 手机 WSS：`wsUrl`，参考实现为 `<relayUrl>/pg/phone`
  - 手机长轮询：`pollUrl`，参考实现为 `<relayUrl>/pg/phone/poll`
  - 手机响应回传：`responseUrl`，参考实现为 `<relayUrl>/pg/phone/response`
  - `/pg/*` 仅供手机侧协议使用，不作为使用方 Agent 的业务路径。

## 2. PGR1 票据与接入信息

`PGR1.` 由 `v=1` 的 JSON 载荷做无填充 Base64URL 编码后加前缀组成（示例中的钥匙都是占位符，不是真实凭据）：

```json
{
  "v": 1,
  "kind": "pg-relay-ticket",
  "relayUrl": "https://relay-host.example/r/abc123",
  "wsUrl": "wss://relay-host.example/r/abc123/pg/phone",
  "pollUrl": "https://relay-host.example/r/abc123/pg/phone/poll",
  "phoneKey": "<phoneKey>",
  "issuedAt": "2026-12-17T12:00:00.000Z"
}
```

- `relayUrl`：中转基地址，不带末尾斜杠。公网必须是 HTTPS 443。
- `wsUrl`/`pollUrl`：至少提供一个；公网分别必须是 WSS 443 / HTTPS 443。参考实现两个都输出。
- `phoneKey`：随机、足够长（参考实现为 32 随机字节 Base64URL，前缀 `pk_`）。只给手机；**不包含在**给使用方的接入信息里。
- `agentKey`：**不放进 PGR1**；由宿主另行交给使用方（建议同为随机 32 字节 Base64URL，前缀 `ak_`）。
- `issuedAt`：信息性时间戳，不参与鉴权。PGR1 不包含手机长 key、验证码或 Agent 接入密钥。
- 给使用方的**接入信息**（纯文本/JSON 均可，属于敏感信息，只交给用户信任的使用方）至少包含：
  - `relayUrl`
  - `X-PG-Relay-Key: <agentKey>`
  - 先 `GET <relayUrl>/api/v1/bootstrap` 并遵循其指引的说明
- 参考实现在启动时向宿主标准输出打印 `PGR1.<...>` 和接入信息；宿主应把它们转交给用户，不写入仓库或长期日志。

## 3. 使用方 Agent 的 HTTP 代理

使用方对 `<relayUrl><path>` 发起任意 HTTP 方法，带 `X-PG-Relay-Key: <agentKey>`。中转按以下规则处理：

1. 校验 `agentKey`（常量时间比较）。缺失/错误 → `401 relay_unauthorized`。
2. 不在 `/pg/*` 下的路径作为业务请求：读取原始请求体（上限 `MAX_BODY_BYTES`，参考默认 48 MiB），生成唯一 `id`，把方法、路径、查询串和头转发给手机。
3. 转发的请求头会移除逐跳头（`connection`、`keep-alive`、`proxy-*`、`te`、`trailer`、`transfer-encoding`、`upgrade`）、`host`、`content-length`，以及 `x-pg-relay-key`、`x-pg-phone-key`、`x-pg-envelope` 和客户端传入的 `x-forwarded-prefix`。`authorization`（手机长 key）、`content-type`、`accept`、`accept-encoding` 等业务头原样转发。
3a. **根目录说明的公开基地址**：中转必须以自己的公网部署信息覆盖写入以下转发头给手机：`X-Forwarded-Host: <publicBase.host>`、`X-Forwarded-Proto: https|http`（来自公网部署协议；公网必须是 `https`）、可选 `X-Forwarded-Prefix: <BASE_PATH>`（部署路径，如 `/r/abc123`，无路径省略）。手机本地 API 的 `GET /` 与 `GET /api/v1` 根目录说明据此显示公开基地址（含部署路径），不显示回环地址；这些头只影响说明文本，不参与鉴权。
4. 手机本地 API 可并发处理多个请求；中转按请求 `id` 匹配响应，不要求顺序返回。
5. 中转把手机返回的 HTTP 状态码、响应头（同样过滤逐跳头和 `content-length`）和原始响应体返回给使用方；二进制不做 Base64 转换。参考实现补回准确的 `content-length`。
6. 手机业务错误（如 `401 unauthorized`、`409 file_conflict`）原样透传；中转自己的错误使用独立的 `relay_*` 错误码，见第 6 节。

转发给手机的业务路径为去掉 `relayUrl` 部署路径后的 `<path>`（如 `/api/v1/info`），查询串保持原样（不含前导 `?`）。

## 4. 手机侧：HTTPS 长轮询

所有手机请求都带 `X-PG-Phone-Key: <phoneKey>`。不匹配 → `401 relay_unauthorized`。

### 轮询请求

`GET <pollUrl>?wait=<ms>`，`wait` 可省略，范围 0–25000 ms（参考实现按此截断）。

- 有业务请求待取：`200 OK`
  - 响应头 `X-PG-Envelope: <base64url(请求元数据 JSON)>`
  - 响应头 `Content-Type: application/octet-stream`
  - 响应体：原始请求体字节（没有正文时为空）
- 等待期间没有请求：`204 No Content`，手机立即发起下一次轮询。
- 参考实现同一时刻可接受多个轮询请求但每个手机请求只交给一个轮询；正常手机客户端使用单轮询循环即可。

请求元数据 JSON：

```json
{
  "v": 1,
  "type": "request",
  "id": "r_<random-id>",
  "method": "POST",
  "path": "/api/v1/apps/demo-app/files/patch",
  "query": "",
  "headers": {
    "authorization": "Bearer pgk_<redacted>",
    "content-type": "application/json; charset=utf-8"
  }
}
```

`id` 唯一，`method` 为大写 HTTP 方法，`path` 以 `/` 开头，`query` 为不含前导 `?` 的原始查询串；`headers` 的值均为字符串且键名小写。

### 响应回传

`POST <responseUrl>`：

- 头：`X-PG-Phone-Key: <phoneKey>`、`X-PG-Envelope: <base64url(响应元数据 JSON)>`、`Content-Type: application/octet-stream`
- 体：手机 API 的原始响应体字节
- 成功：`204 No Content`
- 响应元数据：

```json
{
  "v": 1,
  "type": "response",
  "id": "r_<same-id>",
  "status": 200,
  "headers": {
    "content-type": "application/json; charset=utf-8",
    "etag": "\"<sha256>\"",
    "x-pg-revision": "2"
  }
}
```

- 未知 `id` → `404 relay_request_not_found`；缺少/非法信封 → `400 relay_bad_envelope`；认证失败 → `401 relay_unauthorized`。
- 响应体与请求体一样使用原始字节，不放进 JSON/Base64 信封，避免 32 MiB 文件膨胀。

## 5. 手机侧：WSS

`WebSocket` 连接到 `wsUrl`，握手请求带 `X-PG-Phone-Key: <phoneKey>`。缺失/错误在升级阶段返回 HTTP 401。参考实现只接受这条路径的 WebSocket 升级。

- **二进制帧格式**（请求与响应相同）：

```
4 字节大端无符号整数 metaLen
metaLen 字节的 UTF-8 JSON 元数据
原始请求/响应体字节（可为零长度）
```

- 元数据字段与长轮询一致（`v`、`type`、`id`、`method`、`path`、`query`、`headers` / `v`、`type`、`id`、`status`、`headers`）。
- 文本帧忽略；畸形二进制帧忽略（其对应请求最终超时，不会串扰其他请求）。
- 参考实现每 15 秒发 WebSocket Ping；手机应回复 Pong（或由客户端库自动回复）。连接断开后手机应重连；优先 WSS，失败时回退长轮询。
- 一条 WSS 连接承载并发请求；响应按 `id` 关联，可乱序完成。参考实现新连接会替换旧手机连接（旧连接关闭）。

## 6. 错误、超时与限额

中转自身的错误体：

```json
{"error":{"code":"relay_phone_offline","message":"The phone is not connected to this relay.","hint":"..."}}
```

| HTTP | code | 含义 |
| --- | --- | --- |
| 400 | `relay_bad_request` | 请求体读取失败/URL 非法 |
| 400 | `relay_bad_envelope` | 手机信封的元数据非法 |
| 401 | `relay_unauthorized` | 缺失/错误的 `X-PG-Relay-Key` 或 `X-PG-Phone-Key` |
| 404 | `relay_not_found` / `relay_request_not_found` | 部署路径/内部路径/请求 id 不存在 |
| 413 | `relay_request_too_large` | 请求或手机响应超过 `MAX_BODY_BYTES` |
| 503 | `relay_phone_offline` | 手机没有可用通道（含最近在线但超过接入宽限） |
| 504 | `relay_timeout` | 手机已收到请求但未在请求超时内响应 |
| 500 | `relay_internal_error` | 中转内部错误 |

参考默认值（可由部署环境变量覆盖）：`REQUEST_TIMEOUT_MS=60000`（本地联调可设为 120000）、`PHONE_ATTACH_TIMEOUT_MS=3000`（最近在线但无活跃通道时最多等待手机重新接入）、`PHONE_ONLINE_GRACE_MS=15000`、`POLL_MAX_WAIT_MS=25000`、`MAX_BODY_BYTES=48 MiB`、`WS_MAX_PAYLOAD=64 MiB`。手机离线后，下一次 Agent 请求在接入宽限内返回 `503 relay_phone_offline`（参考实测约 3 秒）；已交给手机但手机无响应的请求在请求超时后返回 `504 relay_timeout`。

### 6.1 完整公网地址、固定网关查询参数与代理前缀

- `PUBLIC_BASE_URL` 必须是**用户/使用方实际访问的完整公网 HTTPS 443 地址（含平台部署路径前缀）**；票据的 `relayUrl`、`wsUrl`、`pollUrl` 都由它派生。只填平台域名根、遗漏部署路径、填内部地址/预览地址或平台未公开访问，会导致手机请求被前置网关返回 HTML 403/404（例如“链接不完整”），而不是参考实现的 JSON 错误。宿主交付票据前必须从公网独立验证：`GET <base>/api/v1/bootstrap` 与 `GET <base>/pg/phone/poll?wait=0` 均返回 JSON HTTP 401 `relay_unauthorized`（无 key 时）；有合法 `agentKey` 手机离线时为 JSON 503 `relay_phone_offline`。若得到 HTML 403/404/登录页/网关页，不得宣称部署成功，应先修复地址/公开访问/路径转发或重新部署。
- 部分平台的反向代理在转发到 Node 进程前会剥离部署路径前缀；参考实现 1.0.1 起支持 `PROXY_STRIPS_PREFIX=1` 同时接受带前缀和被剥离前缀的 HTTP/升级路径（票据仍发布含完整路径的公网 URL）。代理保留路径时不设置该变量。部署提示词与内嵌参考实现同步更新。
- **固定网关查询参数适配（参考实现 1.0.3；取代 1.0.2 对查询参数的一律拒绝）**：某些平台网关要求所有公网 HTTP 与 WSS 请求都带同一个**固定查询参数**（例如 `?sharecode=...`，即平台分享链接中的查询串）。此时 `PUBLIC_BASE_URL` 可以是 `https://host[:443][/path]?sharecode=...`：查询串必须非空、≤1024 字符、包含命名参数、无控制字符；仍禁止 `#fragment` 与用户名/密码。参考中转会把完整查询串保留在票据的 `relayUrl`/`wsUrl`/`pollUrl` 及手机响应地址中，并在把使用方 Agent 请求转发给手机 API 前，剥离与 `PUBLIC_BASE_URL` 同名的查询键（避免手机 API 把网关参数当成未知 API 参数）；`wait` 等业务查询保留。网关查询键属于保留键，不得与手机 API 查询参数同名。真实平台须确认该固定参数对不带浏览器 Cookie 的普通 HTTP 客户端与 WSS 有效：若平台仍要求浏览器会话 Cookie、登录/授权页、临时一次性链接或 JS 挑战，**属于环境不满足**，宿主应直接如实报告失败、停止部署、不输出 PGR1，不得伪造成功。查询参数会出现在票据 URL、接入信息与可能日志中，按敏感访问凭据处理（不要公开粘贴）；固定参数可能被平台轮换/失效，非长期稳定接口。
- **使用方 Agent URL 构造规则**：当 `relayUrl` 含固定网关查询串时，每个 HTTP API 请求必须把 API 路径插在 `?` **之前**并保留同一查询串，例如 `relayUrl=https://host/path?sharecode=XYZ` 时请求 `GET https://host/path/api/v1/bootstrap?sharecode=XYZ`；带额外参数（如 `wait=0`、`probe=longpoll`）用 `&` 追加（`.../pg/phone/poll?wait=0&sharecode=XYZ` 顺序可按 URL 规则）。不得写成 `https://host/path?sharecode=XYZ/api/v1/...`，不得省略或改写查询值；宿主提示词必须把正确 Bootstrap URL/构造规则交给独立使用方 Agent。
- **票据与手机端校验**：`RelayTicketParser` 允许 `relayUrl`/`wsUrl`/`pollUrl` 携带固定查询，但要求三者的原始查询串一致，否则拒绝票据；`responseUrl` 从带查询的 `pollUrl` 正确去掉 `/poll` 后加 `/response` 并保留查询；`RelayClient` 的长轮询 URL 在已有查询时用 `&wait=...`。参考中转在转发请求头时加入 `X-PG-Gateway-Query`，手机 `/api/v1` 根指南据此把握手、文件指南与 Bootstrap 绝对地址写成“路径 + `?查询`”，不丢网关参数。手机“中转地址（可选覆盖）”与部署宿主提示词同样允许固定网关查询参数，仍拒绝 `#` 片段、用户信息和非法路径。
- **版本说明**：参考实现 1.0.2 曾对含查询参数的 `PUBLIC_BASE_URL` 启动即拒绝，1.0.3 起改为保留/转发前剔除固定查询。部署提示词同步更新，仍要求宿主在交付 PGR1 前从公网独立验证：带固定查询的 `GET <基址>/api/v1/bootstrap` 与 `GET <基址>/pg/phone/poll?wait=0`（无 key）返回 JSON HTTP 401 `relay_unauthorized`，合法 `agentKey` 手机离线时返回 JSON 503 `relay_phone_offline`，而不是 HTML 403/404/登录页/网关页；验证不得依赖浏览器 Cookie。

### 6.2 Authorization 替代头桥接（参考实现 1.0.4）

- 部分托管平台前置网关会消费或剥离标准 `Authorization` 请求头，导致握手成功后的已鉴权中转 API 请求被手机判为 401 `unauthorized`。参考中转 1.0.4 增加**仅供中转使用的**替代头 `X-PG-Authorization: Bearer <token>`：值须为非空 `Bearer` + token；中转把合法替代头映射为转发给手机的 `Authorization: Bearer <token>`，并始终从转发头中移除 `x-pg-authorization`（不透传给手机，不改变手机 API 契约）。若替代头格式无效，保留标准 `Authorization` 原值（若网关已剥离则仍缺失）。
- 使用方经 Agent 托管中转调用已鉴权 API 时，建议同时发送 `Authorization: Bearer <token>` 与 `X-PG-Authorization: Bearer <token>`（同一手机长 key）；平台仅剥离其一时仍可用，二者都通过时替代头覆盖为标准值（同一 token 无风险）。直连手机/本地 WLAN/公网隧道只发送标准 `Authorization`，不需要替代头。标准 `Authorization` 支持继续保留。
- 该桥接不扩展手机 API 鉴权方式，不把 token 放入 URL/Cookie，也不推荐弱化其他鉴权头。若平台同时剥离两种头或仍需浏览器 Cookie/登录，属于环境不满足，应如实失败并换宿主环境；宿主部署提示词/接入信息、Bootstrap/Agent Guide/错误调试主题、User Guide 与 `DEPLOY_GUIDE.md` 均说明发送规则。固定查询参数规则仍按 §6.1。

## 7. 安全、隐私与清理

- 公网端点只接受 HTTPS 443 / WSS 443；本地回环明文仅用于本地联调，手机客户端在非 debuggable 构建必须拒绝。
- `phoneKey` 与 `agentKey` 都是随机高熵凭据，分别只给手机与使用方；不得放进 PGR1 之外的公开内容，不得写进源码、仓库或长期日志。PGR1 含 `phoneKey`，接入信息含 `agentKey`，两者都是敏感信息。
- 当前版本只有一个共享 `agentKey`，使用方与宿主共用；怀疑泄露或轮换时重新部署中转并更换 `phoneKey`/`agentKey`，重新发放 PGR1 与接入信息。
- TLS 由托管平台/中转终止，中转进程可见明文 API 流量（含验证码、长 key、代码、文件）；这是 Agent 托管中转而非端到端加密的已知权衡。中转只应部署在用户信任的环境，不记录请求头/正文/密钥，不持久化业务数据。
- 手机停止轮询/WSS 或 App/进程结束后，中转不再能转发；业务长 key 仍由手机 API 管理，关闭连接/重置时立即撤销。
- 宿主停止服务并删除部署即可清理中转；参考实现启动时生成的密钥只存在于进程内存与宿主给用户的输出中。

## 8. 运行约束

- 配对采用手动转述一次性验证码，不提供额外的使用方授权确认界面或自动交码流程。
- 公网使用 HTTPS/WSS 443；明文 `http://`、`ws://` 仅在 debuggable 构建的本机回环联调中允许，release 构建拒绝。
- 当前使用单个共享 `agentKey`，没有多使用方隔离、HTTP/2、压缩、连接限速或细粒度审计；这是参考实现基线。
- TLS 在托管平台/反向代理终止时，中转进程可见明文 API 流量（验证码、长 key、文件内容）；只应部署在可信环境。
- 不提供端到端加密、持久化队列或业务数据落盘；手机离线时返回 503/504。

## 9. 修订记录

| 版本 | 日期 | 说明 |
| --- | --- | --- |
| 1.0.4 | 2026-12-20 | 新增可选 `X-PG-Authorization: Bearer <token>` 替代头桥接；网关剥离标准 `Authorization` 时仍可鉴权，替代头不向手机透传。 |
| 1.0.3 | 2026-12-19 | `PUBLIC_BASE_URL` 支持固定网关查询参数；票据与响应地址保留查询，转发手机前剥离同名网关键。 |
| 1.0.2 | 2026-12-19 | 拒绝带查询、片段或凭据的 `PUBLIC_BASE_URL` 并提示原因；完善部署检查。 |
| 1.0.1 | 2026-12-19 | 支持 `PROXY_STRIPS_PREFIX=1`；增强网关错误识别与可选 `relayUrl` 覆盖。 |
| 1.0.0 | 2026-12-19 | 初版协议定稿（字段、帧与路由）。 |
