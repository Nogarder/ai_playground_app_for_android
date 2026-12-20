# AI Playground 通用中转参考实现（Node.js）

这是 **Agent 托管中转** 的可部署参考实现，不是平台自营或官方托管服务。任何具备 Node.js 公网部署、HTTPS/WSS 与长期运行能力的环境都可以部署它；参考实现不绑定特定托管平台，也不保证所有托管环境都能成功部署或持续可用。

文件：

- `server.js`：参考中转服务（手机出站 WSS / HTTPS 长轮询，Agent 侧 HTTPS 转发）。
- `package.json` / `package-lock.json`：依赖 `ws`（仅服务端 WebSocket）。
- `../DEPLOY_PROMPT.md`：可粘贴给执行部署的 Agent 的部署提示词（内嵌参考实现源码）。
- `../DEPLOY_GUIDE.md`：给用户的部署与使用指南。
- `../../docs/RELAY_PROTOCOL_V1.md`：中转协议 v1 说明。

## 本地启动

需要 Node.js 18+。

```bash
cd relay-reference/node-relay
npm ci --omit=dev
PORT=8787 HOST=127.0.0.1 \
PUBLIC_BASE_URL=http://127.0.0.1:8787/r/example \
node server.js
```

- 公网部署必须把 `PUBLIC_BASE_URL` 设为 **HTTPS 443** 地址（可带部署路径，例如 `https://relay-host.example/r/<random>`）；由托管平台/反向代理终止 TLS 并把 HTTPS 与 WSS 请求转发到本进程。服务本身默认只监听 HTTP，**不要**把非 443 明文地址提供给手机或 Agent。
- 仅在本地回环地址上允许 `http://`/`ws://`，用于本地联调；非回环明文地址默认拒绝启动（除非显式设置 `ALLOW_INSECURE=1`，仅用于受控的本地调试，不用于交付）。
- `phoneKey` 与 `agentKey` 默认在启动时随机生成；推荐不传环境变量而使用随机值，并从启动输出中把 `PGR1.` 与接入信息交给用户。也可以用 `PHONE_KEY`/`AGENT_KEY` 指定。**密钥不要提交到仓库或写入长期日志。**
- 启动时标准输出包含：
  1. `PGR1.<...>`：供手机使用的中转票据（含 `phoneKey`，不含 `agentKey`）。
  2. 一行 JSON：给使用方 Agent 的 `relayUrl`、`agentKey` 与接入说明（敏感；只交给用户信任的使用方）。

常用环境变量：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `PORT` | `8787` | 进程监听端口（由平台/反向代理映射到公网 443） |
| `HOST` | `127.0.0.1` | 本地监听地址；平台容器内通常设 `0.0.0.0` |
| `PUBLIC_BASE_URL` | 本地回环 | 手机/Agent 访问的公开基地址，公网必须 HTTPS 443 |
| `PHONE_KEY` / `AGENT_KEY` | 随机生成 | 手机/使用方凭据；建议随机 |
| `REQUEST_TIMEOUT_MS` | `60000` | Agent 请求等待手机响应的超时（毫秒） |
| `PHONE_ATTACH_TIMEOUT_MS` | `3000` | 手机无活跃通道时等待其重新接入的宽限 |
| `PHONE_ONLINE_GRACE_MS` | `15000` | 最近活跃手机连接视为在线的宽限 |
| `MAX_BODY_BYTES` | `50331648`（48 MiB） | 单请求/响应体上限，容纳 32 MiB 文件及 JSON+Base64 |
| `WS_MAX_PAYLOAD` | `67108864`（64 MiB） | WebSocket 最大帧，容纳 32 MiB 文件元数据帧 |

## 与手机 App / 使用方 Agent 联调

1. 宿主启动参考服务后，把 `PGR1.` 交给手机 App，把接入信息（`relayUrl`、`agentKey`、先读 `/api/v1/bootstrap`）交给使用方 Agent。
2. 在手机 App 连接页开启远程访问，选择 Agent 托管中转，粘贴 `PGR1.` 票据并开始连接；手机优先使用 WSS，失败后自动改用长轮询。
3. 使用方用 HTTPS 向 `relayUrl + <手机 API 路径>` 发起请求，并带 `X-PG-Relay-Key: <agentKey>`；手机 API 的 `Authorization: Bearer pgk_...` 等业务头原样透传。
4. 用户要求清理时，宿主停止/删除部署并销毁密钥；手机关闭连接会立即撤销长 key。只要部署未删除，手机离线时中转返回 503/504，不会泄露或缓存业务数据。

## 安全与限制

- 中转只做传输转发，但 TLS 在托管平台/中转终止，中转进程能看到明文 API 流量（包括验证码、长 key、文件内容）。只应部署在用户信任的环境。
- 参考实现不把请求头、正文、`phoneKey`、`agentKey`、长 key 写入日志（启动时输出票据/接入信息除外），也不落盘业务请求。
- 当前使用一个共享 `agentKey`（宿主与使用方共用）；`phoneKey` 或 `agentKey` 泄露时重新部署中转并更换 PGR1 与接入信息。
- 配对方式为用户手动转述手机屏幕上的一次性验证码；参考实现不包含额外的使用方授权确认/过期或自动交码流程。
- 不保证任何免费托管环境的域名、运行时长、WSS 或网络可达性；部署后请确认 HTTPS/WSS 入口与本地服务正常。
