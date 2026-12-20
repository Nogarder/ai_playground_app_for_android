package com.aiplayground.host.probe.virtualorigin

import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProfileStore
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebStorageCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Runs the Phase 0 V4 probe: origin-scoped SDK/bridge, offline CSP, WASM/module
 * worker, shared library path, per-origin isolation, and per-app profile clear.
 */
class VirtualOriginProbeRunner(
    private val activity: ComponentActivity,
    private val container: FrameLayout,
    private val statusView: TextView,
    private val scope: CoroutineScope,
) {
    val result = CompletableDeferred<VirtualOriginProbeResult>()

    private val checks = mutableListOf<ProbeCheck>()
    private val webViews = mutableListOf<ProbeOriginWebView>()
    private val asyncCounter = AtomicInteger(0)
    private val bridgeProblems = Collections.synchronizedList(mutableListOf<String>())
    private val bridgeReplies = AtomicInteger(0)
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                runProbe()
            } catch (error: Throwable) {
                record("runner-exception", false, error.toString())
            } finally {
                finish()
            }
        }
    }

    fun cleanup() {
        webViews.toList().forEach { view ->
            container.removeView(view)
            runCatching { view.destroy() }
        }
        webViews.clear()
    }

    private suspend fun runProbe() {
        val missing = ProbeOriginWebView.unsupportedFeatures()
        record(
            "webview-required-features",
            missing.isEmpty(),
            if (missing.isEmpty()) "message-listener, document-start-script, multi-profile, delete-browsing-data" else "missing: ${missing.joinToString()}",
        )
        if (missing.isNotEmpty()) return

        val runId = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val configA = VirtualOriginConfig("probe-a", networkAllowed = false, profileName = "p0v4-$runId-a")
        val configB = VirtualOriginConfig("probe-b", networkAllowed = false, profileName = "p0v4-$runId-b")

        val reportDeferred = CompletableDeferred<JSONObject>()
        val a = ProbeOriginWebView(activity, configA)
        webViews += a
        a.onBridgeMessage = makeBridgeHandler(configA, reportDeferred)
        container.addView(a, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        a.loadPath("/probe.html")

        val report = withTimeoutOrNull(15_000) { reportDeferred.await() }
        if (report == null) {
            record("page-report-received", false, "timeout; bridgeProblems=${bridgeProblemsSnapshot()}")
            return
        }
        record("page-report-received", true, "received via bridge")
        record(
            "bridge-host-source-origin",
            bridgeProblemsSnapshot().isEmpty() && bridgeReplies.get() >= 1,
            "replies=${bridgeReplies.get()}; problems=${bridgeProblemsSnapshot()}",
        )

        val reportedOrigin = report.optString("origin", "")
        record("page-reported-origin", reportedOrigin == configA.origin, "origin=$reportedOrigin")
        parsePageResults(report.optJSONArray("results"))

        // Storage isolation and clearing.
        val aStorageUrl = "${configA.origin}/storage.html"
        a.loadUrl(aStorageUrl)
        val aLoaded = awaitPageReady(a, aStorageUrl)
        record("storage-page-a-loaded", aLoaded, if (aLoaded) "complete" else "timeout")
        if (!aLoaded) return

        attempt("storage-a-write") { writeStorage(a, "A") }
        val aBefore = attempt("storage-a-read-before-clear") { readStorageState(a) }
        val aBeforeOk = stateMatches(
            aBefore,
            configA.origin,
            localValue = "A",
            cookieValue = "pg_probe_cookie=A",
            idbValue = "A",
            dbExisted = true,
        )
        record("storage-a-isolated-before-clear", aBeforeOk, describeState(aBefore))

        val b = ProbeOriginWebView(activity, configB, allowedOriginRules = setOf(configA.origin))
        webViews += b
        container.addView(b, FrameLayout.LayoutParams(1, 1))
        val bStorageUrl = "${configB.origin}/storage.html"
        b.loadUrl(bStorageUrl)
        val bLoaded = awaitPageReady(b, bStorageUrl)
        record("storage-page-b-loaded", bLoaded, if (bLoaded) "complete" else "timeout")
        if (!bLoaded) return

        checkStringValue("foreign-origin-no-sdk", b, "typeof window.__pgProbeSdk", "undefined")
        checkStringValue("foreign-origin-no-bridge", b, "typeof window.pgProbe", "undefined")

        attempt("storage-b-write") { writeStorage(b, "B") }
        val bBefore = attempt("storage-b-read-before-clear") { readStorageState(b) }
        val bBeforeOk = stateMatches(
            bBefore,
            configB.origin,
            localValue = "B",
            cookieValue = "pg_probe_cookie=B",
            idbValue = "B",
            dbExisted = true,
        )
        record("storage-b-isolated-before-clear", bBeforeOk, describeState(bBefore))
        record(
            "storage-a-b-isolated",
            aBeforeOk && bBeforeOk,
            "A={${describeState(aBefore)}} B={${describeState(bBefore)}}",
        )

        // Close A, then clear only A's dedicated WebView profile.
        container.removeView(a)
        webViews.remove(a)
        runCatching { a.destroy() }
        val clearResult = withTimeoutOrNull(8_000) { clearProfileData(configA.profileName) }
        record("profile-a-clear-request", clearResult == "cleared", "result=$clearResult")
        delay(150)

        // Recreate A with the same profile: its browsing data must be gone.
        val aAgain = ProbeOriginWebView(activity, configA)
        webViews += aAgain
        container.addView(aAgain, FrameLayout.LayoutParams(1, 1))
        aAgain.loadUrl(aStorageUrl)
        val aAgainLoaded = awaitPageReady(aAgain, aStorageUrl)
        record("storage-page-a-reloaded", aAgainLoaded, if (aAgainLoaded) "complete" else "timeout")
        if (aAgainLoaded) {
            val aAfter = attempt("storage-a-read-after-clear") { readStorageState(aAgain) }
            val aCleared = stateCleared(aAfter, configA.origin)
            record("profile-a-data-cleared", aCleared, describeState(aAfter))

            val bAfter = attempt("storage-b-read-after-clear") { readStorageState(b) }
            val bIntact = stateMatches(
                bAfter,
                configB.origin,
                localValue = "B",
                cookieValue = "pg_probe_cookie=B",
                idbValue = "B",
                dbExisted = true,
            )
            record("profile-b-data-intact", bIntact, describeState(bAfter))
        }

        // Declared-network mode: external fetch is allowed, remote iframes remain blocked.
        val networkConfig = VirtualOriginConfig(
            appId = "probe-a",
            networkAllowed = true,
            profileName = "p0v4-$runId-net",
        )
        val networkView = ProbeOriginWebView(activity, networkConfig)
        webViews += networkView
        container.addView(networkView, FrameLayout.LayoutParams(1, 1))
        val networkUrl = "${networkConfig.origin}/network.html"
        networkView.loadUrl(networkUrl)
        val networkLoaded = awaitPageReady(networkView, networkUrl)
        record("network-page-loaded", networkLoaded, if (networkLoaded) "complete" else "timeout")
        if (networkLoaded) {
            checkStringValue(
                "network-sdk-flag",
                networkView,
                "String(window.__pgProbeSdk && window.__pgProbeSdk.network)",
                "true",
            )
            checkStringValue(
                "network-websocket-available",
                networkView,
                "typeof WebSocket",
                "function",
            )
            val fetchResult = attempt("network-external-fetch") {
                evalAsyncObject(
                    networkView,
                    """
                        var response = await fetch("https://example.com/", { mode: "no-cors", cache: "no-store" });
                        return { result: "resolved", type: response.type, status: response.status };
                    """.trimIndent(),
                    timeoutMs = 12_000,
                )
            }
            record(
                "network-external-fetch-resolved",
                fetchResult != null && fetchResult.optString("result") == "resolved",
                fetchResult?.toString() ?: "fetch failed",
            )
            val frameResult = attempt("network-remote-iframe-csp") {
                evalAsyncObject(
                    networkView,
                    """
                        var violations = [];
                        var listener = function (event) {
                          violations.push(event.effectiveDirective || event.violatedDirective || "unknown");
                        };
                        document.addEventListener("securitypolicyviolation", listener);
                        var frame = document.createElement("iframe");
                        frame.hidden = true;
                        frame.src = "https://probe-b.pg.local/storage.html";
                        document.body.appendChild(frame);
                        await new Promise(function (resolve) { setTimeout(resolve, 400); });
                        document.removeEventListener("securitypolicyviolation", listener);
                        frame.remove();
                        return {
                          violated: violations.some(function (value) {
                            return String(value).indexOf("frame-src") !== -1;
                          }),
                          violations: violations.join(",")
                        };
                    """.trimIndent(),
                )
            }
            record(
                "network-remote-iframe-blocked",
                frameResult != null && frameResult.optBoolean("violated", false),
                frameResult?.toString() ?: "iframe test failed",
            )
        }
    }

    private fun parsePageResults(results: JSONArray?) {
        if (results == null) {
            record("page-results-array", false, "missing results array")
            return
        }
        var count = 0
        var failed = 0
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val passed = item.optBoolean("ok", false)
            count++
            if (!passed) failed++
            record("page:" + item.optString("name", "unknown"), passed, item.optString("detail", ""))
        }
        record("page-self-tests", count > 0 && failed == 0, "$count checks, $failed failed")
    }

    private fun makeBridgeHandler(
        expected: VirtualOriginConfig,
        reportDeferred: CompletableDeferred<JSONObject>,
    ): (WebMessageCompat, Uri, Boolean, JavaScriptReplyProxy) -> Unit {
        return { message, sourceOrigin, isMainFrame, replyProxy ->
            val origin = sourceOrigin.toString().trimEnd('/')
            if (origin != expected.origin || !isMainFrame) {
                bridgeProblems.add("message from origin=$origin mainFrame=$isMainFrame")
            } else {
                val data = message.data
                if (data == null) {
                    bridgeProblems.add("non-string bridge message")
                } else {
                    try {
                        val payload = JSONObject(data)
                        when (payload.optString("type")) {
                            "probe-echo" -> {
                                val reply = JSONObject()
                                    .put("type", "bridge-echo")
                                    .put("nonce", payload.optString("nonce"))
                                replyProxy.postMessage(reply.toString())
                                bridgeReplies.incrementAndGet()
                            }
                            "probe-report" -> reportDeferred.complete(payload)
                            else -> bridgeProblems.add("unexpected message type=${payload.optString("type")}")
                        }
                    } catch (error: Throwable) {
                        bridgeProblems.add("bad bridge message: ${error.message ?: error}")
                    }
                }
            }
        }
    }

    private suspend fun clearProfileData(profileName: String): String {
        return withTimeoutOrNull(7_000) {
            suspendCancellableCoroutine { continuation ->
                val profile = try {
                    ProfileStore.getInstance().getOrCreateProfile(profileName)
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resume("error:${error.message ?: error}")
                    return@suspendCancellableCoroutine
                }
                try {
                    WebStorageCompat.deleteBrowsingData(
                        profile.webStorage,
                        Runnable {
                            if (continuation.isActive) continuation.resume("cleared")
                        },
                    )
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resume("error:${error.message ?: error}")
                }
            }
        } ?: "timeout"
    }

    private suspend fun checkStringValue(name: String, webView: WebView, expression: String, expected: String) {
        try {
            val value = evalJsString(webView, expression)
            record(name, value == expected, "$expression=$value")
        } catch (error: Throwable) {
            record(name, false, error.message ?: error.toString())
        }
    }

    private suspend fun <T> attempt(name: String, block: suspend () -> T): T? {
        return try {
            val value = block()
            record(name, true, value?.toString() ?: "ok")
            value
        } catch (error: Throwable) {
            record(name, false, error.message ?: error.toString())
            null
        }
    }

    private suspend fun awaitPageReady(
        webView: WebView,
        expectedUrl: String,
        timeoutMs: Long = 6_000,
    ): Boolean {
        val done = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val value = evalJsString(webView, "location.href + '|' + document.readyState")
                if (value == "$expectedUrl|complete") return@withTimeoutOrNull true
                delay(60)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        return done == true
    }

    private suspend fun evalJsRaw(webView: WebView, script: String): String? {
        return withTimeoutOrNull(2_500) {
            suspendCancellableCoroutine { continuation ->
                webView.evaluateJavascript(script) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
        }
    }

    private suspend fun evalJsString(webView: WebView, script: String): String? {
        val raw = evalJsRaw(webView, script) ?: return null
        if (raw == "null") return null
        return try {
            JSONTokener(raw).nextValue() as? String
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun evalAsyncObject(webView: WebView, body: String, timeoutMs: Long = 5_000): JSONObject {
        val key = "__pgAsync${asyncCounter.incrementAndGet()}"
        val wrapper = """
            (function () {
              window["$key"] = null;
              try {
                Promise.resolve((async function () {
                  $body
                })()).then(function (value) {
                  window["$key"] = { ok: true, value: (value === undefined ? null : value) };
                }, function (error) {
                  window["$key"] = { ok: false, error: String(error && (error.stack || error.message) || error) };
                });
              } catch (error) {
                window["$key"] = { ok: false, error: String(error && (error.stack || error.message) || error) };
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(wrapper, null)

        var raw: String? = null
        val done = withTimeoutOrNull(timeoutMs) {
            while (true) {
                val value = evalJsRaw(webView, "window[\"$key\"]")
                if (value != null && value != "null") {
                    raw = value
                    break
                }
                delay(50)
            }
            true
        }
        if (done != true || raw == null) {
            throw IllegalStateException("async evaluation timeout")
        }
        val envelope = JSONObject(raw!!)
        if (!envelope.optBoolean("ok", false)) {
            throw IllegalStateException(envelope.optString("error", "async evaluation failed"))
        }
        return envelope.opt("value") as? JSONObject
            ?: throw IllegalStateException("async evaluation did not return an object")
    }

    private suspend fun writeStorage(webView: WebView, value: String): JSONObject {
        val quoted = JSONObject.quote(value)
        val body = """
            localStorage.setItem("pg_probe_local", $quoted);
            document.cookie = "pg_probe_cookie=" + $quoted + "; path=/; SameSite=Lax";
            await new Promise(function (resolve, reject) {
              var request = indexedDB.open("pg_probe_db", 1);
              request.onupgradeneeded = function () {
                var db = request.result;
                if (!db.objectStoreNames.contains("kv")) db.createObjectStore("kv");
              };
              request.onerror = function () { reject(request.error || new Error("idb open failed")); };
              request.onsuccess = function () {
                var db = request.result;
                try {
                  var tx = db.transaction("kv", "readwrite");
                  tx.objectStore("kv").put($quoted, "k");
                  tx.oncomplete = function () { db.close(); resolve(true); };
                  tx.onerror = function () { db.close(); reject(tx.error || new Error("idb tx failed")); };
                } catch (error) {
                  db.close();
                  reject(error);
                }
              };
            });
            return {
              origin: location.origin,
              local: localStorage.getItem("pg_probe_local"),
              cookie: document.cookie
            };
        """.trimIndent()
        return evalAsyncObject(webView, body)
    }

    private suspend fun readStorageState(webView: WebView): JSONObject {
        val body = """
            var dbs = [];
            try {
              if (typeof indexedDB.databases === "function") dbs = await indexedDB.databases();
            } catch (_) {}
            var existed = dbs.some(function (entry) { return entry && entry.name === "pg_probe_db"; });
            var createdByOpen = false;
            var idbValue = null;
            await new Promise(function (resolve) {
              var request;
              try { request = indexedDB.open("pg_probe_db"); } catch (_) { resolve(); return; }
              request.onupgradeneeded = function () { createdByOpen = true; };
              request.onerror = function () { resolve(); };
              request.onsuccess = function () {
                var db = request.result;
                try {
                  if (db.objectStoreNames.contains("kv")) {
                    var tx = db.transaction("kv", "readonly");
                    var read = tx.objectStore("kv").get("k");
                    read.onsuccess = function () { idbValue = read.result == null ? null : read.result; };
                    read.onerror = function () {};
                    tx.oncomplete = function () { db.close(); resolve(); };
                    tx.onerror = function () { db.close(); resolve(); };
                  } else {
                    db.close();
                    resolve();
                  }
                } catch (_) {
                  try { db.close(); } catch (__) {}
                  resolve();
                }
              };
            });
            return {
              origin: location.origin,
              local: localStorage.getItem("pg_probe_local"),
              cookie: document.cookie,
              dbCount: dbs.length,
              dbExisted: existed,
              dbCreatedByOpen: createdByOpen,
              idbValue: idbValue
            };
        """.trimIndent()
        return evalAsyncObject(webView, body)
    }

    private fun stateMatches(
        state: JSONObject?,
        origin: String,
        localValue: String,
        cookieValue: String,
        idbValue: String,
        dbExisted: Boolean,
    ): Boolean {
        if (state == null) return false
        return state.optString("origin") == origin &&
            state.nullableString("local") == localValue &&
            hasCookie(state.optString("cookie"), cookieValue) &&
            state.optBoolean("dbExisted", false) == dbExisted &&
            state.nullableString("idbValue") == idbValue
    }

    private fun stateCleared(state: JSONObject?, origin: String): Boolean {
        if (state == null) return false
        return state.optString("origin") == origin &&
            state.nullableString("local") == null &&
            !state.optString("cookie").contains("pg_probe_cookie=") &&
            !state.optBoolean("dbExisted", true) &&
            state.nullableString("idbValue") == null
    }

    private fun hasCookie(cookieHeader: String, token: String): Boolean =
        cookieHeader.split(';').any { it.trim() == token }

    private fun describeState(state: JSONObject?): String {
        if (state == null) return "missing"
        return "origin=${state.optString("origin")}, local=${state.nullableString("local")}," +
            " cookie=${state.optString("cookie")}, dbExisted=${state.opt("dbExisted")}," +
            " dbCreated=${state.opt("dbCreatedByOpen")}, idb=${state.nullableString("idbValue")}"
    }

    private fun JSONObject.nullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)

    private fun bridgeProblemsSnapshot(): String =
        synchronized(bridgeProblems) { bridgeProblems.joinToString(" | ") }

    private fun record(name: String, passed: Boolean, detail: String = "") {
        val clean = detail.replace('\n', ' ').take(240)
        checks += ProbeCheck(name, passed, clean)
        Log.i(LOG_TAG, (if (passed) "PASS " else "FAIL ") + name + if (clean.isEmpty()) "" else " - $clean")
    }

    private fun finish() {
        val snapshot = checks.toList()
        val passed = snapshot.isNotEmpty() && snapshot.all { it.passed }
        val value = VirtualOriginProbeResult(snapshot, passed)
        val text = if (passed) {
            "P0-02 PASS (${value.passedCount}/${snapshot.size})"
        } else {
            "P0-02 FAIL (${value.passedCount}/${snapshot.size}) ${value.failureSummary()}"
        }
        statusView.text = text
        Log.i(LOG_TAG, text)
        if (!result.isCompleted) result.complete(value)
    }

    companion object {
        private const val LOG_TAG = "PGP0V4"
    }
}
