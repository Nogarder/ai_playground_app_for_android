package com.aiplayground.host.api

import com.aiplayground.host.settings.ForegroundSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Canonical JSON settings for API payloads (defaults omitted, unknown request fields rejected by handlers). */
val ApiJson: Json = Json {
    encodeDefaults = false
    explicitNulls = false
    ignoreUnknownKeys = false
    isLenient = false
}

object ErrorCode {
    const val BAD_REQUEST = "bad_request"
    const val UNSUPPORTED_PROTOCOL = "unsupported_protocol"
    const val PATH_INVALID = "path_invalid"
    const val NOT_A_DIRECTORY = "not_a_directory"
    const val UNAUTHORIZED = "unauthorized"
    const val CODE_INVALID = "code_invalid"
    const val CLIENT_LIMIT_REACHED = "client_limit_reached"
    const val HANDSHAKE_CLOSED = "handshake_closed"
    const val NOT_FOUND = "not_found"
    const val METHOD_NOT_ALLOWED = "method_not_allowed"
    const val APP_NOT_FOUND = "app_not_found"
    const val SNAPSHOT_NOT_FOUND = "snapshot_not_found"
    const val TRASH_NOT_FOUND = "trash_not_found"
    const val TRASH_CONFLICT = "trash_conflict"
    const val TOPIC_NOT_FOUND = "topic_not_found"
    const val FILE_NOT_FOUND = "file_not_found"
    const val FILE_CONFLICT = "file_conflict"
    const val FILE_EXISTS = "file_exists"
    const val PATCH_CONFLICT = "patch_conflict"
    const val DIRECTORY_NOT_EMPTY = "directory_not_empty"
    const val FILE_TOO_LARGE = "file_too_large"
    const val REQUEST_TOO_LARGE = "request_too_large"
    const val QUOTA_EXCEEDED = "quota_exceeded"
    const val MANIFEST_INVALID = "manifest_invalid"
    const val MANIFEST_ID_IMMUTABLE = "manifest_id_immutable"
    const val AGENT_SCOPE_DENIED = "agent_scope_denied"
    const val TEMPLATE_READ_ONLY = "template_read_only"
    const val ENTRY_MISSING = "entry_missing"
    const val ENCODING_INVALID = "encoding_invalid"
    const val TOO_MANY_REQUESTS = "too_many_requests"
    const val APP_NOT_ACTIVE = "app_not_active"
    const val NOT_LOADED = "not_loaded"
    const val HOST_NOT_FOREGROUND = "host_not_foreground"
    const val RUNTIME_NOT_VISIBLE = "runtime_not_visible"
    const val BUSY = "busy"
    const val LOAD_TIMEOUT = "load_timeout"
    const val RENDERER_CRASHED = "renderer_crashed"
    const val RUNTIME_TIMEOUT = "runtime_timeout"
    const val EVAL_TIMEOUT = "eval_timeout"
    const val EVAL_FAILED = "eval_failed"
    const val CAPTURE_FAILED = "capture_failed"
    const val INTERNAL_ERROR = "internal_error"
}

@Serializable
data class ApiErrorPayload(
    val code: String,
    val message: String,
    val hint: String,
    val details: JsonObject? = null,
)

@Serializable
data class ApiErrorResponse(val error: ApiErrorPayload)

/**
 * Thrown by API handlers; converted to the canonical error envelope by the HTTP layer.
 * Never put credentials, tokens, verification codes or full request bodies in details.
 */
class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val hint: String,
    val details: JsonObject? = null,
    val headers: Map<String, String> = emptyMap(),
) : RuntimeException(message) {
    fun toResponse(): ApiErrorResponse = ApiErrorResponse(
        ApiErrorPayload(code = code, message = message, hint = hint, details = details),
    )
}

object ApiErrors {
    fun error(
        status: Int,
        code: String,
        message: String,
        hint: String,
        details: JsonObject? = null,
        headers: Map<String, String> = emptyMap(),
    ): ApiException = ApiException(status, code, message, hint, details, headers)

    fun badRequest(
        message: String = "The request is invalid.",
        hint: String = "Check the request body and query parameters against docs/API_CONTRACT.md (or GET /api/v1/agent-tools).",
        field: String? = null,
        parameter: String? = null,
        reason: String? = null,
        details: JsonObject? = null,
    ): ApiException {
        val merged = buildJsonObject {
            details?.forEach { (key, value) -> put(key, value) }
            if (field != null) put("field", field)
            if (parameter != null) put("parameter", parameter)
            if (reason != null) put("reason", reason)
        }
        return ApiException(400, ErrorCode.BAD_REQUEST, message, hint, merged.takeIf { it.isNotEmpty() })
    }

    fun unauthorized(
        hint: String = "The long key is missing, invalid or revoked. Do not retry with the same key; ask the user to start/reset the connection and complete a new handshake.",
    ): ApiException = ApiException(401, ErrorCode.UNAUTHORIZED, "Authorization is missing or no longer valid.", hint)

    fun notFound(hint: String = "Check the path or read GET /api/v1/manual and GET /api/v1/agent-tools."): ApiException =
        ApiException(404, ErrorCode.NOT_FOUND, "No API route matches this path.", hint)

    fun methodNotAllowed(allow: String): ApiException = ApiException(
        status = 405,
        code = ErrorCode.METHOD_NOT_ALLOWED,
        message = "This HTTP method is not supported for this route.",
        hint = "Use $allow for this route.",
        headers = mapOf("Allow" to allow),
    )

    fun appNotFound(appId: String): ApiException = ApiException(
        status = 404,
        code = ErrorCode.APP_NOT_FOUND,
        message = "App '$appId' does not exist.",
        hint = "Call GET /api/v1/apps to list available app ids.",
        details = buildJsonObject { put("appId", appId) },
    )

    fun snapshotNotFound(appId: String, snapshotId: String): ApiException = ApiException(
        status = 404,
        code = ErrorCode.SNAPSHOT_NOT_FOUND,
        message = "Snapshot '$snapshotId' does not exist for app '$appId'.",
        hint = "Call GET /api/v1/apps/$appId/snapshots to list snapshot ids.",
        details = buildJsonObject {
            put("appId", appId)
            put("snapshotId", snapshotId)
        },
    )

    fun trashNotFound(trashId: String): ApiException = ApiException(
        status = 404,
        code = ErrorCode.TRASH_NOT_FOUND,
        message = "Trash entry '$trashId' does not exist.",
        hint = "Call GET /api/v1/trash to list current trash entries; expired entries are removed after 7 days.",
        details = buildJsonObject { put("trashId", trashId) },
    )

    fun trashConflict(appId: String, trashId: String): ApiException = ApiException(
        status = 409,
        code = ErrorCode.TRASH_CONFLICT,
        message = "App id '$appId' already exists, so trash entry '$trashId' cannot be restored in place.",
        hint = "Delete or rename the existing app with id '$appId', then retry restoring the trash entry.",
        details = buildJsonObject {
            put("appId", appId)
            put("trashId", trashId)
        },
    )

    fun agentScopeDenied(permission: String, appId: String? = null): ApiException = ApiException(
        status = 403,
        code = ErrorCode.AGENT_SCOPE_DENIED,
        message = "The phone user's Agent scope settings do not allow this operation.",
        hint = "Ask the user to review 'Agent operation scope' (Agent 操作范围许可) in Settings on the phone, then retry.",
        details = buildJsonObject {
            put("permission", permission)
            if (appId != null) put("appId", appId)
        },
    )

    fun templateReadOnly(resourceId: String): ApiException = ApiException(
        status = 403,
        code = ErrorCode.TEMPLATE_READ_ONLY,
        message = "Template/demo resource '$resourceId' is read-only and cannot be modified or deleted.",
        hint = "Templates/demos are Agent-only read-only reference resources; read GET /api/v1/templates, then create an editable copy with POST /api/v1/apps (template=...).",
        details = buildJsonObject { put("templateId", resourceId) },
    )

    fun fileNotFound(path: String, hint: String = "List the parent directory with GET /files to see existing paths."): ApiException =
        ApiException(
            status = 404,
            code = ErrorCode.FILE_NOT_FOUND,
            message = "File or directory '$path' does not exist.",
            hint = hint,
            details = buildJsonObject { put("path", path) },
        )

    fun pathInvalid(path: String, reason: String, hint: String? = null): ApiException = ApiException(
        status = 400,
        code = ErrorCode.PATH_INVALID,
        message = "Path '$path' is not allowed.",
        hint = hint ?: "Use a relative POSIX path inside the app directory (no absolute path, '..', empty segments, backslash or symlink).",
        details = buildJsonObject {
            put("path", path)
            put("reason", reason)
        },
    )

    fun internalError(hint: String = "The host hit an unexpected error. Check logs or retry the request."): ApiException =
        ApiException(500, ErrorCode.INTERNAL_ERROR, "Internal server error.", hint)

    fun appNotActive(appId: String): ApiException = ApiException(
        status = 409,
        code = ErrorCode.APP_NOT_ACTIVE,
        message = "App '$appId' is not the active runtime session.",
        hint = "Call POST /api/v1/apps/$appId/run first. Use GET /api/v1/info to see the active app.",
        details = buildJsonObject { put("appId", appId) },
    )

    fun notLoaded(appId: String, sessionId: String? = null, state: String? = null): ApiException = ApiException(
        status = 409,
        code = ErrorCode.NOT_LOADED,
        message = "The runtime session for app '$appId' is not loaded.",
        hint = "Wait for loading to finish, or call POST /api/v1/apps/$appId/reload (or run).",
        details = buildJsonObject {
            put("appId", appId)
            if (sessionId != null) put("sessionId", sessionId)
            if (state != null) put("state", state)
        },
    )

    fun foregroundDetails(settings: ForegroundSettings, effectiveWaitMs: Int, waitedMs: Int): JsonObject =
        buildJsonObject {
            put("requiresForeground", true)
            put("userAction", "bring_host_to_foreground")
            put("retryable", true)
            put("maxRetries", settings.foregroundMaxRetries)
            put("retryAfterMs", settings.foregroundRetryAfterMs)
            put("waitedMs", waitedMs)
            put("waitForForegroundMs", effectiveWaitMs)
            put("settingForegroundWaitMs", settings.foregroundWaitMs)
        }

    fun hostNotForeground(settings: ForegroundSettings, effectiveWaitMs: Int, waitedMs: Int): ApiException =
        ApiException(
            status = 409,
            code = ErrorCode.HOST_NOT_FOREGROUND,
            message = "The host app is not in the foreground or the phone screen is locked.",
            hint = "Ask the user to unlock the phone and bring AI Playground to the foreground, then retry. " +
                "Wait retryAfterMs between attempts (maxRetries is suggested, not enforced).",
            details = foregroundDetails(settings, effectiveWaitMs, waitedMs),
        )

    fun runtimeNotVisible(settings: ForegroundSettings, effectiveWaitMs: Int, waitedMs: Int): ApiException =
        ApiException(
            status = 409,
            code = ErrorCode.RUNTIME_NOT_VISIBLE,
            message = "The app runtime container is not visible.",
            hint = "Ask the user to unlock the phone and bring the running app (AI Playground) to the foreground, then retry. " +
                "Wait retryAfterMs between attempts (maxRetries is suggested, not enforced).",
            details = foregroundDetails(settings, effectiveWaitMs, waitedMs),
        )

    fun busy(hint: String = "Another runtime control or observation command is in progress. Retry after it finishes."): ApiException =
        ApiException(
            status = 409,
            code = ErrorCode.BUSY,
            message = "The runtime is busy with another command.",
            hint = hint,
        )

    fun entryMissing(appId: String, entry: String): ApiException = ApiException(
        status = 422,
        code = ErrorCode.ENTRY_MISSING,
        message = "The manifest entry '$entry' for app '$appId' does not exist.",
        hint = "Create the entry file or update app.json entry via the file API, then retry run/reload.",
        details = buildJsonObject {
            put("appId", appId)
            put("path", entry)
        },
    )

    fun runtimeTimeout(hint: String = "The WebView renderer did not respond in time. Try reload or stop/run."): ApiException =
        ApiException(
            status = 504,
            code = ErrorCode.RUNTIME_TIMEOUT,
            message = "The runtime renderer did not respond in time.",
            hint = hint,
        )

    fun evalFailed(message: String, stack: String?): ApiException = ApiException(
        status = 422,
        code = ErrorCode.EVAL_FAILED,
        message = "Evaluation failed: $message",
        hint = "Fix the JavaScript error in the app or in the evaluated code, then retry.",
        details = buildJsonObject {
            put("message", message)
            if (stack != null) put("stack", stack)
        },
    )

    fun evalTimeout(timeoutMs: Int): ApiException = ApiException(
        status = 504,
        code = ErrorCode.EVAL_TIMEOUT,
        message = "The evaluated code did not finish within $timeoutMs ms.",
        hint = "Inspect for infinite loops or slow async work; increase timeoutMs (up to 10000) if the code legitimately needs longer.",
    )

    fun captureFailed(hint: String = "The frame could not be captured or encoded. Retry after the page is visible."): ApiException =
        ApiException(
            status = 500,
            code = ErrorCode.CAPTURE_FAILED,
            message = "Failed to capture a screenshot of the app.",
            hint = hint,
        )
}
