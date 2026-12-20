package com.aiplayground.host.runtime

import android.Manifest as AndroidManifest
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.PixelCopy
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import com.aiplayground.host.MainActivity
import com.aiplayground.host.api.ApiErrors
import com.aiplayground.host.api.ApiException
import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.settings.ForegroundSettingsProvider
import com.aiplayground.host.workspace.Manifest
import com.aiplayground.host.workspace.WorkspaceStore
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Android app runtime (P1-16..P1-21): one active WebView session at a time,
 * virtual origin + SDK + capability bridge, session state, logs, screenshot,
 * eval and perf. HTTP route code calls this from Ktor threads; UI work is
 * marshalled to the main thread. Visibility is derived from the resumed
 * RuntimeActivity plus host foreground (interactive + unlocked).
 */
class RuntimeManager(
    context: Context,
    private val workspace: WorkspaceStore,
    private val settingsProvider: ForegroundSettingsProvider,
    private val keepScreenOnProvider: () -> Boolean = { true },
) : RuntimeBridge {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val random = SecureRandom()
    val appPermissions = AppPermissionsStore(appContext)

    private sealed class PageLoadOutcome {
        data class Loaded(val url: String) : PageLoadOutcome()
        data class Failed(val message: String) : PageLoadOutcome()
        data class Crashed(val message: String) : PageLoadOutcome()
    }

    private data class PendingLoad(
        val sessionId: String,
        val future: CompletableFuture<PageLoadOutcome>,
    )

    private sealed class PermissionOwner {
        data class Web(val request: PermissionRequest, val resources: List<String>) : PermissionOwner()
        data class Location(val bridgeId: String, val accuracy: String, val timeoutMs: Int) : PermissionOwner()
    }

    private data class PendingPermission(
        val sessionId: String,
        val appId: String,
        val capabilities: List<String>,
        val index: Int,
        val owner: PermissionOwner,
    ) {
        val capability: String get() = capabilities[index]
    }

    private class ActiveLocationRequest(
        val sessionId: String,
        val appId: String,
        val bridgeId: String,
        val timeoutMs: Int,
    ) {
        var cancellationSignal: CancellationSignal? = null
        var listener: LocationListener? = null
        var timeoutRunnable: Runnable? = null
        var provider: String? = null
    }

    private class BridgeFailure(val code: String, message: String, val hint: String? = null) : Exception(message)

    // ---- session state (guarded by lock) ----
    private var controlInProgress = false
    private var currentAppId: String? = null
    private var currentSessionId: String? = null
    private var currentState = RuntimeSessionState.IDLE
    private var currentManifest: Manifest? = null
    private var currentEntry: String? = null
    private var pendingPermission: String? = null
    private var currentEnv = baseEnv()
    private var pendingLoad: PendingLoad? = null
    private var pendingPermissionRequest: PendingPermission? = null
    private var activeLocationRequest: ActiveLocationRequest? = null
    private var capabilityProbeSessionId: String? = null

    // Current or most recent session logs (kept after stop until next session starts).
    private var currentLogAppId: String? = null
    private var currentLogSessionId: String? = null
    private var currentLogBuffer: RuntimeLogBuffer? = null
    private var logSessionActive = false

    // Runtime UI refs are only touched on the main thread or under lock for reads.
    private var runtimeActivityRef: WeakReference<RuntimeActivity>? = null
    private var containerRef: FrameLayout? = null
    private var webView: ProductionRuntimeWebView? = null
    private var webViewSessionId: String? = null
    private var runtimeActivityResumed = false
    private val resumedActivityIds = mutableSetOf<Int>()

    private val pendingEval = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val pendingPerf = ConcurrentHashMap<String, CompletableFuture<JsonArray>>()
    private val motionSubscriptions = ConcurrentHashMap<String, MotionSubscription>()
    private var subscriptionCounter = 0
    private var evalCounter = 0
    private var perfCounter = 0

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {
            synchronized(lock) { resumedActivityIds.add(System.identityHashCode(activity)) }
        }

        override fun onActivityPaused(activity: Activity) {
            synchronized(lock) { resumedActivityIds.remove(System.identityHashCode(activity)) }
        }

        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            synchronized(lock) { resumedActivityIds.remove(System.identityHashCode(activity)) }
        }
    }

    init {
        (appContext as? Application)?.registerActivityLifecycleCallbacks(activityCallbacks)
    }

    // ------------------------------------------------------------ RuntimeBridge

    override fun hostForeground(): Boolean {
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        val power = appContext.getSystemService(PowerManager::class.java)
        val interactive = power?.isInteractive ?: true
        val locked = keyguard?.isKeyguardLocked ?: false
        if (!interactive || locked) return false
        return synchronized(lock) { resumedActivityIds.isNotEmpty() }
    }

    override fun snapshot(): RuntimeSnapshot {
        val env: RuntimeEnvState
        val active: Boolean
        val state: RuntimeSessionState
        val appId: String?
        val sessionId: String?
        val permission: String?
        val visible: Boolean
        synchronized(lock) {
            env = currentEnv
            active = currentSessionId != null
            state = if (active) currentState else RuntimeSessionState.IDLE
            appId = if (active) currentAppId else null
            sessionId = if (active) currentSessionId else null
            permission = if (active) pendingPermission else null
            visible = active && runtimeActivityResumed
        }
        return RuntimeSnapshot(
            state = state,
            appId = appId,
            sessionId = sessionId,
            visible = visible && hostForeground(),
            pendingPermission = permission,
            orientation = env.orientation,
            viewportCssPx = env.viewportWidthCss to env.viewportHeightCss,
            dpr = env.dpr,
            safeAreaCssPx = env.safeArea,
            colorScheme = env.colorScheme,
            fontScale = env.fontScale,
        )
    }

    override fun run(appId: String, manifest: Manifest, entry: String): RuntimeRunResult {
        val settings = settingsProvider.current()
        if (!hostForeground()) throw ApiErrors.hostNotForeground(settings, 0, 0)
        return startSession(appId, manifest, entry, replacing = false)
    }

    override fun reload(appId: String, manifest: Manifest, entry: String): RuntimeRunResult {
        val settings = settingsProvider.current()
        synchronized(lock) {
            if (currentSessionId == null || currentAppId != appId) throw ApiErrors.appNotActive(appId)
            if (!hostForeground() || !runtimeActivityResumed) {
                throw ApiErrors.runtimeNotVisible(settings, 0, 0)
            }
        }
        return startSession(appId, manifest, entry, replacing = true)
    }

    override fun stop(appId: String): RuntimeStopResult {
        synchronized(lock) {
            if (currentSessionId != null && currentAppId != appId) throw ApiErrors.appNotActive(appId)
            if (controlInProgress) throw ApiErrors.busy()
            controlInProgress = true
        }
        try {
            val hasSession = synchronized(lock) { currentSessionId != null }
            if (!hasSession) {
                withMain { finishRuntimeActivityOnMain() }
                return RuntimeStopResult()
            }
            performStop()
            return RuntimeStopResult()
        } finally {
            synchronized(lock) { controlInProgress = false }
        }
    }

    override fun logs(appId: String, sessionId: String?, after: Long, limit: Int): RuntimeLogsResult {
        val buffer: RuntimeLogBuffer?
        val logAppId: String?
        val logSessionId: String?
        val active: Boolean
        synchronized(lock) {
            buffer = currentLogBuffer
            logAppId = currentLogAppId
            logSessionId = currentLogSessionId
            active = logSessionActive && currentSessionId == logSessionId
        }
        if (buffer == null || logAppId != appId || logSessionId == null) {
            return RuntimeLogsResult(null, active = false, reset = false, events = emptyList(), nextCursor = 0, truncated = false)
        }
        if (sessionId != null && sessionId != logSessionId) {
            val query = buffer.query(after = 0, limit = limit)
            return RuntimeLogsResult(
                sessionId = logSessionId,
                active = active,
                reset = true,
                events = query.events,
                nextCursor = query.nextCursor,
                truncated = query.truncated,
            )
        }
        val query = buffer.query(after = after, limit = limit)
        return RuntimeLogsResult(
            sessionId = logSessionId,
            active = active,
            reset = false,
            events = query.events,
            nextCursor = query.nextCursor,
            truncated = query.truncated,
        )
    }

    override fun screenshot(appId: String, format: String, quality: Int, maxSide: Int): RuntimeScreenshotResult {
        beginControl()
        try {
            val view: ProductionRuntimeWebView
            val activity: RuntimeActivity
            val sessionId: String
            synchronized(lock) {
                val observation = requireLoadedVisibleLocked(appId)
                sessionId = observation.first
                view = webView ?: throw ApiErrors.notLoaded(appId, sessionId, currentState.wire)
                activity = runtimeActivityRef?.get() ?: throw ApiErrors.captureFailed("The runtime activity is not available.")
            }
            return captureScreenshotBlocking(activity, view, sessionId, format, quality, maxSide)
        } finally {
            endControl()
        }
    }

    override fun eval(appId: String, code: String, timeoutMs: Int): RuntimeEvalResult {
        beginControl()
        try {
            val view: ProductionRuntimeWebView
            val sessionId: String
            synchronized(lock) {
                val observation = requireLoadedVisibleLocked(appId)
                sessionId = observation.first
                view = webView ?: throw ApiErrors.notLoaded(appId, sessionId, currentState.wire)
            }
            val evalId = "ev-${++evalCounter}-${System.nanoTime()}"
            val future = CompletableFuture<JsonObject>()
            pendingEval[evalId] = future
            val startedNs = System.nanoTime()
            try {
                val script = buildEvalScript(evalId, code)
                withMain { view.evaluateJavascript(script, null) }
                val params = try {
                    future.get(timeoutMs.toLong() + 150L, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    throw ApiErrors.evalTimeout(timeoutMs)
                } catch (error: ExecutionException) {
                    throw ApiErrors.internalError(error.cause?.message ?: "eval failed")
                }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                return parseEvalResult(params, elapsedMs)
                    ?: throw ApiErrors.internalError("Malformed eval result from renderer.")
            } finally {
                pendingEval.remove(evalId)
            }
        } finally {
            endControl()
        }
    }

    override fun perf(appId: String, seconds: Int): RuntimePerfResult {
        beginControl()
        try {
            val view: ProductionRuntimeWebView
            val sessionId: String
            synchronized(lock) {
                val observation = requireLoadedVisibleLocked(appId)
                sessionId = observation.first
                view = webView ?: throw ApiErrors.notLoaded(appId, sessionId, currentState.wire)
            }
            val perfId = "pf-${++perfCounter}-${System.nanoTime()}"
            val future = CompletableFuture<JsonArray>()
            pendingPerf[perfId] = future
            try {
                val script = buildPerfScript(perfId, seconds)
                withMain { view.evaluateJavascript(script, null) }
                val intervals = try {
                    future.get(seconds.toLong() * 1000L + 3000L, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    throw ApiErrors.runtimeTimeout("The page did not finish rAF sampling within the expected time.")
                } catch (error: ExecutionException) {
                    throw ApiErrors.internalError(error.cause?.message ?: "perf sampling failed")
                }
                return computePerfResult(sessionId, seconds, intervals)
            } finally {
                pendingPerf.remove(perfId)
            }
        } finally {
            endControl()
        }
    }

    override fun notifyForegroundNeeded(appId: String?) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(appContext, "android.permission.POST_NOTIFICATIONS") !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val channelId = "pg_foreground_prompt"
            manager.createNotificationChannel(
                NotificationChannel(channelId, "AI Playground 前台提醒", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val hasSession = synchronized(lock) { currentSessionId != null }
            val intent = if (hasSession) {
                Intent(appContext, RuntimeActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            } else {
                Intent(appContext, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                4,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val appName = appId?.let { id ->
                runCatching { workspace.getApp(id).manifest.name }.getOrNull()
            }
            val text = if (appName != null) {
                "AI 想打开应用「$appName」，请切回 AI Playground 并解锁屏幕。"
            } else {
                "AI 需要 AI Playground 回到前台，请切回并解锁屏幕。"
            }
            val notification = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("AI Playground")
                .setContentText(text)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            manager.notify(8766, notification)
        }
    }

    // ------------------------------------------------------------ session control

    private fun startSession(appId: String, manifest: Manifest, entry: String, replacing: Boolean): RuntimeRunResult {
        val startedNs = System.nanoTime()
        beginControl()
        val sessionId = newSessionId()
        var createdFuture: CompletableFuture<PageLoadOutcome>? = null
        try {
            withMain {
                cancelPendingPermissionOnMain("session_replacing")
                cancelActiveLocationOnMain("session_replacing")
                stopAllMotionSubscriptionsOnMain()
                destroyWebViewOnMain()
            }
            synchronized(lock) {
                currentAppId = appId
                currentSessionId = sessionId
                currentState = RuntimeSessionState.LOADING
                currentManifest = manifest
                currentEntry = entry
                pendingPermission = null
                pendingPermissionRequest = null
                currentEnv = baseEnv()
                currentLogAppId = appId
                currentLogSessionId = sessionId
                currentLogBuffer = RuntimeLogBuffer()
                logSessionActive = true
                val future = CompletableFuture<PageLoadOutcome>()
                pendingLoad = PendingLoad(sessionId, future)
                createdFuture = future
            }
            appendLog(sessionId, "lifecycle", "Session started for app '$appId'", "info")

            val ready = isRuntimeActivityReady()
            if (!ready) {
                try {
                    launchRuntimeActivity()
                } catch (error: Throwable) {
                    appendLog(sessionId, "runtime", "Could not open runtime container: ${error.message ?: error}", "error")
                    return finishLoadFailure(sessionId, "load_timeout", "The runtime container could not be opened.", startedNs)
                }
                if (!waitForRuntimeActivityReady(LOAD_WAIT_MS)) {
                    appendLog(sessionId, "runtime", "Timed out waiting for the runtime container.", "error")
                    return finishLoadFailure(sessionId, "load_timeout", "The runtime container did not become visible in time.", startedNs)
                }
            }
            val activity: RuntimeActivity
            val container: FrameLayout
            synchronized(lock) {
                if (currentSessionId != sessionId) {
                    return RuntimeRunResult(appId, sessionId, RuntimeSessionState.ERROR, RuntimeRunError("load_timeout", "Session was stopped while loading."), elapsedMs(startedNs))
                }
                activity = runtimeActivityRef?.get()
                    ?: return finishLoadFailure(sessionId, "load_timeout", "The runtime container is not available.", startedNs)
                container = containerRef
                    ?: return finishLoadFailure(sessionId, "load_timeout", "The runtime container is not available.", startedNs)
            }
            try {
                withMain {
                    val env = computeEnvOnMain(activity, container, null)
                    val envJson = buildSdkEnvJson(env).toString()
                    val callbacks = SessionWebCallbacks(sessionId)
                    val view = ProductionRuntimeWebView(
                        context = activity,
                        appId = appId,
                        workspace = workspace,
                        networkAllowed = manifest.permissions.contains("network"),
                        initialEnvJson = envJson,
                        permissions = manifest.permissions,
                        callbacks = callbacks,
                    )
                    view.layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    synchronized(lock) {
                        if (currentSessionId != sessionId) return@withMain
                        currentEnv = env
                        webView = view
                        webViewSessionId = sessionId
                    }
                    // Keep the native AI overlay (added by RuntimeActivity) above the WebView.
                    container.addView(view, 0)
                    view.loadEntry(entry)
                    applyKeepScreenOnOnMain(activity)
                    view.post {
                        if (synchronized(lock) { currentSessionId == sessionId }) {
                            handleViewportChanged(sessionId)
                        }
                    }
                }
            } catch (error: Throwable) {
                appendLog(sessionId, "runtime", "WebView initialization failed: ${error.message ?: error}", "error")
                return finishLoadFailure(sessionId, "load_timeout", "WebView initialization failed: ${error.message ?: error}", startedNs)
            }

            val outcome = try {
                createdFuture!!.get(LOAD_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                null
            } catch (error: Exception) {
                PageLoadOutcome.Failed(error.message ?: "load interrupted")
            }
            val result: RuntimeRunResult
            synchronized(lock) {
                if (currentSessionId != sessionId) {
                    result = RuntimeRunResult(
                        appId, sessionId, RuntimeSessionState.ERROR,
                        RuntimeRunError("load_timeout", "Session was stopped while loading."),
                        elapsedMs(startedNs),
                    )
                } else {
                    when (outcome) {
                        is PageLoadOutcome.Loaded -> {
                            currentState = RuntimeSessionState.LOADED
                            result = RuntimeRunResult(appId, sessionId, RuntimeSessionState.LOADED, null, elapsedMs(startedNs))
                        }
                        is PageLoadOutcome.Crashed -> {
                            currentState = RuntimeSessionState.CRASHED
                            result = RuntimeRunResult(
                                appId, sessionId, RuntimeSessionState.CRASHED,
                                RuntimeRunError(com.aiplayground.host.api.ErrorCode.RENDERER_CRASHED, outcome.message),
                                elapsedMs(startedNs),
                            )
                        }
                        is PageLoadOutcome.Failed -> {
                            currentState = RuntimeSessionState.ERROR
                            result = RuntimeRunResult(
                                appId, sessionId, RuntimeSessionState.ERROR,
                                RuntimeRunError(com.aiplayground.host.api.ErrorCode.LOAD_TIMEOUT, outcome.message),
                                elapsedMs(startedNs),
                            )
                        }
                        null -> {
                            currentState = RuntimeSessionState.ERROR
                            result = RuntimeRunResult(
                                appId, sessionId, RuntimeSessionState.ERROR,
                                RuntimeRunError(com.aiplayground.host.api.ErrorCode.LOAD_TIMEOUT, "Page load timed out after ${LOAD_WAIT_MS} ms."),
                                elapsedMs(startedNs),
                            )
                        }
                    }
                }
            }
            when (result.state) {
                RuntimeSessionState.LOADED -> appendLog(sessionId, "lifecycle", "Page loaded: $entry", "info")
                RuntimeSessionState.ERROR -> appendLog(sessionId, "lifecycle", "Page load failed: ${result.error?.message ?: "unknown error"}", "error")
                RuntimeSessionState.CRASHED -> appendLog(sessionId, "runtime", "Renderer crashed: ${result.error?.message ?: "unknown"}", "error")
                else -> Unit
            }
            if (result.state == RuntimeSessionState.LOADED) {
                requestCapabilityProbe(sessionId)
            }
            return result
        } finally {
            synchronized(lock) {
                if (pendingLoad?.sessionId == sessionId) pendingLoad = null
            }
            endControl()
        }
    }

    private fun finishLoadFailure(
        sessionId: String,
        code: String,
        message: String,
        startedNs: Long,
    ): RuntimeRunResult {
        val appId: String
        synchronized(lock) {
            if (currentSessionId == sessionId) {
                currentState = if (code == com.aiplayground.host.api.ErrorCode.RENDERER_CRASHED) {
                    RuntimeSessionState.CRASHED
                } else {
                    RuntimeSessionState.ERROR
                }
            }
            appId = currentAppId ?: ""
        }
        appendLog(sessionId, "lifecycle", "Page load failed: $message", "error")
        val state = synchronized(lock) { if (currentSessionId == sessionId) currentState else RuntimeSessionState.ERROR }
        return RuntimeRunResult(appId, sessionId, state, RuntimeRunError(code, message), elapsedMs(startedNs))
    }

    private fun performStop() {
        val logSessionId = synchronized(lock) { currentLogSessionId }
        withMain {
            cancelPendingPermissionOnMain("session_stopped")
            cancelActiveLocationOnMain("session_stopped")
            stopAllMotionSubscriptionsOnMain()
            destroyWebViewOnMain()
            finishRuntimeActivityOnMain()
        }
        synchronized(lock) {
            currentAppId = null
            currentSessionId = null
            currentState = RuntimeSessionState.IDLE
            currentManifest = null
            currentEntry = null
            pendingPermission = null
            pendingPermissionRequest = null
            currentEnv = baseEnv()
            logSessionActive = false
            pendingLoad?.future?.complete(PageLoadOutcome.Failed("Session stopped"))
            pendingLoad = null
        }
        if (logSessionId != null) appendLog(logSessionId, "lifecycle", "Session stopped", "info")
    }

    /** Stops any session and closes the runtime container (used on connection close). */
    fun shutdown(@Suppress("UNUSED_PARAMETER") reason: String) {
        val hadSession = synchronized(lock) { currentSessionId != null || runtimeActivityRef != null }
        if (!hadSession) return
        val appId = synchronized(lock) { currentAppId }
        if (appId != null) {
            runCatching { stop(appId) }.onFailure { forceStopSession() }
        } else {
            forceStopSession()
        }
    }

    /**
     * Clears the per-app WebView storage (localStorage/IndexedDB/Cookies/cache) after its
     * runtime session has been stopped. Call on the main thread. Best-effort profile deletion
     * follows because Chromium may still hold the profile briefly after WebView teardown.
     */
    suspend fun clearAppProfileData(appId: String) {
        val name = VirtualOrigin.profileName(appId)
        val profile = runCatching { ProfileStore.getInstance().getProfile(name) }.getOrNull()
        if (profile != null) {
            withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine { continuation ->
                    try {
                        WebStorageCompat.deleteBrowsingData(profile.webStorage) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    } catch (_: Throwable) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
            }
        }
        runCatching { ProfileStore.getInstance().deleteProfile(name) }
    }

    override suspend fun clearAppData(appId: String) {
        clearAppProfileData(appId)
        appPermissions.reset(appId, "camera")
        appPermissions.reset(appId, "microphone")
        appPermissions.reset(appId, "location")
    }

    /** Invoked by RuntimeActivity's back handler; never blocks the main thread. */
    fun stopFromUser() {
        val appId = synchronized(lock) { currentAppId }
        if (appId == null) {
            withMain { finishRuntimeActivityOnMain() }
            return
        }
        Thread({
            runCatching { stop(appId) }.onFailure { forceStopSession() }
        }, "pg-runtime-user-stop").start()
    }

    /** Invoked by the AI drawer's reload action; never blocks the main thread. */
    fun reloadFromUser() {
        val appId = synchronized(lock) { currentAppId } ?: return
        Thread({
            try {
                val detail = workspace.getApp(appId)
                startSession(appId, detail.manifest, detail.manifest.entry, replacing = true)
            } catch (_: Throwable) {
                // Keep the current session if the manifest no longer validates; logs explain the failure.
            }
        }, "pg-runtime-user-reload").start()
    }

    private fun forceStopSession() {
        withMain {
            cancelPendingPermissionOnMain("session_stopped")
            cancelActiveLocationOnMain("session_stopped")
            stopAllMotionSubscriptionsOnMain()
            destroyWebViewOnMain()
            finishRuntimeActivityOnMain()
        }
        synchronized(lock) {
            currentAppId = null
            currentSessionId = null
            currentState = RuntimeSessionState.IDLE
            currentManifest = null
            currentEntry = null
            pendingPermission = null
            pendingPermissionRequest = null
            currentEnv = baseEnv()
            logSessionActive = false
            pendingLoad?.future?.complete(PageLoadOutcome.Failed("Session stopped"))
            pendingLoad = null
        }
    }

    // ------------------------------------------------------------ RuntimeActivity callbacks

    fun onRuntimeActivityCreated(activity: RuntimeActivity, container: FrameLayout) {
        val hasSession = synchronized(lock) {
            runtimeActivityRef = WeakReference(activity)
            containerRef = container
            currentSessionId != null
        }
        if (!hasSession) mainHandler.post { if (synchronized(lock) { currentSessionId == null }) activity.finish() }
    }

    fun onRuntimeActivityResumed(activity: RuntimeActivity) {
        val sessionId = synchronized(lock) {
            if (runtimeActivityRef?.get() !== activity) {
                null
            } else {
                runtimeActivityResumed = true
                currentSessionId
            }
        }
        if (!isCurrentRuntimeActivity(activity)) return
        webView?.onResume()
        applyKeepScreenOnOnMain(activity)
        appendLog(sessionId, "lifecycle", "Runtime visible", "info")
        if (sessionId != null) pushEnvChanged(sessionId)
    }

    fun onRuntimeActivityPaused(activity: RuntimeActivity) {
        if (!isCurrentRuntimeActivity(activity)) return
        val consentDialogWasShowing = runCatching { activity.dismissPermissionUi() }.getOrDefault(false)
        if (consentDialogWasShowing) cancelPendingPermissionOnMain("runtime_hidden")
        val sessionId = synchronized(lock) {
            runtimeActivityResumed = false
            currentSessionId
        }
        stopAllMotionSubscriptionsOnMain()
        cancelActiveLocationOnMain("runtime_hidden")
        // Standard getUserMedia streams must not keep recording while the app is hidden.
        runCatching { webView?.evaluateJavascript(STOP_MEDIA_TRACKS_JS, null) }
        webView?.onPause()
        appendLog(sessionId, "lifecycle", "Runtime hidden", "info")
    }

    fun onRuntimeActivityDestroyed(activity: RuntimeActivity) {
        if (synchronized(lock) { runtimeActivityRef?.get() === activity }) {
            cancelPendingPermissionOnMain("runtime_destroyed")
            cancelActiveLocationOnMain("runtime_destroyed")
        }
        synchronized(lock) {
            if (runtimeActivityRef?.get() === activity) {
                runtimeActivityRef = null
                containerRef = null
                runtimeActivityResumed = false
            }
        }
    }

    fun onRuntimeConfigurationChanged(activity: RuntimeActivity) {
        if (synchronized(lock) { runtimeActivityRef?.get() === activity && currentSessionId != null }) {
            val sessionId = synchronized(lock) { currentSessionId } ?: return
            handleViewportChanged(sessionId)
            applyKeepScreenOnOnMain(activity)
        }
    }

    // ------------------------------------------------------------ Web callbacks

    private inner class SessionWebCallbacks(private val sessionId: String) : RuntimeWebCallbacks {
        override fun onPageFinished(url: String) = handlePageFinished(sessionId, url)
        override fun onPageError(message: String, url: String) = handlePageError(sessionId, message)
        override fun onRenderProcessGone(description: String) = handleRenderProcessGone(sessionId, description)
        override fun onConsoleMessage(level: String, message: String, source: String, line: Int) {
            appendLog(sessionId, "console", message, level, if (line > 0) "$source:$line" else source.ifEmpty { null })
        }

        override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
            handleWebPermissionRequest(sessionId, request)
        }

        override fun onBlockedRequest(url: String, reason: String) {
            if (reason == "bridge-origin") {
                appendLog(sessionId, "bridge", "Blocked bridge message from disallowed origin: $url", "warn")
            } else {
                appendLog(sessionId, "resource", "Blocked request ($reason): $url", "warn")
            }
        }

        override fun onViewportChanged(widthPx: Int, heightPx: Int) = handleViewportChanged(sessionId)
        override fun onBridgeReady() {
            appendLog(sessionId, "bridge", "SDK bridge ready", "debug")
            pushEnvChanged(sessionId)
        }

        override fun onBridgeLog(params: JsonObject) {
            val type = params["type"]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                ?.takeIf { it == "exception" || it == "rejection" } ?: "runtime"
            val level = (params["level"] as? JsonPrimitive)?.content ?: "error"
            val message = (params["message"] as? JsonPrimitive)?.content ?: "JavaScript error"
            val source = (params["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val stack = (params["stack"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            appendLog(sessionId, type, message, level, source?.ifEmpty { null }, stack?.ifEmpty { null })
        }

        override fun onBridgeEvalResult(params: JsonObject) {
            val evalId = (params["evalId"] as? JsonPrimitive)?.content ?: return
            pendingEval[evalId]?.complete(params)
        }

        override fun onBridgePerfResult(params: JsonObject) {
            val perfId = (params["perfId"] as? JsonPrimitive)?.content ?: return
            val intervals = params["intervals"] as? JsonArray ?: return
            pendingPerf[perfId]?.complete(intervals)
        }

        override fun onBridgeRequest(id: String?, method: String, params: JsonObject): JsonObject? {
            return try {
                when (method) {
                    "motion.watch" -> handleMotionWatch(sessionId, params)
                    "motion.stop" -> {
                        handleMotionStop(params)
                        bridgeOk(JsonNull)
                    }
                    "haptics.impact" -> handleHapticsImpact(sessionId, params)
                    "haptics.vibrate" -> handleHapticsVibrate(sessionId, params)
                    "location.getCurrent" -> handleLocationGetCurrent(sessionId, id, params)
                    "__capabilities" -> {
                        handleCapabilityProbeResult(sessionId, params)
                        bridgeOk(JsonNull)
                    }
                    else -> bridgeError("internal_error", "Unknown bridge method '$method'")
                }
            } catch (failure: BridgeFailure) {
                bridgeError(failure.code, failure.message ?: failure.code, failure.hint)
            } catch (error: Throwable) {
                bridgeError("internal_error", error.message ?: "Native bridge failure")
            }
        }
    }

    private fun handlePageFinished(sessionId: String, url: String) {
        val future = synchronized(lock) {
            if (currentSessionId != sessionId || currentState != RuntimeSessionState.LOADING) null
            else pendingLoad?.takeIf { it.sessionId == sessionId }?.future
        }
        future?.complete(PageLoadOutcome.Loaded(url))
    }

    private fun handlePageError(sessionId: String, message: String) {
        val future = synchronized(lock) {
            if (currentSessionId != sessionId || currentState != RuntimeSessionState.LOADING) null
            else pendingLoad?.takeIf { it.sessionId == sessionId }?.future
        }
        future?.complete(PageLoadOutcome.Failed(message))
    }

    private fun handleRenderProcessGone(sessionId: String, description: String) {
        val future: CompletableFuture<PageLoadOutcome>?
        var loadedSession = false
        synchronized(lock) {
            if (currentSessionId != sessionId) return
            future = if (currentState == RuntimeSessionState.LOADING) {
                pendingLoad?.takeIf { it.sessionId == sessionId }?.future
            } else {
                null
            }
            if (currentState == RuntimeSessionState.LOADED || currentState == RuntimeSessionState.ERROR) {
                currentState = RuntimeSessionState.CRASHED
                loadedSession = true
            } else if (currentState == RuntimeSessionState.LOADING) {
                currentState = RuntimeSessionState.CRASHED
            }
        }
        if (future != null) {
            future.complete(PageLoadOutcome.Crashed(description))
        } else if (loadedSession) {
            appendLog(sessionId, "runtime", "Renderer crashed: $description", "error")
            withMain { destroyWebViewOnMain() }
            stopAllMotionSubscriptionsOnMain()
        }
    }

    private fun requestCapabilityProbe(sessionId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { requestCapabilityProbe(sessionId) }
            return
        }
        val view = synchronized(lock) {
            if (currentSessionId != sessionId) return
            if (currentState != RuntimeSessionState.LOADED) return
            if (capabilityProbeSessionId == sessionId) return
            capabilityProbeSessionId = sessionId
            webView?.takeIf { webViewSessionId == sessionId }
        }
        if (view != null) {
            runCatching { view.evaluateJavascript(CAPABILITY_PROBE_JS, null) }
        }
    }

    private fun handleCapabilityProbeResult(sessionId: String, params: JsonObject) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleCapabilityProbeResult(sessionId, params) }
            return
        }
        val features = params["features"] as? JsonObject ?: return
        val gpu = params["gpu"] as? JsonObject ?: return
        RuntimeCapabilities.applyProbe(appContext, features, gpu)
        val active = synchronized(lock) {
            currentSessionId == sessionId && currentState == RuntimeSessionState.LOADED
        }
        if (!active) return
        val webgl2 = (features["webgl2"] as? JsonPrimitive)?.content ?: "false"
        val webgpu = (features["webgpu"] as? JsonPrimitive)?.content ?: "false"
        val maxTextureSize = (gpu["maxTextureSize"] as? JsonPrimitive)?.content ?: "0"
        appendLog(
            sessionId,
            "runtime",
            "Capability probe: webgl2=$webgl2, webgpu=$webgpu, maxTextureSize=$maxTextureSize",
            "debug",
        )
        pushEnvChanged(sessionId)
    }

    private fun handleViewportChanged(sessionId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleViewportChanged(sessionId) }
            return
        }
        val activity: RuntimeActivity
        val view: ProductionRuntimeWebView
        val container: FrameLayout
        synchronized(lock) {
            if (currentSessionId != sessionId || webViewSessionId != sessionId) return
            activity = runtimeActivityRef?.get() ?: return
            view = webView ?: return
            container = containerRef ?: return
        }
        val previous = synchronized(lock) { currentEnv }
        val fresh = computeEnvOnMain(activity, container, view)
        if (fresh != previous) {
            synchronized(lock) {
                if (currentSessionId == sessionId) currentEnv = fresh
            }
            appendLog(
                sessionId, "viewport",
                "Viewport changed to ${fresh.viewportWidthCss}x${fresh.viewportHeightCss} CSS px (dpr ${fresh.dpr}, ${fresh.orientation})",
                "info",
            )
            pushEnvChanged(sessionId)
        }
    }

    private fun pushEnvChanged(sessionId: String) {
        val view: ProductionRuntimeWebView
        val envJson: JsonObject
        synchronized(lock) {
            if (currentSessionId != sessionId) return
            view = webView ?: return
            envJson = buildSdkEnvJson(currentEnv)
        }
        view.dispatchEvent("envChanged", envJson)
    }

    // ------------------------------------------------------------ sensitive permission chain (camera/microphone/location)

    private fun capabilityTitle(capability: String): String = when (capability) {
        "camera" -> "Camera"
        "microphone" -> "Microphone"
        "location" -> "Location"
        else -> capability
    }

    private fun androidPermissionsFor(capability: String): Array<String> = when (capability) {
        "camera" -> arrayOf(AndroidManifest.permission.CAMERA)
        "microphone" -> arrayOf(AndroidManifest.permission.RECORD_AUDIO)
        "location" -> arrayOf(
            AndroidManifest.permission.ACCESS_FINE_LOCATION,
            AndroidManifest.permission.ACCESS_COARSE_LOCATION,
        )
        else -> emptyArray()
    }

    private fun hasRequiredAndroidPermission(capability: String): Boolean = when (capability) {
        "camera" -> ContextCompat.checkSelfPermission(appContext, AndroidManifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        "microphone" -> ContextCompat.checkSelfPermission(appContext, AndroidManifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        "location" -> ContextCompat.checkSelfPermission(appContext, AndroidManifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, AndroidManifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        else -> false
    }

    private fun handleWebPermissionRequest(sessionId: String, request: PermissionRequest) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { handleWebPermissionRequest(sessionId, request) }
            return
        }
        val session = synchronized(lock) {
            if (currentSessionId != sessionId || currentManifest == null) null
            else (currentAppId ?: "") to currentManifest!!
        }
        if (session == null) {
            runCatching { request.deny() }
            return
        }
        val (appId, manifest) = session
        val origin = request.origin
        if (origin == null || !VirtualOrigin.isOwnOrigin(origin, appId)) {
            runCatching { request.deny() }
            appendLog(sessionId, "permission", "permission_denied: origin_mismatch", "warn")
            return
        }
        val resources = request.resources?.toSet() ?: emptySet()
        val wantsVideo = PermissionRequest.RESOURCE_VIDEO_CAPTURE in resources
        val wantsAudio = PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources
        val hasUnsupported = resources.any {
            it != PermissionRequest.RESOURCE_VIDEO_CAPTURE && it != PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }
        if ((!wantsVideo && !wantsAudio) || hasUnsupported) {
            runCatching { request.deny() }
            val reason = when {
                hasUnsupported -> "unsupported permission resource"
                else -> "no audio/video resource requested"
            }
            appendLog(sessionId, "permission", "permission_denied: $reason", "warn")
            return
        }
        val requestedCapabilities = buildList {
            if (wantsVideo) add("camera")
            if (wantsAudio) add("microphone")
        }
        for (capability in requestedCapabilities) {
            if (capability !in manifest.permissions) {
                runCatching { request.deny() }
                appendLog(sessionId, "permission", "permission_denied: capability_not_declared ($capability)", "warn")
                return
            }
        }
        if (pendingPermissionRequest != null) {
            runCatching { request.deny() }
            appendLog(sessionId, "permission", "permission_denied: another permission request is already pending", "warn")
            return
        }
        val pending = PendingPermission(
            sessionId = sessionId,
            appId = appId,
            capabilities = requestedCapabilities,
            index = 0,
            owner = PermissionOwner.Web(request, resources.toList()),
        )
        pendingPermissionRequest = pending
        synchronized(lock) { pendingPermission = pending.capability }
        beginPermissionAuthorization(pending)
    }

    private fun beginPermissionAuthorization(pending: PendingPermission) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { beginPermissionAuthorization(pending) }
            return
        }
        if (pendingPermissionRequest !== pending) return
        val capability = pending.capability
        when (appPermissions.get(pending.appId, capability)) {
            CapabilityConsent.DENIED -> {
                failPendingPermission(pending, "user previously denied $capability for this app")
            }
            CapabilityConsent.GRANTED -> {
                proceedToAndroidPermission(pending)
            }
            CapabilityConsent.UNKNOWN -> {
                synchronized(lock) { pendingPermission = capability }
                appendLog(pending.sessionId, "permission", "Waiting for user $capability confirmation.", "info")
                val activity = synchronized(lock) { runtimeActivityRef?.get() }
                if (activity == null) {
                    failPendingPermission(pending, "the runtime container is unavailable")
                    return
                }
                val appName = runCatching { workspace.getApp(pending.appId).manifest.name }.getOrDefault(pending.appId)
                activity.showCapabilityConsentDialog(appName, capability) { granted ->
                    onCapabilityConsentResult(pending.sessionId, granted)
                }
            }
        }
    }

    private fun onCapabilityConsentResult(sessionId: String, granted: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onCapabilityConsentResult(sessionId, granted) }
            return
        }
        val pending = pendingPermissionRequest ?: return
        if (pending.sessionId != sessionId) return
        val capability = pending.capability
        if (!granted) {
            appPermissions.set(pending.appId, capability, CapabilityConsent.DENIED)
            appendLog(sessionId, "permission", "User denied $capability access for this app.", "info")
            failPendingPermission(pending, "the user denied $capability access for this app")
            return
        }
        appPermissions.set(pending.appId, capability, CapabilityConsent.GRANTED)
        appendLog(sessionId, "permission", "User allowed $capability access for this app.", "info")
        proceedToAndroidPermission(pending)
    }

    private fun proceedToAndroidPermission(pending: PendingPermission) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { proceedToAndroidPermission(pending) }
            return
        }
        if (pendingPermissionRequest !== pending) return
        val capability = pending.capability
        if (hasRequiredAndroidPermission(capability)) {
            advancePermission(pending)
            return
        }
        val permissions = androidPermissionsFor(capability)
        if (permissions.isEmpty()) {
            failPendingPermission(pending, "unsupported capability $capability")
            return
        }
        val activity = synchronized(lock) {
            pendingPermission = capability
            runtimeActivityRef?.get()
        }
        if (activity == null) {
            failPendingPermission(pending, "the runtime container is unavailable")
            return
        }
        appendLog(pending.sessionId, "permission", "Requesting Android $capability permission.", "info")
        activity.requestRuntimePermissions(permissions) { granted ->
            mainHandler.post { onAndroidPermissionResult(pending.sessionId, capability, granted) }
        }
    }

    private fun onAndroidPermissionResult(sessionId: String, capability: String, granted: Boolean) {
        val pending = pendingPermissionRequest ?: return
        if (pending.sessionId != sessionId || pending.capability != capability) return
        if (!granted || !hasRequiredAndroidPermission(capability)) {
            failPendingPermission(pending, "Android $capability permission was denied")
            return
        }
        advancePermission(pending)
    }

    private fun advancePermission(pending: PendingPermission) {
        if (pendingPermissionRequest !== pending) return
        if (pending.index + 1 < pending.capabilities.size) {
            val next = pending.copy(index = pending.index + 1)
            pendingPermissionRequest = next
            synchronized(lock) { pendingPermission = next.capability }
            beginPermissionAuthorization(next)
            return
        }
        completePendingAuthorization(pending)
    }

    private fun completePendingAuthorization(pending: PendingPermission) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { completePendingAuthorization(pending) }
            return
        }
        if (pendingPermissionRequest !== pending) return
        pendingPermissionRequest = null
        synchronized(lock) { pendingPermission = null }
        when (val owner = pending.owner) {
            is PermissionOwner.Web -> {
                try {
                    val grantResources = pending.capabilities.mapNotNull { capability ->
                        when (capability) {
                            "camera" -> PermissionRequest.RESOURCE_VIDEO_CAPTURE
                            "microphone" -> PermissionRequest.RESOURCE_AUDIO_CAPTURE
                            else -> null
                        }
                    }.toTypedArray()
                    owner.request.grant(grantResources)
                    val label = pending.capabilities.joinToString(" and ") { capabilityTitle(it) }
                    appendLog(pending.sessionId, "permission", "$label permission granted.", "info")
                } catch (error: Throwable) {
                    runCatching { owner.request.deny() }
                    appendLog(
                        pending.sessionId, "permission",
                        "permission_denied: could not grant permission (${error.message ?: "platform error"})",
                        "warn",
                    )
                }
            }
            is PermissionOwner.Location -> {
                startLocationLookup(pending, owner)
            }
        }
    }

    private fun failPendingPermission(pending: PendingPermission, message: String) {
        if (pendingPermissionRequest === pending) pendingPermissionRequest = null
        synchronized(lock) { pendingPermission = null }
        when (val owner = pending.owner) {
            is PermissionOwner.Web -> runCatching { owner.request.deny() }
            is PermissionOwner.Location -> {
                sendLocationBridgeError(pending.sessionId, owner.bridgeId, "permission_denied", message)
            }
        }
        appendLog(pending.sessionId, "permission", "permission_denied: $message", "warn")
    }

    private fun cancelPendingPermissionOnMain(reason: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { cancelPendingPermissionOnMain(reason) }
            return
        }
        val pending = pendingPermissionRequest
        pendingPermissionRequest = null
        synchronized(lock) { pendingPermission = null }
        if (pending != null) {
            when (val owner = pending.owner) {
                is PermissionOwner.Web -> runCatching { owner.request.deny() }
                is PermissionOwner.Location -> {
                    sendLocationBridgeError(
                        pending.sessionId, owner.bridgeId, "lifecycle_inactive",
                        "Permission request cancelled ($reason).",
                    )
                }
            }
            appendLog(pending.sessionId, "permission", "Permission request cancelled ($reason).", "warn")
        }
    }

    // ------------------------------------------------------------ location (playground.location)

    private fun handleLocationGetCurrent(sessionId: String, bridgeId: String?, params: JsonObject): JsonObject? {
        requireOnlyFields(params, setOf("options"), "location.getCurrent")
        val manifest = requireBridgeSession(sessionId)
        if ("location" !in manifest.permissions) {
            throw BridgeFailure("capability_not_declared", "The app manifest does not declare the 'location' capability.")
        }
        val options = if (!params.containsKey("options")) {
            JsonObject(emptyMap())
        } else {
            params["options"] as? JsonObject
                ?: throw BridgeFailure("invalid_argument", "location.getCurrent options must be an object.")
        }
        requireOnlyFields(options, setOf("accuracy", "timeoutMs"), "location.getCurrent options")
        val accuracy = if (options.containsKey("accuracy")) {
            val value = (options["accuracy"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw BridgeFailure("invalid_argument", "location.getCurrent options.accuracy must be \"fine\" or \"coarse\".")
            if (value != "fine" && value != "coarse") {
                throw BridgeFailure("invalid_argument", "location.getCurrent options.accuracy must be \"fine\" or \"coarse\".")
            }
            value
        } else {
            "fine"
        }
        val timeoutMs = if (options.containsKey("timeoutMs")) {
            val primitive = options["timeoutMs"] as? JsonPrimitive
            val value = primitive?.takeIf { !it.isString }?.intOrNull
                ?: throw BridgeFailure("invalid_argument", "location.getCurrent options.timeoutMs must be an integer between 1000 and 30000.")
            if (value !in 1_000..30_000) {
                throw BridgeFailure("invalid_argument", "location.getCurrent options.timeoutMs must be between 1000 and 30000.")
            }
            value
        } else {
            5_000
        }
        val requestId = bridgeId
            ?: throw BridgeFailure("internal_error", "The location bridge request has no id.")
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw BridgeFailure("internal_error", "Location bridge must be called on the main thread.")
        }
        if (pendingPermissionRequest != null || activeLocationRequest != null) {
            throw BridgeFailure(
                "permission_required",
                "Another permission or location request is already in progress. Wait for it to finish and retry.",
            )
        }
        val appId = synchronized(lock) {
            if (currentSessionId == sessionId) currentAppId else null
        } ?: throw BridgeFailure("lifecycle_inactive", "The app session is no longer active.")
        val pending = PendingPermission(
            sessionId = sessionId,
            appId = appId,
            capabilities = listOf("location"),
            index = 0,
            owner = PermissionOwner.Location(requestId, accuracy, timeoutMs),
        )
        pendingPermissionRequest = pending
        synchronized(lock) { pendingPermission = "location" }
        beginPermissionAuthorization(pending)
        return null
    }

    private fun startLocationLookup(pending: PendingPermission, owner: PermissionOwner.Location) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { startLocationLookup(pending, owner) }
            return
        }
        val stillCurrent = synchronized(lock) {
            currentSessionId == pending.sessionId &&
                currentManifest?.permissions?.contains("location") == true &&
                runtimeActivityResumed && hostForeground()
        }
        if (!stillCurrent) {
            sendLocationBridgeError(pending.sessionId, owner.bridgeId, "lifecycle_inactive", "The app is not visible.")
            appendLog(pending.sessionId, "permission", "permission_denied: lifecycle_inactive before location lookup", "warn")
            return
        }
        if (!hasRequiredAndroidPermission("location")) {
            sendLocationBridgeError(pending.sessionId, owner.bridgeId, "permission_denied", "Android location permission is not granted.")
            appendLog(pending.sessionId, "permission", "permission_denied: Android location permission is not granted", "warn")
            return
        }
        val hasFeature = runCatching {
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION)
        }.getOrDefault(false)
        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (!hasFeature || manager == null) {
            sendLocationBridgeError(pending.sessionId, owner.bridgeId, "not_supported", "Location is not supported on this device.")
            appendLog(pending.sessionId, "permission", "permission_denied: location not supported", "warn")
            return
        }
        val available = runCatching { manager.getProviders(true) }.getOrDefault(emptyList())
            .filter { it != LocationManager.PASSIVE_PROVIDER }
        val hasFine = ContextCompat.checkSelfPermission(appContext, AndroidManifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val preferred = if (owner.accuracy == "fine" && hasFine) {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        } else {
            listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER)
        }
        val provider = preferred.firstOrNull { it in available }
            ?: available.firstOrNull()
            ?: runCatching { manager.getProviders(true) }.getOrDefault(emptyList()).firstOrNull()
        if (provider == null) {
            sendLocationBridgeError(
                pending.sessionId, owner.bridgeId, "sensor_unavailable",
                "No enabled location provider is available. Enable location services and retry.",
            )
            appendLog(pending.sessionId, "permission", "permission_denied: no enabled location provider", "warn")
            return
        }
        val request = ActiveLocationRequest(pending.sessionId, pending.appId, owner.bridgeId, owner.timeoutMs)
        activeLocationRequest = request
        request.provider = provider
        val timeout = Runnable {
            if (activeLocationRequest === request) {
                activeLocationRequest = null
                cleanupLocationRequest(request)
                sendLocationBridgeError(
                    request.sessionId, request.bridgeId, "timeout",
                    "Location lookup timed out.", "Increase timeoutMs or enable location services and retry.",
                )
                appendLog(request.sessionId, "location", "Location lookup timed out.", "warn")
            }
        }
        request.timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, owner.timeoutMs.toLong())
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val signal = CancellationSignal()
                request.cancellationSignal = signal
                manager.getCurrentLocation(
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(appContext),
                ) { location ->
                    onLocationResult(request, location)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        onLocationResult(request, location)
                    }

                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }
                request.listener = listener
                @Suppress("DEPRECATION")
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }
            appendLog(pending.sessionId, "location", "Waiting for a single location fix ($provider).", "info")
        } catch (error: SecurityException) {
            activeLocationRequest = null
            cleanupLocationRequest(request)
            sendLocationBridgeError(
                pending.sessionId, request.bridgeId, "permission_denied",
                "Android location permission is not granted.",
            )
            appendLog(pending.sessionId, "permission", "permission_denied: Android location permission error", "warn")
        } catch (error: Throwable) {
            activeLocationRequest = null
            cleanupLocationRequest(request)
            sendLocationBridgeError(
                pending.sessionId, request.bridgeId, "sensor_unavailable",
                "Location provider is unavailable. Enable location services and retry.",
            )
            appendLog(pending.sessionId, "permission", "permission_denied: location provider error", "warn")
        }
    }

    private fun onLocationResult(request: ActiveLocationRequest, location: Location?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onLocationResult(request, location) }
            return
        }
        if (activeLocationRequest !== request) return
        activeLocationRequest = null
        cleanupLocationRequest(request)
        val stillCurrent = synchronized(lock) {
            currentSessionId == request.sessionId && currentManifest?.permissions?.contains("location") == true
        }
        if (!stillCurrent) return
        if (location == null) {
            sendLocationBridgeError(
                request.sessionId, request.bridgeId, "sensor_unavailable",
                "Location provider returned no fix. Enable location services and retry.",
            )
            appendLog(request.sessionId, "location", "Location provider returned no fix.", "warn")
            return
        }
        val visible = runCatching { requireBridgeSession(request.sessionId) }.isSuccess
        if (!visible) {
            sendLocationBridgeError(
                request.sessionId, request.bridgeId, "lifecycle_inactive",
                "The app is not visible.",
            )
            return
        }
        val result = buildJsonObject {
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            put("accuracyMeters", if (location.hasAccuracy()) location.accuracy.toDouble() else 0.0)
            put("timestamp", if (location.time > 0) location.time else System.currentTimeMillis())
        }
        sendLocationBridgeResult(request.sessionId, request.bridgeId, bridgeOk(result))
        appendLog(
            request.sessionId, "location",
            "Location result delivered (accuracy=${if (location.hasAccuracy()) "${location.accuracy.roundToInt()}m" else "unknown"}).",
            "info",
        )
    }

    private fun cleanupLocationRequest(request: ActiveLocationRequest) {
        request.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        request.timeoutRunnable = null
        runCatching { request.cancellationSignal?.cancel() }
        request.cancellationSignal = null
        val listener = request.listener
        request.listener = null
        if (listener != null) {
            val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            runCatching { manager?.removeUpdates(listener) }
        }
    }

    private fun cancelActiveLocationOnMain(
        reason: String,
        errorCode: String = "lifecycle_inactive",
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { cancelActiveLocationOnMain(reason, errorCode) }
            return
        }
        val request = activeLocationRequest ?: return
        activeLocationRequest = null
        cleanupLocationRequest(request)
        val stillCurrent = synchronized(lock) { currentSessionId == request.sessionId }
        if (stillCurrent) {
            sendLocationBridgeError(
                request.sessionId, request.bridgeId, errorCode,
                "Location lookup cancelled ($reason).",
            )
        }
        appendLog(request.sessionId, "location", "Location lookup cancelled ($reason).", "warn")
    }

    private fun sendLocationBridgeResult(sessionId: String, bridgeId: String, envelope: JsonObject) {
        val view = synchronized(lock) {
            if (currentSessionId == sessionId) webView else null
        } ?: return
        view.sendBridgeResponse(bridgeId, envelope)
    }

    private fun sendLocationBridgeError(
        sessionId: String,
        bridgeId: String,
        code: String,
        message: String,
        hint: String? = null,
    ) {
        sendLocationBridgeResult(sessionId, bridgeId, bridgeError(code, message, hint))
    }

    /** Revokes stored per-app consent (camera/microphone/location) and stops active use. */
    fun revokeAppPermission(appId: String, capability: String) {
        appPermissions.reset(appId, capability)
        val sessionId = synchronized(lock) { if (currentAppId == appId) currentSessionId else null }
        val pendingMatches = pendingPermissionRequest?.let { it.appId == appId && capability in it.capabilities } == true
        if (pendingMatches) cancelPendingPermissionOnMain("capability_revoked")
        if (capability == "location") {
            if (synchronized(lock) { activeLocationRequest?.appId == appId }) {
                cancelActiveLocationOnMain("capability_revoked", "permission_denied")
            }
            if (sessionId != null) appendLog(sessionId, "permission", "Location permission revoked by user.", "warn")
            return
        }
        if (capability == "camera" || capability == "microphone") {
            if (sessionId != null) {
                appendLog(sessionId, "permission", "${capabilityTitle(capability)} permission revoked by user.", "warn")
                mainHandler.post {
                    val view = synchronized(lock) { if (currentSessionId == sessionId) webView else null }
                    runCatching { view?.evaluateJavascript(STOP_MEDIA_TRACKS_JS, null) }
                }
            }
        }
    }

    // ------------------------------------------------------------ bridge: motion / haptics

    private fun requireBridgeSession(sessionId: String): Manifest {
        val manifest: Manifest
        val visible: Boolean
        val state: RuntimeSessionState
        synchronized(lock) {
            if (currentSessionId != sessionId || currentManifest == null) {
                throw BridgeFailure("lifecycle_inactive", "The app session is no longer active.")
            }
            manifest = currentManifest!!
            visible = runtimeActivityResumed && hostForeground()
            state = currentState
        }
        if (!visible || (state != RuntimeSessionState.LOADING && state != RuntimeSessionState.LOADED)) {
            throw BridgeFailure("lifecycle_inactive", "The app is not visible.")
        }
        return manifest
    }

    private fun handleMotionWatch(sessionId: String, params: JsonObject): JsonObject {
        requireOnlyFields(params, setOf("options"), "motion.watch")
        val manifest = requireBridgeSession(sessionId)
        if ("motion" !in manifest.permissions) {
            throw BridgeFailure("capability_not_declared", "The app manifest does not declare the 'motion' capability.")
        }
        val options = (params["options"] as? JsonObject) ?: JsonObject(emptyMap())
        if (options.isNotEmpty()) requireOnlyFields(options, setOf("rate", "fields"), "motion.watch options")
        val rate = if (options.containsKey("rate")) {
            val primitive = options["rate"] as? JsonPrimitive
            val value = primitive?.takeIf { !it.isString }?.intOrNull
                ?: throw BridgeFailure("invalid_argument", "motion.watch options.rate must be an integer between 1 and 60.")
            if (value !in 1..60) throw BridgeFailure("invalid_argument", "motion.watch options.rate must be between 1 and 60.")
            value
        } else {
            60
        }
        val allowedFields = setOf("accel", "gyro", "orientation")
        val fields: Set<String> = if (options.containsKey("fields")) {
            val array = options["fields"] as? JsonArray
                ?: throw BridgeFailure("invalid_argument", "motion.watch options.fields must be an array of strings.")
            val values = array.map {
                (it as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content
                    ?: throw BridgeFailure("invalid_argument", "motion.watch options.fields must contain only strings.")
            }
            if (values.isEmpty() || values.any { it !in allowedFields }) {
                throw BridgeFailure("invalid_argument", "motion.watch options.fields may contain only accel, gyro and orientation.")
            }
            values.toSet()
        } else {
            allowedFields
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw BridgeFailure("internal_error", "Sensor bridge must be called on the main thread.")
        }
        val id = "sub-${++subscriptionCounter}"
        val subscription = MotionSubscription(sessionId, id, rate, fields)
        try {
            subscription.start()
        } catch (failure: BridgeFailure) {
            subscription.stop()
            throw failure
        }
        motionSubscriptions[id] = subscription
        return bridgeOk(buildJsonObject { put("subscriptionId", id) })
    }

    private fun handleMotionStop(params: JsonObject) {
        val id = (params["subscriptionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
        motionSubscriptions.remove(id)?.stop()
    }

    private fun handleHapticsImpact(sessionId: String, params: JsonObject): JsonObject {
        requireOnlyFields(params, setOf("kind"), "haptics.impact")
        val manifest = requireBridgeSession(sessionId)
        if ("haptics" !in manifest.permissions) {
            throw BridgeFailure("capability_not_declared", "The app manifest does not declare the 'haptics' capability.")
        }
        val kind = (params["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw BridgeFailure("invalid_argument", "haptics.impact requires kind: light, medium, heavy, success, warning or error.")
        val durationMs = when (kind) {
            "light" -> 20L
            "medium" -> 40L
            "heavy" -> 70L
            "success" -> 60L
            "warning" -> 85L
            "error" -> 110L
            else -> throw BridgeFailure("invalid_argument", "Unknown haptics.impact kind '$kind'.")
        }
        vibrate(durationMs)
        return bridgeOk(JsonNull)
    }

    private fun handleHapticsVibrate(sessionId: String, params: JsonObject): JsonObject {
        requireOnlyFields(params, setOf("ms"), "haptics.vibrate")
        val manifest = requireBridgeSession(sessionId)
        if ("haptics" !in manifest.permissions) {
            throw BridgeFailure("capability_not_declared", "The app manifest does not declare the 'haptics' capability.")
        }
        val ms = (params["ms"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw BridgeFailure("invalid_argument", "haptics.vibrate requires an integer duration in milliseconds.")
        if (ms !in 1..2000) throw BridgeFailure("invalid_argument", "haptics.vibrate duration must be between 1 and 2000 ms.")
        vibrate(ms)
        return bridgeOk(JsonNull)
    }

    private fun vibrate(durationMs: Long) {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            throw BridgeFailure("not_supported", "This device has no vibration hardware.")
        }
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (error: SecurityException) {
            throw BridgeFailure("internal_error", "Vibration was rejected by the platform.")
        }
    }

    private fun requireOnlyFields(obj: JsonObject, allowed: Set<String>, label: String) {
        val unknown = obj.keys.firstOrNull { it !in allowed }
        if (unknown != null) throw BridgeFailure("invalid_argument", "$label has unknown field '$unknown'.")
    }

    private fun bridgeOk(result: JsonElement): JsonObject = buildJsonObject {
        put("ok", true)
        put("result", result)
    }

    private fun bridgeError(code: String, message: String, hint: String? = null): JsonObject = buildJsonObject {
        put("ok", false)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
            if (hint != null) put("hint", hint)
        }
    }

    private inner class MotionSubscription(
        private val ownerSessionId: String,
        private val id: String,
        private val rate: Int,
        private val fields: Set<String>,
    ) {
        private val sensorManager = appContext.getSystemService(SensorManager::class.java)
        private val handler = Handler(Looper.getMainLooper())
        private val startNanos = SystemClock.elapsedRealtimeNanos()
        private val accel = FloatArray(3)
        private val gyro = FloatArray(3)
        private val rotationMatrix = FloatArray(9)
        private val angles = FloatArray(3)
        private val listeners = mutableListOf<Pair<SensorEventListener, Sensor>>()
        private var active = true
        private val intervalMs = max(16L, (1000L / rate).coerceAtLeast(16L))
        private val samplePeriodUs = (1_000_000L / rate).coerceAtLeast(10_000L).toInt()

        private val emitter = object : Runnable {
            override fun run() {
                if (!active) return
                val view = synchronized(lock) {
                    if (currentSessionId == ownerSessionId && runtimeActivityResumed && webViewSessionId == ownerSessionId) webView else null
                }
                if (view != null) {
                    val sample = buildJsonObject {
                        put("t", ((SystemClock.elapsedRealtimeNanos() - startNanos) / 1_000_000.0))
                        if ("accel" in fields) {
                            putJsonArray("accel") {
                                add((accel[0] * 1000).roundToInt() / 1000.0)
                                add((accel[1] * 1000).roundToInt() / 1000.0)
                                add((accel[2] * 1000).roundToInt() / 1000.0)
                            }
                        }
                        if ("gyro" in fields) {
                            putJsonArray("gyro") {
                                add((gyro[0] * 1000).roundToInt() / 1000.0)
                                add((gyro[1] * 1000).roundToInt() / 1000.0)
                                add((gyro[2] * 1000).roundToInt() / 1000.0)
                            }
                        }
                        if ("orientation" in fields) {
                            putJsonObject("orientation") {
                                put("roll", (angles[2] * 10000).roundToInt() / 10000.0)
                                put("pitch", (angles[1] * 10000).roundToInt() / 10000.0)
                                put("azimuth", (angles[0] * 10000).roundToInt() / 10000.0)
                            }
                        }
                    }
                    view.dispatchEvent(
                        "motion.sample",
                        buildJsonObject {
                            put("subscriptionId", id)
                            put("sample", sample)
                        },
                    )
                }
                handler.postDelayed(this, intervalMs)
            }
        }

        fun start() {
            if (sensorManager == null) throw BridgeFailure("sensor_unavailable", "Sensor service is unavailable.")
            if ("accel" in fields) {
                val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                    ?: throw BridgeFailure("sensor_unavailable", "Accelerometer is unavailable.")
                register(sensor) { values -> System.arraycopy(values, 0, accel, 0, 3) }
            }
            if ("gyro" in fields) {
                val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                    ?: throw BridgeFailure("sensor_unavailable", "Gyroscope is unavailable.")
                register(sensor) { values -> System.arraycopy(values, 0, gyro, 0, 3) }
            }
            if ("orientation" in fields) {
                val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                    ?: throw BridgeFailure("sensor_unavailable", "Rotation vector sensor is unavailable.")
                register(sensor) { values ->
                    try {
                        if (values.size >= 3) {
                            SensorManager.getRotationMatrixFromVector(rotationMatrix, values)
                            SensorManager.getOrientation(rotationMatrix, angles)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            handler.postDelayed(emitter, intervalMs)
        }

        private fun register(sensor: Sensor, onValues: (FloatArray) -> Unit) {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (active) onValues(event.values)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            val ok = sensorManager.registerListener(listener, sensor, samplePeriodUs, samplePeriodUs, handler)
            if (!ok) throw BridgeFailure("sensor_unavailable", "Could not register listener for ${sensor.type}.")
            listeners += listener to sensor
        }

        fun stop() {
            if (!active) return
            active = false
            handler.removeCallbacks(emitter)
            listeners.forEach { (listener, _) -> runCatching { sensorManager?.unregisterListener(listener) } }
            listeners.clear()
        }
    }

    private fun stopAllMotionSubscriptionsOnMain() {
        val subscriptions = motionSubscriptions.values.toList()
        motionSubscriptions.clear()
        subscriptions.forEach { runCatching { it.stop() } }
    }

    private fun handleInternalEvalResult(params: JsonObject) {
        pendingEval[(params["evalId"] as? JsonPrimitive)?.content ?: return]?.complete(params)
    }

    // ------------------------------------------------------------ eval / perf scripts

    private fun buildEvalScript(evalId: String, code: String): String {
        val idJson = JsonPrimitive(evalId).toString()
        val codeJson = JsonPrimitive(code).toString()
        return """
            (function () {
              var __pgEvalId = $idJson;
              function __pgEvalSend(payload) {
                payload.evalId = __pgEvalId;
                try {
                  if (window.__pgNative && typeof window.__pgNative.postMessage === 'function') {
                    window.__pgNative.postMessage(JSON.stringify({ method: '__evalResult', params: payload }));
                  }
                } catch (_) {}
              }
              try {
                var __pgValue;
                try {
                  __pgValue = eval($codeJson);
                } catch (error) {
                  __pgEvalSend({ ok: false, error: String(error && error.message ? error.message : error), stack: error && error.stack ? String(error.stack) : '' });
                  return;
                }
                Promise.resolve(__pgValue).then(function (value) {
                  try {
                    if (typeof value === 'undefined') {
                      __pgEvalSend({ ok: true, json: null, undefined: true });
                      return;
                    }
                    var text;
                    var unserializable = false;
                    try {
                      text = JSON.stringify(value);
                    } catch (error) {
                      text = undefined;
                    }
                    if (typeof text === 'undefined') {
                      var preview = '[unserializable]';
                      try { preview = String(value); } catch (error) { preview = '[unserializable]'; }
                      __pgEvalSend({ ok: true, json: null, preview: preview, unserializable: true });
                      return;
                    }
                    var truncated = false;
                    if (text.length > 65536) {
                      text = text.substring(0, 65536);
                      truncated = true;
                    }
                    __pgEvalSend({ ok: true, json: text, truncated: truncated });
                  } catch (error) {
                    __pgEvalSend({ ok: false, error: String(error && error.message ? error.message : error), stack: error && error.stack ? String(error.stack) : '' });
                  }
                }, function (reason) {
                  try {
                    __pgEvalSend({ ok: false, error: String(reason && reason.message ? reason.message : reason), stack: reason && reason.stack ? String(reason.stack) : '' });
                  } catch (_) {}
                });
              } catch (error) {
                __pgEvalSend({ ok: false, error: String(error && error.message ? error.message : error), stack: error && error.stack ? String(error.stack) : '' });
              }
            })();
        """.trimIndent()
    }

    private fun parseEvalResult(params: JsonObject, elapsedMs: Long): RuntimeEvalResult? {
        val ok = (params["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBoolean()
            ?: return null
        if (!ok) {
            val message = (params["error"] as? JsonPrimitive)?.content ?: "JavaScript error"
            val stack = (params["stack"] as? JsonPrimitive)?.content?.ifEmpty { null }
            throw ApiErrors.evalFailed(message, stack)
        }
        val undefined = (params["undefined"] as? JsonPrimitive)?.content?.toBoolean() == true
        if (undefined) return RuntimeEvalResult(JsonNull, elapsedMs, undefined = true)
        val unserializable = (params["unserializable"] as? JsonPrimitive)?.content?.toBoolean() == true
        if (unserializable) {
            val preview = (params["preview"] as? JsonPrimitive)?.content ?: "[unserializable]"
            return RuntimeEvalResult(JsonPrimitive(preview), elapsedMs, unserializable = true)
        }
        val truncated = (params["truncated"] as? JsonPrimitive)?.content?.toBoolean() == true
        val json = params["json"] as? JsonPrimitive
        val text = if (json != null && json.isString) json.content else null
            ?: return RuntimeEvalResult(JsonNull, elapsedMs)
        if (truncated) return RuntimeEvalResult(JsonPrimitive(text), elapsedMs, truncated = true)
        val element = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            ?: return RuntimeEvalResult(JsonPrimitive(text), elapsedMs, unserializable = true)
        return RuntimeEvalResult(element, elapsedMs)
    }

    private fun buildPerfScript(perfId: String, seconds: Int): String {
        val idJson = JsonPrimitive(perfId).toString()
        return """
            (function () {
              var __pgPerfId = $idJson;
              var __pgPerfSeconds = $seconds;
              var __pgIntervals = [];
              var __pgLast = null;
              var __pgStart = null;
              function __pgPerfTick(t) {
                if (__pgStart === null) __pgStart = t;
                if (__pgLast !== null) __pgIntervals.push(t - __pgLast);
                __pgLast = t;
                if (t - __pgStart < __pgPerfSeconds * 1000) {
                  requestAnimationFrame(__pgPerfTick);
                } else {
                  try {
                    if (window.__pgNative && typeof window.__pgNative.postMessage === 'function') {
                      window.__pgNative.postMessage(JSON.stringify({ method: '__perfResult', params: { perfId: __pgPerfId, intervals: __pgIntervals } }));
                    }
                  } catch (_) {}
                }
              }
              requestAnimationFrame(__pgPerfTick);
            })();
        """.trimIndent()
    }

    private fun computePerfResult(sessionId: String, seconds: Int, intervals: JsonArray): RuntimePerfResult {
        val values = intervals.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.content?.toDoubleOrNull() }
            .filter { it >= 0.0 }
        if (values.isEmpty()) {
            return RuntimePerfResult(sessionId, seconds, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0)
        }
        val sorted = values.sorted()
        val frames = values.size + 1
        val fps = frames.toDouble() / seconds.toDouble()
        val avg = values.sum() / values.size
        fun percentile(p: Double): Double {
            val rank = kotlin.math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
        fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
        val longFrames = values.count { it > 34.0 }
        return RuntimePerfResult(
            sessionId = sessionId,
            seconds = seconds,
            frames = frames,
            fps = round1(fps),
            frameAvgMs = round1(avg),
            frameP50Ms = round1(percentile(50.0)),
            frameP95Ms = round1(percentile(95.0)),
            frameMaxMs = round1(sorted.last()),
            longFrames = longFrames,
            longFrameThresholdMs = 34.0,
        )
    }

    // ------------------------------------------------------------ screenshot

    private fun captureScreenshotBlocking(
        activity: RuntimeActivity,
        view: ProductionRuntimeWebView,
        sessionId: String,
        format: String,
        quality: Int,
        maxSide: Int,
    ): RuntimeScreenshotResult {
        val future = CompletableFuture<RuntimeScreenshotResult>()
        mainHandler.post {
            try {
                val window = activity.window
                val decor = window.decorView
                val windowWidth = decor.width
                val windowHeight = decor.height
                if (windowWidth <= 0 || windowHeight <= 0) {
                    future.completeExceptionally(ApiErrors.captureFailed("The runtime window has no size."))
                    return@post
                }
                val windowBitmap = Bitmap.createBitmap(windowWidth, windowHeight, Bitmap.Config.ARGB_8888)
                val startPixelCopy: () -> Unit = {
                    try {
                        PixelCopy.request(window, windowBitmap, { resultCode ->
                            activity.restoreOverlayAfterCapture()
                            try {
                                if (resultCode != PixelCopy.SUCCESS) {
                                    windowBitmap.recycle()
                                    future.completeExceptionally(ApiErrors.captureFailed("PixelCopy failed with result code $resultCode."))
                                    return@request
                                }
                                val location = IntArray(2)
                                view.getLocationInWindow(location)
                                val viewWidth = view.width
                                val viewHeight = view.height
                                if (viewWidth <= 0 || viewHeight <= 0 ||
                                    location[0] < 0 || location[1] < 0 ||
                                    location[0] + viewWidth > windowWidth || location[1] + viewHeight > windowHeight
                                ) {
                                    windowBitmap.recycle()
                                    future.completeExceptionally(ApiErrors.captureFailed("The runtime view is not inside the capturable window area."))
                                    return@request
                                }
                                var output = Bitmap.createBitmap(windowBitmap, location[0], location[1], viewWidth, viewHeight)
                                if (output !== windowBitmap) windowBitmap.recycle()
                                val longest = max(viewWidth, viewHeight)
                                if (maxSide < longest) {
                                    val scale = maxSide.toDouble() / longest.toDouble()
                                    val scaledWidth = max(1, (viewWidth * scale).roundToInt())
                                    val scaledHeight = max(1, (viewHeight * scale).roundToInt())
                                    val scaled = Bitmap.createScaledBitmap(output, scaledWidth, scaledHeight, true)
                                    if (scaled !== output) {
                                        output.recycle()
                                        output = scaled
                                    }
                                }
                                val bytes = ByteArrayOutputStream()
                                val compressFormat = if (format == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                                val compressQuality = if (format == "png") 100 else quality
                                if (!output.compress(compressFormat, compressQuality, bytes)) {
                                    output.recycle()
                                    future.completeExceptionally(ApiErrors.captureFailed("Image encoding failed."))
                                    return@request
                                }
                                val density = activity.resources.displayMetrics.density
                                val cssWidth = (viewWidth / density).roundToInt()
                                val cssHeight = (viewHeight / density).roundToInt()
                                val cssWidthDouble = viewWidth.toDouble() / density.toDouble()
                                val scale = output.width.toDouble() / cssWidthDouble
                                val result = RuntimeScreenshotResult(
                                    bytes = bytes.toByteArray(),
                                    contentType = if (format == "png") "image/png" else "image/jpeg",
                                    width = output.width,
                                    height = output.height,
                                    cssViewport = "${cssWidth}x${cssHeight}",
                                    scale = scale,
                                    sessionId = sessionId,
                                    capturedAtMs = System.currentTimeMillis(),
                                )
                                output.recycle()
                                future.complete(result)
                            } catch (error: Throwable) {
                                runCatching { windowBitmap.recycle() }
                                future.completeExceptionally(
                                    (error as? ApiException) ?: ApiErrors.captureFailed(error.message ?: "Screenshot failed."),
                                )
                            }
                        }, mainHandler)
                    } catch (error: Throwable) {
                        activity.restoreOverlayAfterCapture()
                        runCatching { windowBitmap.recycle() }
                        future.completeExceptionally(
                            (error as? ApiException) ?: ApiErrors.captureFailed(error.message ?: "Screenshot failed."),
                        )
                    }
                }
                mainHandler.postDelayed({ activity.restoreOverlayAfterCapture() }, 3_000L)
                activity.hideOverlayForCapture(startPixelCopy)
            } catch (error: Throwable) {
                runCatching { activity.restoreOverlayAfterCapture() }
                future.completeExceptionally(
                    (error as? ApiException) ?: ApiErrors.captureFailed(error.message ?: "Screenshot failed."),
                )
            }
        }
        return try {
            future.get(8, TimeUnit.SECONDS)
        } catch (error: Exception) {
            val cause = (error as? ExecutionException)?.cause
            throw (cause as? ApiException) ?: ApiErrors.captureFailed(cause?.message ?: error.message ?: "Screenshot timed out.")
        }
    }

    // ------------------------------------------------------------ helpers

    private fun beginControl() {
        synchronized(lock) {
            if (controlInProgress) throw ApiErrors.busy()
            controlInProgress = true
        }
    }

    private fun endControl() {
        synchronized(lock) { controlInProgress = false }
    }

    private fun requireLoadedVisibleLocked(appId: String): Pair<String, Manifest> {
        val sessionId = currentSessionId
        if (sessionId == null || currentAppId != appId) throw ApiErrors.appNotActive(appId)
        if (currentState != RuntimeSessionState.LOADED) throw ApiErrors.notLoaded(appId, sessionId, currentState.wire)
        if (!runtimeActivityResumed || !hostForeground()) {
            throw ApiErrors.runtimeNotVisible(settingsProvider.current(), 0, 0)
        }
        val manifest = currentManifest ?: throw ApiErrors.notLoaded(appId, sessionId, currentState.wire)
        return sessionId to manifest
    }

    private fun isRuntimeActivityReady(): Boolean = synchronized(lock) {
        runtimeActivityResumed && runtimeActivityRef?.get() != null && containerRef != null
    }

    private fun isCurrentRuntimeActivity(activity: RuntimeActivity): Boolean =
        synchronized(lock) { runtimeActivityRef?.get() === activity }

    private fun waitForRuntimeActivityReady(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (isRuntimeActivityReady()) return true
            Thread.sleep(20)
        }
        return isRuntimeActivityReady()
    }

    private fun launchRuntimeActivity() {
        val intent = Intent(appContext, RuntimeActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        appContext.startActivity(intent)
    }

    private fun finishRuntimeActivityOnMain() {
        val activity = synchronized(lock) { runtimeActivityRef?.get() }
        if (activity != null && !activity.isFinishing) runCatching { activity.finish() }
    }

    private fun destroyWebViewOnMain() {
        val view = webView
        webView = null
        webViewSessionId = null
        if (view != null) {
            runCatching { view.onPause() }
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.destroy() }
        }
    }

    private fun applyKeepScreenOnOnMain(activity: RuntimeActivity) {
        val keep = shouldKeepScreenOn()
        if (keep) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun shouldKeepScreenOn(): Boolean {
        val manifestKeepAwake = synchronized(lock) { currentManifest?.keepAwake == true }
        return manifestKeepAwake || keepScreenOnProvider()
    }

    private fun <T> withMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val future = CompletableFuture<T>()
        mainHandler.post {
            try {
                future.complete(block())
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        return try {
            future.get(8, TimeUnit.SECONDS)
        } catch (error: Exception) {
            val cause = (error as? ExecutionException)?.cause ?: error
            throw (cause as? RuntimeException) ?: RuntimeException(cause)
        }
    }

    private fun computeEnvOnMain(
        activity: RuntimeActivity,
        container: FrameLayout?,
        view: ProductionRuntimeWebView?,
    ): RuntimeEnvState {
        val metrics = activity.resources.displayMetrics
        val density = metrics.density.takeIf { it > 0f } ?: 1f
        var widthPx = view?.width?.takeIf { it > 0 } ?: container?.width?.takeIf { it > 0 } ?: 0
        var heightPx = view?.height?.takeIf { it > 0 } ?: container?.height?.takeIf { it > 0 } ?: 0
        if (widthPx <= 0) widthPx = metrics.widthPixels
        if (heightPx <= 0) heightPx = metrics.heightPixels
        val config = activity.resources.configuration
        val orientation = if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return RuntimeEnvState(
            viewportWidthCss = (widthPx / density).roundToInt().coerceAtLeast(0),
            viewportHeightCss = (heightPx / density).roundToInt().coerceAtLeast(0),
            dpr = density.toDouble(),
            safeArea = RuntimeSafeArea(),
            orientation = orientation,
            colorScheme = if (dark) "dark" else "light",
            fontScale = config.fontScale.toDouble(),
        )
    }

    private fun baseEnv(): RuntimeEnvState {
        val config = appContext.resources.configuration
        val density = appContext.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val orientation = if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return RuntimeEnvState(
            dpr = density.toDouble(),
            orientation = orientation,
            colorScheme = if (dark) "dark" else "light",
            fontScale = config.fontScale.toDouble(),
        )
    }

    private fun buildSdkEnvJson(env: RuntimeEnvState): JsonObject = buildJsonObject {
        putJsonObject("viewport") {
            put("width", env.viewportWidthCss)
            put("height", env.viewportHeightCss)
        }
        put("dpr", env.dpr)
        putJsonObject("safeArea") {
            put("top", env.safeArea.top)
            put("right", env.safeArea.right)
            put("bottom", env.safeArea.bottom)
            put("left", env.safeArea.left)
        }
        put("orientation", env.orientation)
        put("colorScheme", env.colorScheme)
        put("fontScale", env.fontScale)
        put("features", RuntimeCapabilities.features(appContext))
        put("sdkVersion", ApiContract.SDK_VERSION)
    }

    private fun appendLog(
        sessionId: String?,
        type: String,
        message: String,
        level: String? = null,
        source: String? = null,
        stack: String? = null,
    ) {
        val buffer: RuntimeLogBuffer?
        synchronized(lock) {
            buffer = if (sessionId != null && sessionId == currentLogSessionId) currentLogBuffer else null
        }
        buffer?.add(type = type, message = message, level = level, source = source, stack = stack)
    }

    private fun newSessionId(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return "s-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun elapsedMs(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000L

    private companion object {
        const val LOAD_WAIT_MS = 5_000L
        const val CAPABILITY_PROBE_JS =
            "(function(){" +
                "var result={features:{webgl2:false,webgpu:false,wasm:false,worker:false,audioWorklet:false},gpu:{vendor:'unknown',renderer:'unknown',maxTextureSize:0}};" +
                "var sent=false;" +
                "function finish(){if(sent){return;}sent=true;try{if(window.__pgNative&&typeof window.__pgNative.postMessage==='function'){window.__pgNative.postMessage(JSON.stringify({method:'__capabilities',params:result}));}}catch(e){}}" +
                "try{result.features.wasm=typeof WebAssembly==='object';}catch(e){}" +
                "try{result.features.worker=typeof Worker==='function';}catch(e){}" +
                "try{result.features.audioWorklet=typeof AudioWorkletNode==='function';}catch(e){}" +
                "try{var canvas=document.createElement('canvas');var gl=canvas.getContext('webgl2');if(gl){" +
                "result.features.webgl2=true;" +
                "var dbg=gl.getExtension('WEBGL_debug_renderer_info');" +
                "var vendor=dbg?gl.getParameter(dbg.UNMASKED_VENDOR_WEBGL):gl.getParameter(gl.VENDOR);" +
                "var renderer=dbg?gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL):gl.getParameter(gl.RENDERER);" +
                "result.gpu.vendor=vendor?String(vendor):'unknown';result.gpu.renderer=renderer?String(renderer):'unknown';" +
                "result.gpu.maxTextureSize=Number(gl.getParameter(gl.MAX_TEXTURE_SIZE))||0;" +
                "var lose=gl.getExtension('WEBGL_lose_context');if(lose){lose.loseContext();}" +
                "}}catch(e){}" +
                "try{if(navigator.gpu&&typeof navigator.gpu.requestAdapter==='function'){" +
                "navigator.gpu.requestAdapter().then(function(adapter){if(!adapter){finish();return;}" +
                "result.features.webgpu=true;" +
                "var applyInfo=function(info){try{if(info){if(info.vendor&&result.gpu.vendor==='unknown'){result.gpu.vendor=String(info.vendor);}if(info.architecture&&result.gpu.renderer==='unknown'){result.gpu.renderer=String(info.architecture);}if(info.description&&result.gpu.renderer==='unknown'){result.gpu.renderer=String(info.description);}}}catch(e){}finish();};" +
                "try{if(adapter.info){applyInfo(adapter.info);}else if(typeof adapter.requestAdapterInfo==='function'){adapter.requestAdapterInfo().then(applyInfo).catch(function(){finish();});}else{finish();}}catch(e){finish();}" +
                "}).catch(function(){finish();});" +
                "setTimeout(finish,2500);" +
                "}else{finish();}}catch(e){finish();}" +
                "})();"
        const val STOP_MEDIA_TRACKS_JS =
            "(function(){try{if(typeof window.__pgStopMediaTracks==='function'){window.__pgStopMediaTracks();}}catch(e){}" +
                "try{document.querySelectorAll('video,audio').forEach(function(v){" +
                "if(v&&v.srcObject){v.srcObject.getTracks().forEach(function(t){try{t.stop();}catch(e){}});v.srcObject=null;}" +
                "});}catch(e){}})();"
    }
}
