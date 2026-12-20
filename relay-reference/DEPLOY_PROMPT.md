# AI Playground 中转部署任务

用户希望用 AI Playground 手机 App，通过“Agent 托管中转”从不同网络连接 Agent。你收到的是一份**给执行部署的 Agent 的任务说明**，不是给终端用户的教程。

请先检查你当前可用的运行环境，**不要默认自己具备公网部署能力**：你是否真的能运行命令、创建临时文件、安装 npm 依赖并让 Node.js 进程持续运行？该进程是否能获得公网 HTTPS 443 与 WSS（WebSocket over TLS）入口？你是否能完成下面的公网验证？

如果缺少任一能力（例如你只能聊天、无法执行命令或不能提供公网 HTTPS/WSS 443），请直接向用户说明具体缺什么、无法部署，并停止：不要输出 PGR1、不要伪造票据或假装部署成功。若必须注册账号或付费才能部署，也请向用户说明并停下，不要引导注册或付费。

只有环境检查通过才继续。中转只做 HTTP/WebSocket 转发，手机 API 业务逻辑、验证码和长 key 都在手机端；你不是平台运营方，也不要创建账号、付费服务或长期保存用户数据。

### 环境检查（不满足就停止，不要伪造部署成功）

1. 当前环境能否创建 Node.js 项目、安装 npm 依赖并长期运行 Node 进程（Node 18+，需要 `ws` 包）。
2. 当前环境能否提供一个**公网 HTTPS 443** 访问地址（可带部署路径），并允许 **WSS（WebSocket over TLS）** 升级；平台通常负责 TLS 终止。不要把 http/非 443 地址或手机本地地址给用户。
3. 该公网入口必须能被**普通 HTTP/WebSocket 客户端**直接访问；规则：
   - **默认干净基地址**：`https://主机[/部署路径]`（443），无查询/片段/用户名密码。所有业务、手机长轮询与 WSS 地址都由这个基地址追加固定路径生成。
   - **允许固定网关查询参数**：如果平台要求**每一个 HTTP 与 WSS 请求**都携带相同的固定查询参数（例如 `?sharecode=<平台分享码>`），请把它作为 `PUBLIC_BASE_URL` 的一部分设置，例如 `https://<完整公网主机与路径>?sharecode=<码>`。参考中转 1.0.4 会把该查询参数保留在 `relayUrl`/`wsUrl`/`pollUrl` 中，并在转发给手机 API 前剥离它；使用方 Agent 必须在 API 路径之后、查询之前插入路径并始终重发同一查询参数。网关查询参数会出现在票据/接入信息/URL 中，按敏感信息处理，不要发到公开渠道。
   - **请求头保留**：网关必须允许普通客户端把 `X-PG-Relay-Key`、已握手后的 `Authorization` 以及备用 `X-PG-Authorization` 请求头传到 Node；平台可以剥离标准 `Authorization`（参考实现 1.0.4 会从 `X-PG-Authorization` 映射），但不能同时剥离两种鉴权头或强制浏览器 Cookie。
   - **仍属于环境不满足**：平台入口只能靠浏览器会话 Cookie、登录页、临时授权页、一次性链接、Referer、JS 挑战或其他非协议请求头访问，或即使带固定查询参数后 WSS/普通 HTTP 仍不能直接使用。此时请直接明确告诉用户缺什么并停止，不要把查询参数藏进路径/请求头、不要修改协议/鉴权、不要输出 PGR1。带固定查询参数时，必须从公网用普通 HTTP 客户端（不带浏览器 Cookie）验证确实到达你的 Node 进程而不是返回 HTML/网关页。
4. 如果缺少上述任一能力，请明确告诉用户缺什么，不要伪造 PGR1 或假装部署成功；如果只能使用需要付费/注册的方案，也请停下并说明，不要引导用户付费。

### 部署步骤

1. 在临时部署目录写入 `server.js`，内容使用下面“参考实现源码”代码块中的完整代码，不要修改协议字段、鉴权、头过滤或密钥处理。
2. 安装依赖：`npm install ws@^8.18.0`（使用 `--omit=dev`；不要提交或打印依赖目录之外的密钥）。
3. 生成/设置运行环境变量并启动：
   - `PORT`：平台分配或内部端口（如 `8787`）。
   - `HOST`：容器/平台需要时设为 `0.0.0.0`，本地可 `127.0.0.1`。
   - `PUBLIC_BASE_URL`：**完整、可直接从公网访问到本进程的 https:// 地址**（443，可带平台部署路径/前缀，例如 `https://<你的完整公网域名与路径>/r/<随机部署路径>`）。必须使用平台实际分配给你的**完整外部访问地址**：如果平台的应用链接包含额外路径/前缀，不要只填域名根；如果平台只给裸域名且根路径并不路由到你的进程，也不要把它当成功。协议要求公网必须是 HTTPS 443，且 URL 不含 `#` 片段或用户名/密码。若平台强制每个 HTTP/WSS 请求带固定查询参数，请把该查询参数原样包含在 `PUBLIC_BASE_URL` 中（例如 `https://<完整公网主机与路径>?sharecode=<码>`），不要把查询参数删掉后填裸地址；参考实现 1.0.4 会保留该查询并在转发给手机前剥离。注意：URL 必须形如 `https://host/path?query`（路径在查询前），不能把参数拼在域名后却期望追加 API 路径仍有效。若平台只能靠浏览器 Cookie/登录/一次性链接访问，按第 3 点报告环境不满足，不输出 PGR1。票据中的 relayUrl/wsUrl/pollUrl 全部由 `PUBLIC_BASE_URL` 生成，填错或漏路径/查询参数会导致手机连接时被网关返回 HTML 403/404（常见页面“链接不完整”）。
   - `PROXY_STRIPS_PREFIX`：若平台反向代理在转发到 Node 进程前会去掉 `PUBLIC_BASE_URL` 的路径前缀，设为 `1`（参考实现会同时接受带前缀与被剥离前缀的请求）；如果代理保留完整路径则不要设置。无论是否设置，`PUBLIC_BASE_URL` 都必须填用户/Agent 实际访问的完整公网 URL（含路径）。
   - `PHONE_KEY`、`AGENT_KEY`：各用 32 随机字节 Base64URL（可分别加 `pk_`、`ak_` 前缀），建议随机生成；不要复用用户密码；也可以省略，让服务启动时随机生成并从启动输出读取。
   - `REQUEST_TIMEOUT_MS=120000`（或保留默认 60000）、`PHONE_ATTACH_TIMEOUT_MS=3000`、`MAX_BODY_BYTES=50331648`、`WS_MAX_PAYLOAD=67108864`。
   - 让平台的 HTTPS/WSS 反向代理转发到该进程；确认 WebSocket 升级可用。若平台需要固定查询参数，确认查询参数在每一个 HTTP 与 WSS 请求上都会保留；若只能靠浏览器 Cookie/登录/临时会话或一次性链接，按第 3 点报告环境不满足。
4. **公网验证（必须完成后再把 PGR1 给用户）**：从一个独立/公网 HTTP 工具（不要只用容器内 localhost，验证时不要依赖浏览器 Cookie）构造并访问：**把 API 路径插入 `PUBLIC_BASE_URL` 的 `?` 之前，并保留查询参数**（不要直接字符串拼在带查询的 URL 末尾）。
   - 不带 `X-PG-Relay-Key` 请求 `GET <PUBLIC_BASE_URL 去掉查询后的基址>/api/v1/bootstrap<原样查询>`（若没有查询就是 `https://host[/path]/api/v1/bootstrap`；若有 `?sharecode=...` 则是 `https://host[/path]/api/v1/bootstrap?sharecode=...`），应返回 `Content-Type: application/json`、HTTP `401`、JSON `error.code=relay_unauthorized`。
   - 同样构造 `GET https://host[/path]/pg/phone/poll?wait=0`；若原 URL 有网关查询参数，合并为 `.../pg/phone/poll?wait=0&sharecode=...`（顺序可变，`wait=0` 与网关参数必须都在），不带 `X-PG-Phone-Key` 应返回 JSON HTTP `401`、`error.code=relay_unauthorized`。
   - 若得到 HTML 的 403/404（例如“链接不完整”“登录/访问受限”）、重定向到登录页、502/503 网关页或超时：先判断是否缺网关查询参数、路径/前缀/代理配置不对，或平台仍要求浏览器 Cookie/登录。若修正查询/路径后可返回 JSON 401，则继续；若平台仍只能靠浏览器会话/登录才能访问，**直接如实报告当前部署环境不满足要求，停止部署、不输出 PGR1**。不要伪造成功，也不要把查询参数藏进路径/请求头。
   - 进一步可用合法 `AGENT_KEY` 请求 `<api>/api/v1/bootstrap`：手机尚未连接时应返回 JSON `503 relay_phone_offline`，这是正常状态；不要在验证输出/日志中打印 `agentKey`、`phoneKey` 或完整网关查询令牌。
5. 从启动输出取得（仅在公网入口可用后）：
   - **供手机使用的票据**：以 `PGR1.` 开头的完整字符串（内含 `phoneKey`，不含 `agentKey`）。参考实现 1.0.4 生成的票据中 `relayUrl`/`wsUrl`/`pollUrl` 会保留配置的网关查询参数。
   - **给使用方 Agent 的接入信息**：`relayUrl`（即 `PUBLIC_BASE_URL`，可能含 `?sharecode=...` 等固定查询参数）、`X-PG-Relay-Key: <AGENT_KEY>`，以及明确的 Bootstrap 地址与构造说明：**在 `relayUrl` 的 `?` 前插入 `/api/v1/bootstrap` 并保留查询参数**，例如 `GET https://host/path/api/v1/bootstrap?sharecode=...`；后续每个请求（含带参数的请求）都要保留同一网关查询参数，然后遵循 Bootstrap。不要把这个构造写错成 `https://host?sharecode=.../api/v1/bootstrap`。
   - **长 key 的替代鉴权头（参考实现 1.0.4）**：部分平台网关会消费或剥离标准 `Authorization` 请求头。中转同时接受 `X-PG-Authorization: Bearer <token>`，并在转发给手机 API 前把它映射为标准 `Authorization: Bearer <token>`；替代头本身不会透传给手机。使用方经此外转调用时，应在握手成功后的每个已鉴权请求中同时发送 `Authorization: Bearer <token>` 与 `X-PG-Authorization: Bearer <token>`（同一个手机长 key）；直连手机/公网隧道时仍只发送标准 `Authorization`。把这条说明连同接入信息交给使用方。
6. 在回复用户时，分别用短代码块给出，并按“谁继续制作应用”说明交接方式：
   - “供手机使用的中转票据”：`PGR1....`（只粘贴到 AI Playground 连接页的远程访问 → 中转票据输入框）
   - “给使用方 Agent 的接入信息（敏感，只给信任的使用方 Agent）”：`relayUrl`、`X-PG-Relay-Key`、带网关查询参数的正确 Bootstrap 地址/构造说明，以及已鉴权请求同时发送 `Authorization` 与 `X-PG-Authorization` 的说明。
   - **如果部署中转的 Agent（你自己）就是继续制作应用的同一个 Agent**：把 PGR1 票据交给用户粘贴到手机；接入信息保留在你自己的会话/可信配置中，不要在聊天正文公开 agentKey，也不要把 PGR1 交给另一个 Agent。等用户开始手机连接后，请用户单独提供手机连接页的 6 位验证码，由你完成握手并继续制作应用。
   - **如果另一个使用方 Agent 负责制作应用（不同 Agent）**：你只把接入信息安全交给用户，由用户转交给独立使用方 Agent；不要把 PGR1 发给使用方，也不要把 `X-PG-Relay-Key` 贴到手机。使用方用接入信息与用户提供的 6 位验证码完成握手并制作应用。
   - 提醒用户：`PGR1.` 含 `phoneKey`、接入信息含 `agentKey`（以及可能的网关查询参数），都是敏感信息，不要公开发送或写进仓库/长期日志；用户要求清理时对你说“清理中转”。
7. 部署期间不要记录/输出请求头、请求体、验证码、长 key 或密钥到长期文件或日志（启动时向用户输出票据/接入信息除外）；不要把 `agentKey` 放进 `PGR1`；不要伪造验证码或绕过手机的握手/单客户端约束。
8. 用户在后续会话要求“清理中转”时：停止 Node 服务、删除部署/临时文件，并确认不再保留密钥；提醒用户手机端关闭/重置连接以撤销长 key。

### 参考实现源码（`server.js`）

```javascript
#!#!/usr/bin/env node
"use strict";

/*
 * Reference Agent-hosted relay for AI Playground relay protocol v1.0
 * (not a hosted platform service).
 *
 * - Agent/consumer side: normal HTTP under PUBLIC_BASE_URL, authenticated by
 *   X-PG-Relay-Key; forwarded to the phone.
 * - Phone side: outbound WSS (binary envelope frames) or HTTPS long-poll.
 * - The relay never logs request paths, headers, bodies, phoneKey or agentKey.
 *   Startup output intentionally prints the PGR1 ticket and consumer access
 *   line because the hosting Agent must give them to the user.
 * - Consumer HTTP requests are proxied to the phone with the public
 *   X-Forwarded-Host/Proto/Prefix headers so the phone's root guide shows the
 *   public base URL (including deployment path).
 * - Public deployments must set PUBLIC_BASE_URL to an https:// URL (port 443
 *   through the hosting platform/reverse proxy). localhost HTTP/WS is allowed
 *   only for local/debug loopback connections.
 */

const crypto = require("crypto");
const http = require("http");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || "127.0.0.1";
const REQUEST_TIMEOUT_MS = Number(process.env.REQUEST_TIMEOUT_MS || 60000);
const POLL_MAX_WAIT_MS = 25000;
const PHONE_ONLINE_GRACE_MS = Number(process.env.PHONE_ONLINE_GRACE_MS || 15000);
const PHONE_ATTACH_TIMEOUT_MS = Number(process.env.PHONE_ATTACH_TIMEOUT_MS || 3000);
const MAX_BODY_BYTES = Number(process.env.MAX_BODY_BYTES || 48 * 1024 * 1024);
const WS_MAX_PAYLOAD = Number(process.env.WS_MAX_PAYLOAD || 64 * 1024 * 1024);
const PHONE_KEY = process.env.PHONE_KEY || ("pk_" + crypto.randomBytes(32).toString("base64url"));
const AGENT_KEY = process.env.AGENT_KEY || ("ak_" + crypto.randomBytes(32).toString("base64url"));
const PUBLIC_BASE_URL_RAW = (process.env.PUBLIC_BASE_URL || `http://127.0.0.1:${PORT}`).trim();
// Some hosting gateways strip the public deployment path before forwarding to
// the Node process. Set PROXY_STRIPS_PREFIX=1 in that case; the ticket still
// advertises the full public PUBLIC_BASE_URL (including the path).
const PROXY_STRIPS_PREFIX = process.env.PROXY_STRIPS_PREFIX === "1";

function failStartup(message) {
  console.error("[relay] " + message);
  process.exit(2);
}

let publicBase;
try {
  publicBase = new URL(PUBLIC_BASE_URL_RAW);
} catch (_) {
  failStartup("PUBLIC_BASE_URL is not a valid URL.");
}
if (publicBase.protocol !== "https:" && publicBase.protocol !== "http:") {
  failStartup("PUBLIC_BASE_URL must use https:// (or http:// only for local loopback development).");
}
if (publicBase.username || publicBase.password) {
  failStartup("PUBLIC_BASE_URL must not contain credentials.");
}
if (publicBase.hash) {
  failStartup("PUBLIC_BASE_URL must not contain a fragment (#...).");
}
if (publicBase.search && publicBase.search.length > 1024) {
  failStartup("PUBLIC_BASE_URL gateway query is too long (max 1024 characters).");
}
// A platform gateway may require a fixed query token on every HTTP and WSS
// request (for example ?sharecode=...). Keep that query on all generated relay
// and phone URLs, but strip its keys before forwarding agent API requests to
// the phone. URLs that rely on browser cookies/login/JS instead of query
// parameters remain unsupported.
const GATEWAY_QUERY = publicBase.search || "";
const GATEWAY_QUERY_KEYS = Array.from(new Set(publicBase.searchParams.keys()));
if (GATEWAY_QUERY_KEYS.length === 0 && GATEWAY_QUERY) {
  failStartup("PUBLIC_BASE_URL query must contain named parameters (for example ?sharecode=...).");
}
function forwardQuery(url) {
  const params = new URLSearchParams(url.search);
  for (const key of GATEWAY_QUERY_KEYS) params.delete(key);
  return params.toString();
}
function agentEndpoint(base, path) {
  const target = new URL(base);
  target.pathname = target.pathname.replace(/\/+$/, "") + path;
  return target.toString();
}
const localHosts = new Set(["127.0.0.1", "localhost", "::1"]);
if (publicBase.protocol !== "https:" && !localHosts.has(publicBase.hostname) && process.env.ALLOW_INSECURE !== "1") {
  failStartup("Public relay URLs must be HTTPS (443). Refusing non-local http:// without ALLOW_INSECURE=1.");
}
if (publicBase.port && publicBase.port !== "443" && publicBase.protocol === "https:") {
  failStartup("Public relay URLs must use HTTPS 443; other ports are not supported.");
}
const BASE_PATH = publicBase.pathname.replace(/\/+$/, "");
const PUBLIC_BASE_URL = publicBase.origin + BASE_PATH + GATEWAY_QUERY;
const WS_URL = (publicBase.protocol === "https:" ? "wss://" : "ws://") + publicBase.host + BASE_PATH + "/pg/phone" + GATEWAY_QUERY;
const POLL_URL = publicBase.origin + BASE_PATH + "/pg/phone/poll" + GATEWAY_QUERY;
const RESPONSE_URL = publicBase.origin + BASE_PATH + "/pg/phone/response" + GATEWAY_QUERY;
const ISSUED_AT = new Date().toISOString();

const pending = new Map();
const queue = [];
const waitingPolls = [];
let activePollCount = 0;
let lastPhoneSeen = 0;
let wsPhone = null;
let lastObservedTransport = null;

function notePhoneTransport(mode) {
  if (mode === lastObservedTransport) return;
  lastObservedTransport = mode;
  // Only the transport type is logged; keys, paths, headers and bodies never are.
  console.log("[relay] phone transport=" + mode);
}

const HOP_BY_HOP = new Set([
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
]);

const PHONE_REQUEST_DROPS = new Set([
  "x-pg-relay-key",
  "x-pg-phone-key",
  "x-pg-authorization",
  "x-pg-envelope",
  "x-forwarded-prefix",
  "content-length",
  "host",
]);

function publicForwardedPrefix() {
  const prefix = publicBase.pathname.replace(/\/+$/, "");
  return prefix === "/" ? "" : prefix;
}

// Maps an incoming request pathname to the relay-internal path. Both the full
// public prefix and (when PROXY_STRIPS_PREFIX=1) the gateway-stripped path are
// accepted; strips the public deployment prefix when the proxy preserved it.
function relayRelativePath(pathname) {
  if (BASE_PATH && (pathname === BASE_PATH || pathname.startsWith(BASE_PATH + "/"))) {
    const stripped = pathname.slice(BASE_PATH.length);
    return stripped.startsWith("/") ? stripped : "/" + stripped;
  }
  if (PROXY_STRIPS_PREFIX && pathname.startsWith("/")) return pathname;
  return null;
}

function isPhoneWsPath(pathname) {
  if (pathname === BASE_PATH + "/pg/phone") return true;
  return PROXY_STRIPS_PREFIX && pathname === "/pg/phone";
}

function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const left = Buffer.from(a, "utf8");
  const right = Buffer.from(b, "utf8");
  if (left.length !== right.length) return false;
  return crypto.timingSafeEqual(left, right);
}

function encodeEnvelope(meta) {
  return Buffer.from(JSON.stringify(meta), "utf8").toString("base64url");
}

function decodeEnvelope(header) {
  if (typeof header !== "string" || header.length === 0) throw new Error("missing envelope");
  const parsed = JSON.parse(Buffer.from(header, "base64url").toString("utf8"));
  if (!parsed || typeof parsed !== "object") throw new Error("invalid envelope");
  return parsed;
}

function sanitizeHeaders(headers, extraDrop) {
  const result = {};
  if (!headers || typeof headers !== "object") return result;
  for (const [rawName, rawValue] of Object.entries(headers)) {
    const name = String(rawName).toLowerCase();
    if (HOP_BY_HOP.has(name)) continue;
    if (extraDrop && extraDrop.has(name)) continue;
    if (rawValue === undefined || rawValue === null) continue;
    result[name] = Array.isArray(rawValue) ? rawValue.join(", ") : String(rawValue);
  }
  return result;
}

function requestHeadersForPhone(headers) {
  // Some hosting gateways consume or strip the standard Authorization header.
  // The consumer may send the phone's long key in X-PG-Authorization instead
  // (or in addition); map it to the standard header for the phone API and never
  // forward the alternate header itself.
  const altRaw = headers && headers["x-pg-authorization"];
  const altAuth = typeof altRaw === "string" && /^Bearer\s+\S+$/i.test(altRaw.trim()) ? altRaw.trim() : null;
  const result = sanitizeHeaders(headers, PHONE_REQUEST_DROPS);
  if (altAuth) result["authorization"] = altAuth;
  // The phone's root guide must show the public base URL the consumer uses
  // (including any deployment path), not the loopback listener address.
  if (publicBase.host) result["x-forwarded-host"] = publicBase.host;
  const incomingProto = headers && headers["x-forwarded-proto"];
  const proto = incomingProto
    ? String(incomingProto).split(",")[0].trim()
    : publicBase.protocol.replace(":", "");
  if (proto === "https" || proto === "http") result["x-forwarded-proto"] = proto;
  const prefix = publicForwardedPrefix();
  if (prefix) result["x-forwarded-prefix"] = prefix;
  // The phone's public root guide builds absolute API URLs from X-Forwarded-*.
  // Forward the fixed gateway query so that guide also inserts API paths before
  // the query instead of emitting URLs that the gateway would reject.
  if (GATEWAY_QUERY) result["x-pg-gateway-query"] = GATEWAY_QUERY.slice(1);
  return result;
}

function responseHeadersForAgent(headers) {
  const result = sanitizeHeaders(headers);
  delete result["content-length"];
  return result;
}

function relayError(res, status, code, message, hint) {
  if (res.headersSent) {
    try { res.end(); } catch (_) { /* ignore */ }
    return;
  }
  const error = { code, message };
  if (hint) error.hint = hint;
  const payload = Buffer.from(JSON.stringify({ error }), "utf8");
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": payload.length,
    "Cache-Control": "no-store",
  });
  res.end(payload);
}

function readRawBody(req, limitBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;
    req.on("data", (chunk) => {
      if (settled) return;
      total += chunk.length;
      if (total > limitBytes) {
        settled = true;
        const error = new Error("Request body too large.");
        error.relayCode = "relay_request_too_large";
        reject(error);
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (settled) return;
      settled = true;
      resolve(Buffer.concat(chunks, total));
    });
    req.on("aborted", () => {
      if (settled) return;
      settled = true;
      const error = new Error("Client aborted the request.");
      error.relayCode = "relay_bad_request";
      reject(error);
    });
    req.on("error", (error) => {
      if (settled) return;
      settled = true;
      reject(error);
    });
  });
}

function phoneOnline() {
  return Boolean(
    (wsPhone && wsPhone.readyState === 1) ||
    activePollCount > 0 ||
    (Date.now() - lastPhoneSeen < PHONE_ONLINE_GRACE_MS),
  );
}

function hasActivePhoneChannel() {
  return Boolean((wsPhone && wsPhone.readyState === 1) || activePollCount > 0);
}

function removePollFromWaiting(poll) {
  const index = waitingPolls.indexOf(poll);
  if (index >= 0) waitingPolls.splice(index, 1);
}

function endPoll(poll) {
  if (poll.done) return false;
  poll.done = true;
  if (poll.timer) clearTimeout(poll.timer);
  removePollFromWaiting(poll);
  activePollCount = Math.max(0, activePollCount - 1);
  return true;
}

function completePollWithRequest(poll, entry) {
  // The caller has already ended the poll (set poll.done and decremented the
  // active-poll count); only the response socket state decides deliverability.
  if (poll.res.destroyed || poll.res.writableEnded) return false;
  const metaHeader = encodeEnvelope(entry.meta);
  try {
    poll.res.writeHead(200, {
      "Content-Type": "application/octet-stream",
      "Content-Length": entry.body.length,
      "X-PG-Envelope": metaHeader,
      "Cache-Control": "no-store",
    });
    poll.res.end(entry.body);
    return true;
  } catch (_) {
    return false;
  }
}

function rejectEntry(entry, error) {
  if (!pending.has(entry.id)) return;
  pending.delete(entry.id);
  if (entry.timer) clearTimeout(entry.timer);
  if (entry.attachTimer) clearTimeout(entry.attachTimer);
  const queueIndex = queue.indexOf(entry);
  if (queueIndex >= 0) queue.splice(queueIndex, 1);
  entry.reject(error);
}

function buildWsFrame(meta, body) {
  const metaBytes = Buffer.from(JSON.stringify(meta), "utf8");
  const prefix = Buffer.alloc(4);
  prefix.writeUInt32BE(metaBytes.length, 0);
  return Buffer.concat([prefix, metaBytes, body]);
}

function parseWsFrame(data) {
  const buffer = Buffer.isBuffer(data) ? data : Buffer.from(data);
  if (buffer.length < 4) throw new Error("short ws frame");
  const metaLength = buffer.readUInt32BE(0);
  if (metaLength <= 0 || 4 + metaLength > buffer.length) throw new Error("bad ws meta length");
  const meta = JSON.parse(buffer.subarray(4, 4 + metaLength).toString("utf8"));
  const body = buffer.subarray(4 + metaLength);
  return { meta, body };
}

function completePendingFromPhone(meta, body) {
  if (!meta || meta.v !== 1 || meta.type !== "response") return false;
  if (typeof meta.id !== "string" || !Number.isInteger(meta.status) || meta.status < 100 || meta.status > 599) return false;
  const entry = pending.get(meta.id);
  if (!entry) return false;
  pending.delete(meta.id);
  if (entry.timer) clearTimeout(entry.timer);
  if (entry.attachTimer) clearTimeout(entry.attachTimer);
  entry.resolve({
    status: meta.status,
    headers: responseHeadersForAgent(meta.headers),
    body,
  });
  return true;
}

function dispatchToPhone() {
  while (queue.length > 0) {
    const entry = queue[0];
    if (!pending.has(entry.id)) {
      queue.shift();
      continue;
    }
    if (wsPhone && wsPhone.readyState === 1) {
      queue.shift();
      entry.delivered = true;
      if (entry.attachTimer) clearTimeout(entry.attachTimer);
      try {
        wsPhone.send(buildWsFrame(entry.meta, entry.body), { binary: true });
      } catch (_) {
        const error = new Error("Phone WebSocket connection is unavailable.");
        error.relayCode = "relay_phone_offline";
        error.status = 503;
        rejectEntry(entry, error);
      }
      continue;
    }
    let poll = null;
    while (waitingPolls.length > 0) {
      const candidate = waitingPolls[0];
      if (candidate.done || candidate.res.destroyed || candidate.res.writableEnded) {
        waitingPolls.shift();
        continue;
      }
      poll = candidate;
      break;
    }
    if (!poll) break;
    queue.shift();
    endPoll(poll);
    entry.delivered = true;
    if (entry.attachTimer) clearTimeout(entry.attachTimer);
    if (!completePollWithRequest(poll, entry)) {
      // The polling socket disappeared while taking ownership; let the
      // request wait for the next poll or timeout rather than half-completing.
      entry.delivered = false;
      queue.unshift(entry);
      break;
    }
  }
}

function forwardToPhone(meta, body) {
  return new Promise((resolve, reject) => {
    const entry = {
      id: meta.id,
      meta,
      body,
      delivered: false,
      resolve,
      reject,
      timer: null,
      attachTimer: null,
    };
    const timeoutError = new Error("Timed out waiting for the phone response.");
    timeoutError.relayCode = "relay_timeout";
    timeoutError.status = 504;
    entry.timer = setTimeout(() => rejectEntry(entry, timeoutError), REQUEST_TIMEOUT_MS);
    if (!hasActivePhoneChannel()) {
      const attachError = new Error("The phone is not attached to a relay channel.");
      attachError.relayCode = "relay_phone_offline";
      attachError.status = 503;
      entry.attachTimer = setTimeout(() => {
        if (!entry.delivered) rejectEntry(entry, attachError);
      }, PHONE_ATTACH_TIMEOUT_MS);
    }
    pending.set(entry.id, entry);
    queue.push(entry);
    dispatchToPhone();
  });
}

function newRequestId() {
  return "r_" + crypto.randomBytes(16).toString("base64url");
}

function authorizedPhone(req) {
  return safeEqual(req.headers["x-pg-phone-key"], PHONE_KEY);
}

function authorizedAgent(req) {
  return safeEqual(req.headers["x-pg-relay-key"], AGENT_KEY);
}

function handleLongPoll(req, res, url) {
  if (!authorizedPhone(req)) {
    relayError(res, 401, "relay_unauthorized", "Invalid or missing X-PG-Phone-Key.", "Use the phoneKey from the PGR1 ticket.");
    return;
  }
  lastPhoneSeen = Date.now();
  notePhoneTransport("long-poll");
  const waitParam = url.searchParams.get("wait");
  let waitMs = waitParam == null ? POLL_MAX_WAIT_MS : Number(waitParam);
  if (!Number.isFinite(waitMs)) waitMs = POLL_MAX_WAIT_MS;
  waitMs = Math.max(0, Math.min(POLL_MAX_WAIT_MS, Math.floor(waitMs)));

  const poll = {
    id: "poll_" + crypto.randomBytes(8).toString("base64url"),
    res,
    done: false,
    timer: null,
  };
  activePollCount += 1;
  waitingPolls.push(poll);
  poll.timer = setTimeout(() => {
    if (endPoll(poll)) {
      try {
        res.writeHead(204, { "Cache-Control": "no-store" });
        res.end();
      } catch (_) {
        // client went away
      }
    }
  }, waitMs);
  res.on("close", () => {
    if (!poll.done) endPoll(poll);
  });
  dispatchToPhone();
}

async function handlePhoneResponse(req, res) {
  if (!authorizedPhone(req)) {
    relayError(res, 401, "relay_unauthorized", "Invalid or missing X-PG-Phone-Key.", "Use the phoneKey from the PGR1 ticket.");
    return;
  }
  lastPhoneSeen = Date.now();
  let meta;
  try {
    meta = decodeEnvelope(req.headers["x-pg-envelope"]);
  } catch (_) {
    relayError(res, 400, "relay_bad_envelope", "Missing or invalid X-PG-Envelope metadata.");
    return;
  }
  if (!meta || meta.v !== 1 || meta.type !== "response" ||
      typeof meta.id !== "string" ||
      !Number.isInteger(meta.status) || meta.status < 100 || meta.status > 599) {
    relayError(res, 400, "relay_bad_envelope", "Response envelope must contain v=1, type=response, id and HTTP status.");
    return;
  }
  let body;
  try {
    body = await readRawBody(req, MAX_BODY_BYTES);
  } catch (error) {
    if (error && error.relayCode === "relay_request_too_large") {
      relayError(res, 413, "relay_request_too_large", "Phone response body exceeds the relay limit.");
    } else {
      relayError(res, 400, "relay_bad_request", "Could not read the phone response body.");
    }
    return;
  }
  if (!pending.has(meta.id)) {
    relayError(res, 404, "relay_request_not_found", "No pending relay request has this id.");
    return;
  }
  completePendingFromPhone(meta, body);
  res.writeHead(204, { "Cache-Control": "no-store" });
  res.end();
}

async function handleAgentProxy(req, res, url, relayPath) {
  if (!authorizedAgent(req)) {
    relayError(
      res,
      401,
      "relay_unauthorized",
      "Invalid or missing X-PG-Relay-Key.",
      "Use the relay base URL, agentKey and instructions supplied by the relay host.",
    );
    return;
  }
  if (!phoneOnline()) {
    relayError(
      res,
      503,
      "relay_phone_offline",
      "The phone is not connected to this relay.",
      "Ask the user to keep AI Playground connected (or reconnect it) and retry after a short delay.",
    );
    return;
  }
  let body;
  try {
    body = await readRawBody(req, MAX_BODY_BYTES);
  } catch (error) {
    if (error && error.relayCode === "relay_request_too_large") {
      relayError(res, 413, "relay_request_too_large", "Request body exceeds the relay limit.");
    } else {
      relayError(res, 400, "relay_bad_request", "Could not read the relay request body.");
    }
    return;
  }

  const meta = {
    v: 1,
    type: "request",
    id: newRequestId(),
    method: req.method,
    path: relayPath,
    query: forwardQuery(url),
    headers: requestHeadersForPhone(req.headers),
  };
  let reply;
  try {
    reply = await forwardToPhone(meta, body);
  } catch (error) {
    const code = error && error.relayCode ? error.relayCode : "relay_upstream_error";
    const status = error && Number.isInteger(error.status) ? error.status : 502;
    relayError(res, status, code, error && error.message ? error.message : "Relay upstream error.");
    return;
  }
  const headers = responseHeadersForAgent(reply.headers);
  headers["content-length"] = String(reply.body.length);
  try {
    res.writeHead(reply.status, headers);
    res.end(reply.body);
  } catch (_) {
    try { res.end(); } catch (__) { /* ignore */ }
  }
}

const server = http.createServer((req, res) => {
  let url;
  try {
    url = new URL(req.url, "http://relay.local");
  } catch (_) {
    relayError(res, 400, "relay_bad_request", "Malformed request URL.");
    return;
  }
  const pathname = url.pathname;
  const relative = relayRelativePath(pathname);
  if (relative === null) {
    relayError(res, 404, "relay_not_found", "Relay path not found.");
    return;
  }

  if (relative === "/pg/phone/poll" && req.method === "GET") {
    handleLongPoll(req, res, url);
    return;
  }
  if (relative === "/pg/phone/response" && req.method === "POST") {
    handlePhoneResponse(req, res).catch(() => {
      relayError(res, 500, "relay_internal_error", "Relay failed to process the phone response.");
    });
    return;
  }
  if (relative.startsWith("/pg/")) {
    relayError(res, 404, "relay_not_found", "Relay internal path not found.");
    return;
  }
  handleAgentProxy(req, res, url, relative).catch(() => {
    relayError(res, 500, "relay_internal_error", "Relay failed to process the request.");
  });
});

const wss = new WebSocketServer({
  noServer: true,
  maxPayload: WS_MAX_PAYLOAD,
  perMessageDeflate: false,
});

server.on("upgrade", (req, socket, head) => {
  let pathname;
  try {
    pathname = new URL(req.url, "http://relay.local").pathname;
  } catch (_) {
    socket.destroy();
    return;
  }
  if (!isPhoneWsPath(pathname)) {
    socket.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }
  if (!authorizedPhone(req)) {
    socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }
  wss.handleUpgrade(req, socket, head, (ws) => {
    wss.emit("connection", ws, req);
  });
});

wss.on("connection", (ws) => {
  lastPhoneSeen = Date.now();
  notePhoneTransport("wss");
  const oldPhone = wsPhone;
  wsPhone = ws;
  if (oldPhone && oldPhone.readyState === 1) {
    try { oldPhone.close(1000, "replaced"); } catch (_) { /* ignore */ }
  }
  ws.on("pong", () => {
    lastPhoneSeen = Date.now();
  });
  ws.on("message", (data, isBinary) => {
    lastPhoneSeen = Date.now();
    if (!isBinary) return;
    try {
      const { meta, body } = parseWsFrame(data);
      completePendingFromPhone(meta, body);
    } catch (_) {
      // Malformed phone frames are ignored; they cannot affect agent requests.
    }
  });
  ws.on("close", () => {
    if (wsPhone === ws) wsPhone = null;
  });
  ws.on("error", () => {
    if (wsPhone === ws) wsPhone = null;
  });
  dispatchToPhone();
});

const heartbeat = setInterval(() => {
  if (wsPhone && wsPhone.readyState === 1) {
    try { wsPhone.ping(); } catch (_) { /* ignore */ }
  }
}, 15000);
heartbeat.unref();

process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));

function shutdown(reason) {
  console.log("[relay] shutting down (" + reason + ")");
  clearInterval(heartbeat);
  for (const entry of Array.from(pending.values())) {
    const error = new Error("Relay is shutting down.");
    error.relayCode = "relay_phone_offline";
    error.status = 503;
    rejectEntry(entry, error);
  }
  for (const poll of Array.from(waitingPolls)) {
    if (endPoll(poll)) {
      try {
        poll.res.writeHead(204, { "Cache-Control": "no-store" });
        poll.res.end();
      } catch (_) { /* ignore */ }
    }
  }
  if (wsPhone && wsPhone.readyState === 1) {
    try { wsPhone.close(1001, "relay shutting down"); } catch (_) { /* ignore */ }
  }
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 500).unref();
}

server.listen(PORT, HOST, () => {
  const ticket = encodeEnvelope({
    v: 1,
    kind: "pg-relay-ticket",
    relayUrl: PUBLIC_BASE_URL,
    wsUrl: WS_URL,
    pollUrl: POLL_URL,
    phoneKey: PHONE_KEY,
    issuedAt: ISSUED_AT,
  });
  console.log("[relay] listening on http://" + HOST + ":" + PORT + BASE_PATH);
  console.log("PGR1." + ticket);
  console.log(JSON.stringify({
    relayUrl: PUBLIC_BASE_URL,
    relayBase: PUBLIC_BASE_URL,
    agentKey: AGENT_KEY,
    accessInfo: "Use " + PUBLIC_BASE_URL + " as the relay base URL and send X-PG-Relay-Key: " + AGENT_KEY +
      " on every request. If the base URL contains ?query parameters, insert API paths before the query and resend the same query on every request: start with GET " +
      agentEndpoint(PUBLIC_BASE_URL, "/api/v1/bootstrap") +
      " and follow it. After handshake, authenticated relay requests should send both Authorization: Bearer <token> and X-PG-Authorization: Bearer <token> (same phone token); gateways that strip the standard header are bridged via the alternate header, which is not forwarded to the phone. Do not print or share agentKey, phone token or gateway query values.",
  }));
});
```

---

### 部署后核对
- 不带 `X-PG-Relay-Key` 请求带正确查询参数的 `/api/v1/bootstrap` 返回 `401 relay_unauthorized`；带正确 `X-PG-Relay-Key` 且手机未连接时返回 `503 relay_phone_offline`。
- 启动输出中的 `PGR1.` 只用于手机，接入信息（`relayUrl`/`X-PG-Relay-Key`）只给使用方 Agent；两者分开，不混用，不输出到公开日志。
- 公网地址为 `https://`/`wss://` 443（可带平台部署路径和固定网关查询参数）；若平台只能提供 HTTP、非 443 或只能靠浏览器 Cookie/登录页访问，属于环境不满足，应报告失败而不是输出假票据。
- 已握手的长 key 通过中转调用时，标准 `Authorization` 若被平台网关剥离，使用方应同时带 `X-PG-Authorization: Bearer <token>`；若替代头也无法通过，直接报告环境限制，不要建议改协议或把 token 放查询参数。
- 清理时停止/删除部署；手机端关闭连接会立即撤销长 key。

### 运行约束（协议 v1）
- 配对方式为用户手动把手机屏幕上的一次性验证码转述给使用方 Agent；参考实现不包含额外的授权确认/过期/防重放界面。
- 中转能接触明文 API 流量（TLS 在平台/中转终止）；只应部署在用户信任的环境。
- 当前版本只有一个共享 `agentKey`；怀疑泄露时重新部署以轮换 `phoneKey` 与 `agentKey`。
- 不保证免费托管环境的运行时长、WSS 支持或中国大陆可达性；如果平台无法提供 HTTPS/WSS 443，或无法通过固定查询参数/替代鉴权头被普通 HTTP/WSS 客户端访问，请按失败告知用户。
- 参考实现 1.0.4 支持固定网关查询参数（如 `?sharecode=...`）：查询参数会保留在票据与手机端点，转发手机 API 前剥离；支持 `X-PG-Authorization` 替代头映射；仍拒绝 `#` 片段、用户凭据以及只能靠浏览器 Cookie/登录页访问的平台入口。
