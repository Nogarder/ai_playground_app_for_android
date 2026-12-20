package com.aiplayground.host.runtime

import com.aiplayground.host.workspace.Manifest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

enum class RuntimeSessionState(val wire: String) {
    IDLE("idle"),
    LOADING("loading"),
    LOADED("loaded"),
    ERROR("error"),
    CRASHED("crashed"),
}

data class RuntimeSafeArea(
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
)

data class RuntimeEnvState(
    val viewportWidthCss: Int = 0,
    val viewportHeightCss: Int = 0,
    val dpr: Double = 1.0,
    val safeArea: RuntimeSafeArea = RuntimeSafeArea(),
    val orientation: String = "portrait",
    val colorScheme: String = "light",
    val fontScale: Double = 1.0,
)

data class RuntimeSnapshot(
    val state: RuntimeSessionState = RuntimeSessionState.IDLE,
    val appId: String? = null,
    val sessionId: String? = null,
    val visible: Boolean = false,
    val pendingPermission: String? = null,
    val orientation: String = "portrait",
    val viewportCssPx: Pair<Int, Int> = 0 to 0,
    val dpr: Double = 1.0,
    val safeAreaCssPx: RuntimeSafeArea = RuntimeSafeArea(),
    val colorScheme: String = "light",
    val fontScale: Double = 1.0,
) {
    val active: Boolean get() = appId != null && sessionId != null && state != RuntimeSessionState.IDLE
    val loaded: Boolean get() = state == RuntimeSessionState.LOADED
}

data class RuntimeRunError(val code: String, val message: String)

data class RuntimeRunResult(
    val appId: String,
    val sessionId: String,
    val state: RuntimeSessionState,
    val error: RuntimeRunError?,
    val elapsedMs: Long,
)

data class RuntimeStopResult(val state: String = "idle")

@Serializable
data class RuntimeLogEvent(
    val seq: Long,
    val ts: Long,
    val type: String,
    val message: String,
    val level: String? = null,
    val source: String? = null,
    val stack: String? = null,
    val dropped: Int? = null,
)

data class RuntimeLogsResult(
    val sessionId: String?,
    val active: Boolean,
    val reset: Boolean,
    val events: List<RuntimeLogEvent>,
    val nextCursor: Long,
    val truncated: Boolean,
)

data class RuntimeScreenshotResult(
    val bytes: ByteArray,
    val contentType: String,
    val width: Int,
    val height: Int,
    val cssViewport: String,
    val scale: Double,
    val sessionId: String,
    val capturedAtMs: Long,
)

data class RuntimeEvalResult(
    val result: JsonElement,
    val elapsedMs: Long,
    val truncated: Boolean = false,
    val unserializable: Boolean = false,
    val undefined: Boolean = false,
)

data class RuntimePerfResult(
    val sessionId: String,
    val seconds: Int,
    val frames: Int,
    val fps: Double,
    val frameAvgMs: Double,
    val frameP50Ms: Double,
    val frameP95Ms: Double,
    val frameMaxMs: Double,
    val longFrames: Int,
    val longFrameThresholdMs: Double = 34.0,
)

/**
 * Bridge between the HTTP API layer and the app runtime. Wait-for-foreground
 * timing and error construction live in ApiServer so they are testable without
 * Android; bridge methods re-check session ownership/state/visibility and throw
 * ApiException with the canonical runtime error codes when preconditions fail.
 */
interface RuntimeBridge {
    fun snapshot(): RuntimeSnapshot = RuntimeSnapshot()
    fun hostForeground(): Boolean = false
    fun notifyForegroundNeeded(appId: String?) {}
    fun run(appId: String, manifest: Manifest, entry: String): RuntimeRunResult
    fun reload(appId: String, manifest: Manifest, entry: String): RuntimeRunResult
    fun stop(appId: String): RuntimeStopResult
    fun logs(appId: String, sessionId: String?, after: Long, limit: Int): RuntimeLogsResult
    fun screenshot(appId: String, format: String, quality: Int, maxSide: Int): RuntimeScreenshotResult
    fun eval(appId: String, code: String, timeoutMs: Int): RuntimeEvalResult
    fun perf(appId: String, seconds: Int): RuntimePerfResult
    /** Called after the runtime session has been stopped; clears per-app WebView storage and camera consent. */
    suspend fun clearAppData(appId: String) {}
}

/** Used when no runtime is attached (e.g. isolated JVM API tests); runtime routes fail with canonical errors. */
object UnavailableRuntimeBridge : RuntimeBridge {
    override fun hostForeground(): Boolean = false

    private fun noSession(appId: String): Nothing = throw com.aiplayground.host.api.ApiException(
        status = 409,
        code = com.aiplayground.host.api.ErrorCode.APP_NOT_ACTIVE,
        message = "No active runtime session exists for app '$appId'.",
        hint = "Call POST /api/v1/apps/$appId/run first, then retry.",
    )

    override fun run(appId: String, manifest: Manifest, entry: String): RuntimeRunResult =
        throw com.aiplayground.host.api.ApiException(
            status = 409,
            code = com.aiplayground.host.api.ErrorCode.HOST_NOT_FOREGROUND,
            message = "The app runtime is not available in this host process.",
            hint = "Bring AI Playground to the foreground on the phone and retry the run request.",
        )

    override fun reload(appId: String, manifest: Manifest, entry: String): RuntimeRunResult = run(appId, manifest, entry)
    override fun stop(appId: String): RuntimeStopResult = RuntimeStopResult()
    override fun logs(appId: String, sessionId: String?, after: Long, limit: Int): RuntimeLogsResult =
        RuntimeLogsResult(null, active = false, reset = false, events = emptyList(), nextCursor = 0, truncated = false)

    override fun screenshot(appId: String, format: String, quality: Int, maxSide: Int): RuntimeScreenshotResult =
        noSession(appId)

    override fun eval(appId: String, code: String, timeoutMs: Int): RuntimeEvalResult = noSession(appId)

    override fun perf(appId: String, seconds: Int): RuntimePerfResult = noSession(appId)
}
