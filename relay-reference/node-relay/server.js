#!/usr/bin/env node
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
