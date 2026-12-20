package com.aiplayground.host.api

import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.core.ConnectionPromptBuilder
import com.aiplayground.host.core.MimeTypes
import com.aiplayground.host.runtime.RuntimeBridge
import com.aiplayground.host.runtime.RuntimeEvalResult
import com.aiplayground.host.runtime.RuntimeLogEvent
import com.aiplayground.host.runtime.RuntimeLogsResult
import com.aiplayground.host.runtime.RuntimeRunResult
import com.aiplayground.host.runtime.RuntimeSessionState
import com.aiplayground.host.runtime.RuntimeSnapshot
import com.aiplayground.host.runtime.UnavailableRuntimeBridge
import com.aiplayground.host.session.ConnectionEndpointProvider
import com.aiplayground.host.session.ConnectionSession
import com.aiplayground.host.session.DirectTicket
import com.aiplayground.host.settings.ForegroundSettings
import com.aiplayground.host.settings.ForegroundSettingsProvider
import com.aiplayground.host.settings.AgentScopeAccess
import com.aiplayground.host.settings.AgentScopeSettings
import com.aiplayground.host.settings.InMemoryAgentScopeAccess
import com.aiplayground.host.workspace.AppSummary
import com.aiplayground.host.workspace.ClearDataResult
import com.aiplayground.host.workspace.DeleteResult
import com.aiplayground.host.workspace.FileSearchResult
import com.aiplayground.host.workspace.FileListResponse
import com.aiplayground.host.workspace.FileMetadata
import com.aiplayground.host.workspace.PatchOutcome
import com.aiplayground.host.workspace.SnapshotInfo
import com.aiplayground.host.workspace.SnapshotListResponse
import com.aiplayground.host.workspace.TrashListResponse
import com.aiplayground.host.workspace.WorkspaceStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class ApiResponse(
    val status: Int = 200,
    val body: String? = null,
    val bytes: ByteArray? = null,
    val contentType: String = JSON_CONTENT_TYPE,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        const val MARKDOWN_CONTENT_TYPE = "text/markdown; charset=utf-8"
    }
}

/**
 * Phase 1 production HTTP API over Ktor CIO, implemented as a single explicit
 * dispatch table (method + path template + auth + allowed query parameters).
 * This keeps unknown routes/methods, unknown query fields, strict JSON parsing,
 * and the frozen Tool Spec catalog consistent and testable.
 *
 * Runtime observation routes (run/reload/stop/logs/screenshot/eval/perf) are
 * added once the WebView runtime exists (P1-16..21); they currently return the
 * dispatcher's 404 not_found until registered.
 */
class ApiServer(
    private val workspace: WorkspaceStore,
    private val connection: ConnectionSession,
    private val content: ContentProvider = DefaultContentProvider,
    private val settingsProvider: ForegroundSettingsProvider = ForegroundSettingsProvider { ForegroundSettings.DEFAULTS },
    private val handshakePromptProvider: () -> String? = { null },
    private val hostInfoProvider: HostInfoProvider,
    private val endpoints: ConnectionEndpointProvider,
    private val bindHost: String = "0.0.0.0",
    private val port: Int = ApiContract.DEFAULT_PORT,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onStateChanged: (() -> Unit)? = null,
    private val runtime: RuntimeBridge = UnavailableRuntimeBridge,
    private val agentScope: AgentScopeAccess = InMemoryAgentScopeAccess(),
) {
    private enum class RouteScope { NONE, VIEW, CREATE, MODIFY, DELETE, RUN }

    private data class Route(
        val method: String,
        val template: String,
        val regex: Regex,
        val paramNames: List<String>,
        val auth: Boolean,
        val allowedQuery: Set<String>,
        val scope: RouteScope,
        val handler: suspend (RequestContext) -> ApiResponse,
    )

    private class QueryParams(private val values: Map<String, String>) {
        fun optional(name: String): String? = values[name]

        fun required(name: String, hint: String? = null): String = values[name] ?: throw ApiErrors.badRequest(
            message = "Missing required query parameter '$name'.",
            parameter = name,
            reason = "missing",
            hint = hint ?: "Provide the '$name' query parameter (URL-encoded) and retry.",
        )

        fun bool(name: String, default: Boolean = false): Boolean {
            val value = values[name] ?: return default
            return when (value) {
                "true" -> true
                "false" -> false
                else -> throw ApiErrors.badRequest(
                    message = "Query parameter '$name' must be true or false.",
                    parameter = name,
                    reason = "invalid_value",
                )
            }
        }

        fun long(name: String, min: Long? = null, max: Long? = null): Long? {
            val value = values[name] ?: return null
            if (!longRegex.matches(value)) {
                throw ApiErrors.badRequest(
                    message = "Query parameter '$name' must be a non-negative decimal integer.",
                    parameter = name,
                    reason = "invalid_value",
                )
            }
            val parsed = value.toLongOrNull() ?: throw ApiErrors.badRequest(
                message = "Query parameter '$name' is out of range.",
                parameter = name,
                reason = "invalid_value",
            )
            if (min != null && parsed < min) {
                throw ApiErrors.badRequest(
                    message = "Query parameter '$name' must be at least $min.",
                    parameter = name,
                    reason = "invalid_value",
                )
            }
            if (max != null && parsed > max) {
                throw ApiErrors.badRequest(
                    message = "Query parameter '$name' must be at most $max.",
                    parameter = name,
                    reason = "invalid_value",
                )
            }
            return parsed
        }

        fun requiredLong(name: String, min: Long? = null, max: Long? = null): Long =
            long(name, min, max) ?: throw ApiErrors.badRequest(
                message = "Missing required query parameter '$name'.",
                parameter = name,
                reason = "missing",
            )
    }

    private class RequestContext(
        val call: ApplicationCall,
        val path: Map<String, String>,
        val query: QueryParams,
    )

    private var server: EmbeddedServer<*, *>? = null
    private val routes: List<Route> = buildRoutes()

    fun start(wait: Boolean = false) {
        if (server != null) return
        val engine = embeddedServer(CIO, host = bindHost, port = port) {
            installModule()
        }
        engine.start(wait = wait)
        server = engine
    }

    fun stop() {
        val engine = server
        server = null
        runCatching { engine?.stop(300, 1_500) }
    }

    internal fun registeredRouteTemplatesForTest(): Set<Pair<String, String>> =
        routes.map { it.method to it.template }.toSet()

    private fun Application.installModule() {
        routing {
            route("{...}") {
                handle {
                    dispatch(call)
                }
            }
        }
    }

    private fun buildRoutes(): List<Route> = listOf(
        route("GET", ApiPaths.HTTP_ROOT, auth = false) { ctx -> rootGuideResponse(ctx) },
        route("GET", ApiPaths.API_ROOT_GUIDE, auth = false) { ctx -> rootGuideResponse(ctx) },
        route("GET", ApiPaths.BOOTSTRAP, auth = false) { ctx ->
            ApiResponse(body = content.bootstrapMarkdown(), contentType = ApiResponse.MARKDOWN_CONTENT_TYPE)
        },
        route("GET", ApiPaths.FILE_GUIDE, auth = false) { ctx ->
            ApiResponse(body = content.fileGuideMarkdown(), contentType = ApiResponse.MARKDOWN_CONTENT_TYPE)
        },
        route("POST", ApiPaths.HANDSHAKE, auth = false) { ctx ->
            handleHandshake(ctx)
        },
        route("GET", ApiPaths.INFO) { ctx -> handleInfo(ctx) },
        route("GET", ApiPaths.MANUAL) { ctx -> jsonResponse(200, content.manualJson()) },
        route("GET", ApiPaths.MANUAL_TOPICS) { ctx ->
            jsonResponse(200, buildJsonObject { put("topics", content.topicsJson()) })
        },
        route("GET", ApiPaths.MANUAL_TOPIC) { ctx ->
            val topicId = ctx.path["topicId"] ?: throw ApiErrors.badRequest("Missing topicId.", parameter = "topicId")
            val markdown = content.topicMarkdown(topicId) ?: throw ApiException(
                status = 404,
                code = ErrorCode.TOPIC_NOT_FOUND,
                message = "No manual topic with id '$topicId'.",
                hint = "Call GET /api/v1/manual/topics to list valid topic ids.",
                details = buildJsonObject { put("topicId", topicId) },
            )
            ApiResponse(body = markdown, contentType = ApiResponse.MARKDOWN_CONTENT_TYPE)
        },
        route("GET", ApiPaths.AGENT_TOOLS) { ctx ->
            jsonResponse(200, content.toolSpecJson(settingsProvider.current()))
        },
        route("GET", ApiPaths.TEMPLATES) { ctx ->
            val templates = workspace.listTemplates().map { template ->
                buildJsonObject {
                    put("id", template.id)
                    put("name", template.name)
                    put("description", template.description)
                    put("entry", template.entry)
                    putJsonArray("permissions") { template.permissions.forEach { add(it) } }
                    template.category?.let { put("category", it) }
                    putJsonArray("tags") { template.tags.forEach { add(it) } }
                    put("kind", template.kind)
                    put("readOnly", template.readOnly)
                    put("userVisible", template.userVisible)
                }
            }
            jsonResponse(200, buildJsonObject { put("templates", JsonArray(templates)) })
        },
        route("GET", ApiPaths.APPS) { ctx ->
            val scope = agentScope.current()
            val apps = workspace.listApps()
                .filter { scope.canView(it.id) }
                .map { ApiJson.encodeToJsonElement(AppSummary.serializer(), it) }
            jsonResponse(200, JsonArray(apps))
        },
        route("POST", ApiPaths.APPS) { ctx ->
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("name", "template", "creationPrompt"),
                requiredKeys = setOf("name"),
            )
            val name = body.requiredString("name")
            val template = body.optionalString("template")
            val creationPrompt = body.optionalString("creationPrompt")
            val detail = workspace.createApp(name, template, creationPrompt)
            agentScope.update { current ->
                current.copy(
                    allowedAppIds = if (!current.viewAllApps) current.allowedAppIds + detail.appId else current.allowedAppIds,
                    exemptEditableAppIds = if (!current.allowModifyExistingApps) {
                        current.exemptEditableAppIds + detail.appId
                    } else {
                        current.exemptEditableAppIds
                    },
                )
            }
            jsonResponse(201, ApiJson.encodeToJsonElement(com.aiplayground.host.workspace.AppDetail.serializer(), detail))
        },
        route("GET", ApiPaths.APP_DETAIL) { ctx ->
            val appId = ctx.path["appId"] ?: throw ApiErrors.badRequest("Missing appId.", parameter = "appId")
            val detail = workspace.getApp(appId)
            jsonResponse(200, ApiJson.encodeToJsonElement(com.aiplayground.host.workspace.AppDetail.serializer(), detail))
        },
        route("DELETE", ApiPaths.APP_DETAIL) { ctx ->
            handleDeleteApp(ctx)
        },
        route("DELETE", ApiPaths.APP_DATA) { ctx ->
            handleClearAppData(ctx)
        },
        route("GET", ApiPaths.APP_SNAPSHOTS) { ctx ->
            handleListSnapshots(ctx)
        },
        route("POST", ApiPaths.APP_SNAPSHOTS) { ctx ->
            handleCreateSnapshot(ctx)
        },
        route("POST", ApiPaths.APP_SNAPSHOT_RESTORE) { ctx ->
            handleRestoreSnapshot(ctx)
        },
        route("GET", ApiPaths.TRASH) { ctx ->
            handleListTrash(ctx)
        },
        route("POST", ApiPaths.TRASH_RESTORE) { ctx ->
            handleRestoreTrash(ctx)
        },
        route(
            "GET", ApiPaths.APP_FILE_SEARCH,
            queries = setOf("query"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val query = ctx.query.required("query")
            val result = workspace.searchFiles(appId, query)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileSearchResult.serializer(), result))
        },
        route(
            "GET", ApiPaths.APP_FILES,
            queries = setOf("path", "recursive"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val path = ctx.query.optional("path") ?: ""
            val recursive = ctx.query.bool("recursive", default = false)
            val response = workspace.listFiles(appId, path, recursive)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileListResponse.serializer(), response))
        },
        route(
            "GET", ApiPaths.APP_FILE_STAT,
            queries = setOf("path"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val path = ctx.query.required("path")
            val metadata = workspace.statFile(appId, path)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route(
            "GET", ApiPaths.APP_FILE_CONTENT,
            queries = setOf("path", "offset", "limit"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val path = ctx.query.required("path")
            val offset = ctx.query.long("offset", min = 0)
            val limit = ctx.query.long("limit", min = 1)
            val outcome = workspace.readFile(appId, path, offset, limit)
            val sha = outcome.metadata.sha256 ?: ""
            ApiResponse(
                status = 200,
                bytes = outcome.bytes,
                contentType = MimeTypes.forPath(path),
                headers = mapOf(
                    "ETag" to "\"$sha\"",
                    "X-PG-Revision" to outcome.metadata.revision.toString(),
                ),
            )
        },
        route(
            "PUT", ApiPaths.APP_FILE_CONTENT,
            queries = setOf("path", "createParents", "expectedSha256", "expectedRevision"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val path = ctx.query.required("path")
            val createParents = ctx.query.bool("createParents", default = true)
            val expectedSha = ctx.query.optional("expectedSha256")
            val expectedRevision = ctx.query.long("expectedRevision", min = 0)
            validateQuerySha(expectedSha)
            val bytes = readBodyBytes(
                ctx.call,
                maxBytes = ApiContract.MAX_FILE_BYTES.toLong(),
                tooLarge = { fileBodyTooLarge() },
            )
            val metadata = workspace.writeFile(
                appId, path, bytes, createParents, expectedRevision, expectedSha,
            )
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route("POST", ApiPaths.APP_FILE_WRITE) { ctx ->
            val appId = ctx.requireAppId()
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("path", "contentBase64", "createParents", "expectedSha256", "expectedRevision"),
                requiredKeys = setOf("path", "contentBase64"),
                maxBytes = ApiContract.MAX_WRITE_JSON_BODY_BYTES.toLong(),
            )
            val path = body.requiredString("path")
            val contentBase64 = body.requiredString("contentBase64", allowEmpty = true)
            val createParents = body.optionalBoolean("createParents", default = true)
            val expectedRevision = body.optionalLong("expectedRevision", min = 0)
            val expectedSha = body.optionalString("expectedSha256")
            val metadata = workspace.writeFileBase64(
                appId, path, contentBase64, createParents, expectedRevision, expectedSha,
            )
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route("POST", ApiPaths.APP_FILE_PATCH) { ctx ->
            val appId = ctx.requireAppId()
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("path", "oldText", "newText", "replaceAll", "expectedSha256", "expectedRevision"),
                requiredKeys = setOf("path", "oldText", "newText"),
            )
            val path = body.requiredString("path")
            val oldText = body.requiredString("oldText", allowEmpty = true)
            val newText = body.requiredString("newText", allowEmpty = true)
            val replaceAll = body.optionalBoolean("replaceAll", default = false)
            val expectedRevision = body.optionalLong("expectedRevision", min = 0)
            val expectedSha = body.optionalString("expectedSha256")
            val outcome = workspace.patchFile(
                appId, path, oldText, newText, replaceAll, expectedRevision, expectedSha,
            )
            jsonResponse(200, patchResponseJson(outcome))
        },
        route("POST", ApiPaths.APP_FILE_MKDIR) { ctx ->
            val appId = ctx.requireAppId()
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("path", "expectedRevision"),
                requiredKeys = setOf("path"),
            )
            val path = body.requiredString("path")
            val expectedRevision = body.optionalLong("expectedRevision", min = 0)
            val metadata = workspace.makeDirectory(appId, path, expectedRevision)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route("POST", ApiPaths.APP_FILE_MOVE) { ctx ->
            val appId = ctx.requireAppId()
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("from", "to", "overwrite", "expectedSha256", "expectedRevision"),
                requiredKeys = setOf("from", "to"),
            )
            val from = body.requiredString("from")
            val to = body.requiredString("to")
            val overwrite = body.optionalBoolean("overwrite", default = false)
            val expectedRevision = body.optionalLong("expectedRevision", min = 0)
            val expectedSha = body.optionalString("expectedSha256")
            val metadata = workspace.moveFile(appId, from, to, overwrite, expectedRevision, expectedSha)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route("POST", ApiPaths.APP_FILE_COPY) { ctx ->
            val appId = ctx.requireAppId()
            val body = readJsonObject(
                ctx.call,
                allowedKeys = setOf("from", "to", "recursive", "overwrite", "expectedSha256", "expectedRevision"),
                requiredKeys = setOf("from", "to"),
            )
            val from = body.requiredString("from")
            val to = body.requiredString("to")
            val recursive = body.optionalBoolean("recursive", default = false)
            val overwrite = body.optionalBoolean("overwrite", default = false)
            val expectedRevision = body.optionalLong("expectedRevision", min = 0)
            val expectedSha = body.optionalString("expectedSha256")
            val metadata = workspace.copyFile(appId, from, to, recursive, overwrite, expectedRevision, expectedSha)
            jsonResponse(200, ApiJson.encodeToJsonElement(FileMetadata.serializer(), metadata))
        },
        route(
            "DELETE", ApiPaths.APP_FILES,
            queries = setOf("path", "recursive", "expectedSha256", "expectedRevision"),
        ) { ctx ->
            val appId = ctx.requireAppId()
            val path = ctx.query.required("path")
            val recursive = ctx.query.bool("recursive", default = false)
            val expectedRevision = ctx.query.long("expectedRevision", min = 0)
            val expectedSha = ctx.query.optional("expectedSha256")
            validateQuerySha(expectedSha)
            val result = workspace.deleteFile(appId, path, recursive, expectedRevision, expectedSha)
            jsonResponse(200, ApiJson.encodeToJsonElement(DeleteResult.serializer(), result))
        },
        route("POST", ApiPaths.APP_RUN, queries = setOf("waitForForegroundMs")) { ctx ->
            handleRuntimeRun(ctx)
        },
        route("POST", ApiPaths.APP_RELOAD, queries = setOf("waitForForegroundMs")) { ctx ->
            handleRuntimeReload(ctx)
        },
        route("POST", ApiPaths.APP_STOP) { ctx -> handleRuntimeStop(ctx) },
        route("GET", ApiPaths.APP_LOGS, queries = setOf("sessionId", "after", "limit")) { ctx ->
            handleRuntimeLogs(ctx)
        },
        route(
            "GET", ApiPaths.APP_SCREENSHOT,
            queries = setOf("format", "quality", "maxSide", "waitForForegroundMs"),
        ) { ctx -> handleRuntimeScreenshot(ctx) },
        route("POST", ApiPaths.APP_EVAL, queries = setOf("waitForForegroundMs")) { ctx ->
            handleRuntimeEval(ctx)
        },
        route("GET", ApiPaths.APP_PERF, queries = setOf("seconds", "waitForForegroundMs")) { ctx ->
            handleRuntimePerf(ctx)
        },
    )

    private fun route(
        method: String,
        template: String,
        auth: Boolean = true,
        queries: Set<String> = emptySet(),
        handler: suspend (RequestContext) -> ApiResponse,
    ): Route {
        val segments = template.removePrefix("/").split('/')
        val names = mutableListOf<String>()
        val regex = buildString {
            append("^/")
            segments.forEachIndexed { index, segment ->
                if (index > 0) append('/')
                if (segment.startsWith("{") && segment.endsWith("}")) {
                    names += segment.substring(1, segment.length - 1)
                    append("([^/]+)")
                } else {
                    append(Regex.escape(segment))
                }
            }
            append('$')
        }
        return Route(
            method = method.uppercase(),
            template = template,
            regex = Regex(regex),
            paramNames = names,
            auth = auth,
            allowedQuery = queries,
            scope = scopeFor(method.uppercase(), template),
            handler = handler,
        )
    }

    private fun scopeFor(method: String, template: String): RouteScope = when (template) {
        ApiPaths.APPS -> if (method == "POST") RouteScope.CREATE else RouteScope.NONE
        ApiPaths.APP_DETAIL -> if (method == "DELETE") RouteScope.DELETE else RouteScope.VIEW
        ApiPaths.APP_DATA -> RouteScope.MODIFY
        ApiPaths.APP_SNAPSHOTS -> if (method == "POST") RouteScope.MODIFY else RouteScope.VIEW
        ApiPaths.APP_SNAPSHOT_RESTORE -> RouteScope.MODIFY
        ApiPaths.APP_FILES -> if (method == "DELETE") RouteScope.MODIFY else RouteScope.VIEW
        ApiPaths.APP_FILE_STAT, ApiPaths.APP_FILE_SEARCH, ApiPaths.APP_LOGS -> RouteScope.VIEW
        ApiPaths.APP_FILE_CONTENT -> if (method == "PUT") RouteScope.MODIFY else RouteScope.VIEW
        ApiPaths.APP_FILE_WRITE, ApiPaths.APP_FILE_PATCH, ApiPaths.APP_FILE_MKDIR,
        ApiPaths.APP_FILE_MOVE, ApiPaths.APP_FILE_COPY -> RouteScope.MODIFY
        ApiPaths.APP_RUN, ApiPaths.APP_RELOAD, ApiPaths.APP_STOP,
        ApiPaths.APP_SCREENSHOT, ApiPaths.APP_EVAL, ApiPaths.APP_PERF -> RouteScope.RUN
        else -> RouteScope.NONE
    }

    private suspend fun dispatch(call: ApplicationCall) {
        try {
            val uri = call.request.uri
            val rawPath = uri.substringBefore('?')
            val rawQuery = uri.substringAfter('?', "")
            val method = call.request.httpMethod.value.uppercase()
            val pathMatches = routes.filter { it.regex.matches(rawPath) }
            if (pathMatches.isEmpty()) throw ApiErrors.notFound()
            if (pathMatches.any { it.auth }) requireAuthorized(call)
            val route = pathMatches.firstOrNull { it.method == method }
                ?: throw ApiErrors.methodNotAllowed(pathMatches.map { it.method }.distinct().sorted().joinToString(", "))
            val match = route.regex.matchEntire(rawPath)
                ?: throw ApiErrors.notFound()
            val pathParams = route.paramNames.mapIndexed { index, name ->
                val raw = match.groupValues[index + 1]
                val decoded = try {
                    decodeComponent(raw)
                } catch (_: IllegalArgumentException) {
                    throw ApiErrors.badRequest(
                        message = "Invalid percent-encoding in path parameter '$name'.",
                        field = name,
                        reason = "invalid_encoding",
                    )
                }
                name to decoded
            }.toMap()
            enforceAgentScope(route.scope, pathParams["appId"])
            val query = parseQuery(rawQuery, route.allowedQuery)
            val response = route.handler(RequestContext(call, pathParams, query))
            writeResponse(call, response)
        } catch (error: ApiException) {
            writeError(call, error)
        } catch (_: Throwable) {
            writeError(call, ApiErrors.internalError())
        }
    }

    private fun requireAuthorized(call: ApplicationCall) {
        val header = call.request.headers[HttpHeaders.Authorization]
        val token = header?.let { raw ->
            val parts = raw.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[0].equals("Bearer", ignoreCase = true)) parts[1].trim() else null
        }
        if (token.isNullOrEmpty() || !connection.authorize(token, clock())) {
            throw ApiErrors.unauthorized()
        }
    }

    private fun rootGuideResponse(ctx: RequestContext): ApiResponse {
        val headers = ctx.call.request.headers
        val hostPattern = Regex("^[A-Za-z0-9.\\-:\\[\\]]+$")
        val rawHost = (headers["X-Forwarded-Host"]?.substringBefore(',')?.trim()
            ?: headers[HttpHeaders.Host]?.trim()).orEmpty()
        val host = rawHost.takeIf { it.matches(hostPattern) }
            ?: "${if (bindHost == "0.0.0.0" || bindHost == "::") "127.0.0.1" else bindHost}:$port"
        val forwardedProto = headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()?.lowercase()
        val scheme = when {
            forwardedProto == "https" || forwardedProto == "http" -> forwardedProto
            isLocalOrPrivateHost(host) -> "http"
            else -> "https"
        }
        val forwardedPrefix = headers["X-Forwarded-Prefix"]?.substringBefore(',')?.trim().orEmpty()
            .takeIf { it.matches(Regex("^(/[A-Za-z0-9._~-]+)+$")) }
            .orEmpty()
        // Only the relay adds this header (overwriting any inbound value) so
        // the root guide's absolute URLs retain a fixed platform gateway query.
        val gatewayQuery = headers["X-PG-Gateway-Query"]?.substringBefore(',')?.trim().orEmpty()
            .takeIf { it.matches(Regex("^[A-Za-z0-9._~!$&'()*+,;=:@/?%-]{1,1024}$")) }
        return ApiResponse(
            body = ConnectionPromptBuilder.rootGuide("$scheme://$host$forwardedPrefix", gatewayQuery),
            contentType = ApiResponse.MARKDOWN_CONTENT_TYPE,
        )
    }

    private fun isLocalOrPrivateHost(hostWithPort: String): Boolean {
        val host = if (hostWithPort.startsWith("[")) {
            hostWithPort.substringAfter("[").substringBefore("]")
        } else {
            hostWithPort.substringBefore(":")
        }.lowercase()
        if (host == "localhost" || host == "::1") return true
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 169 && parts[1] == 254) ||
            parts[0] == 127
    }

    private fun enforceAgentScope(required: RouteScope, appId: String?) {
        if (required == RouteScope.NONE) return
        val scope = agentScope.current()
        if (required == RouteScope.CREATE) {
            if (!scope.allowCreateApps) throw ApiErrors.agentScopeDenied("create_apps")
            return
        }
        val id = appId ?: return
        if (id in ApiContract.TEMPLATE_IDS) throw ApiErrors.templateReadOnly(id)
        if (!scope.canView(id) || !workspace.appExists(id)) throw ApiErrors.appNotFound(id)
        when (required) {
            RouteScope.MODIFY, RouteScope.DELETE -> if (!scope.canModify(id)) {
                throw ApiErrors.agentScopeDenied("modify_or_delete_apps", id)
            }
            RouteScope.RUN -> if (!scope.allowRunApps) throw ApiErrors.agentScopeDenied("run_apps", id)
            else -> Unit
        }
    }

    private fun parseQuery(rawQuery: String, allowed: Set<String>): QueryParams {
        val values = mutableMapOf<String, String>()
        if (rawQuery.isNotEmpty()) {
            for (part in rawQuery.split('&')) {
                if (part.isEmpty()) {
                    throw ApiErrors.badRequest(
                        message = "Empty query parameter component.",
                        parameter = "query",
                        reason = "empty_component",
                    )
                }
                val rawName = part.substringBefore('=')
                val rawValue = if (part.contains('=')) part.substringAfter('=') else ""
                if (rawName.isEmpty()) {
                    throw ApiErrors.badRequest(
                        message = "Query parameter name must not be empty.",
                        parameter = "query",
                        reason = "empty_name",
                    )
                }
                val name = try {
                    decodeComponent(rawName)
                } catch (_: IllegalArgumentException) {
                    throw ApiErrors.badRequest(
                        message = "Invalid percent-encoding in query parameter name.",
                        parameter = "query",
                        reason = "invalid_encoding",
                    )
                }
                if (name !in allowed) {
                    throw ApiErrors.badRequest(
                        message = "Unknown query parameter '$name'.",
                        parameter = name,
                        reason = "unknown_parameter",
                        hint = "Remove '$name' or check the API contract/Tool Spec for supported parameters.",
                    )
                }
                if (values.containsKey(name)) {
                    throw ApiErrors.badRequest(
                        message = "Query parameter '$name' must not be repeated.",
                        parameter = name,
                        reason = "duplicate",
                    )
                }
                val value = try {
                    decodeComponent(rawValue)
                } catch (_: IllegalArgumentException) {
                    throw ApiErrors.badRequest(
                        message = "Invalid percent-encoding in query parameter '$name'.",
                        parameter = name,
                        reason = "invalid_encoding",
                    )
                }
                values[name] = value
            }
        }
        return QueryParams(values)
    }

    private fun decodeComponent(raw: String): String {
        // Preserve literal '+' (RFC 3986 query semantics); only %XX is decoded.
        return URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
    }

    // ------------------------------------------------------------ handlers

    private suspend fun handleHandshake(ctx: RequestContext): ApiResponse {
        val body = readJsonObject(
            ctx.call,
            allowedKeys = setOf("protocolVersion", "code", "client"),
            requiredKeys = setOf("protocolVersion", "code", "client"),
        )
        val protocolRaw = body.requiredLong("protocolVersion")
        val code = body.requiredString("code", allowEmpty = true)
        val clientElement = body["client"] ?: throw ApiErrors.badRequest(
            message = "client is required.", field = "client", reason = "missing",
        )
        val client = clientElement as? JsonObject ?: throw ApiErrors.badRequest(
            message = "client must be an object.", field = "client", reason = "invalid_type",
        )
        rejectUnknownFields(client, setOf("name", "platform", "appVersion"))
        val clientName = client.requiredString("name", fieldPath = "client.name", allowEmpty = true)
        val platform = client.optionalString("platform", fieldPath = "client.platform")
        val appVersion = client.optionalString("appVersion", fieldPath = "client.appVersion")
        val protocolVersion = if (protocolRaw == 1L) 1 else 2
        val outcome = connection.handshake(
            protocolVersion = protocolVersion,
            code = code,
            clientName = clientName,
            platform = platform,
            appVersion = appVersion,
            nowMs = clock(),
        )
        val nowMs = clock()
        val phoneName = endpoints.phoneName()
        val handshakePrompt = handshakePromptProvider()?.takeIf { it.isNotBlank() }
        val ticket = DirectTicket.build(
            phoneId = endpoints.phoneId,
            name = phoneName,
            lanUrls = endpoints.lanBaseUrls(),
            directUrls = endpoints.directBaseUrls(),
            issuedAtMs = nowMs,
        )
        val response = buildJsonObject {
            put("protocolVersion", 1)
            put("phoneId", endpoints.phoneId)
            put("token", outcome.token)
            put("clientId", outcome.clientId)
            put("clientName", outcome.clientName)
            putJsonObject("server") {
                put("name", phoneName)
                put("apiVersion", ApiContract.API_VERSION)
                put("sdkVersion", ApiContract.SDK_VERSION)
                put("manualVersion", content.version)
                put("toolSpecVersion", ApiContract.TOOL_SPEC_VERSION)
            }
            if (ticket == null) put("connectionTicket", JsonNull) else put("connectionTicket", ticket)
            if (handshakePrompt != null) put("handshakePrompt", handshakePrompt)
            put("manual", content.manualJson())
            put("toolSpecUrl", ApiPaths.AGENT_TOOLS)
            put("fileGuideUrl", ApiPaths.FILE_GUIDE)
        }
        runCatching { onStateChanged?.invoke() }
        return jsonResponse(200, response)
    }

    private fun handleInfo(ctx: RequestContext): ApiResponse {
        val settings = settingsProvider.current()
        val scope = agentScope.current()
        val info = buildJsonObject {
            put("apiVersion", ApiContract.API_VERSION)
            put("sdkVersion", ApiContract.SDK_VERSION)
            put("manualVersion", content.version)
            put("toolSpecVersion", ApiContract.TOOL_SPEC_VERSION)
            put("device", hostInfoProvider.device())
            put("features", hostInfoProvider.features())
            put("gpu", hostInfoProvider.gpu())
            put("display", hostInfoProvider.display())
            put("runtime", runtimeInfoJson(runtime.snapshot()))
            putJsonObject("limits") {
                put("maxJsonBodyBytes", ApiContract.MAX_JSON_BODY_BYTES)
                put("maxFileBytes", ApiContract.MAX_FILE_BYTES)
                put("maxAppBytes", ApiContract.MAX_APP_BYTES)
                put("maxWorkspaceBytes", ApiContract.MAX_WORKSPACE_BYTES)
            }
            putJsonObject("interaction") {
                put("foregroundWaitMs", settings.foregroundWaitMs)
                put("foregroundRetryAfterMs", settings.foregroundRetryAfterMs)
                put("foregroundMaxRetries", settings.foregroundMaxRetries)
                put("foregroundNotify", settings.foregroundNotify)
                putJsonObject("agentScope") {
                    put("viewAllApps", scope.viewAllApps)
                    put("allowCreateApps", scope.allowCreateApps)
                    put("allowModifyExistingApps", scope.allowModifyExistingApps)
                    put("allowRunApps", scope.allowRunApps)
                }
            }
        }
        return jsonResponse(200, info)
    }

    private suspend fun handleDeleteApp(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val active = runtime.snapshot().appId
        if (active == appId) runCatching { runtime.stop(appId) }
        runCatching { runtime.clearAppData(appId) }
        val trashed = workspace.trashApps(listOf(appId))
        if (trashed.isEmpty()) throw ApiErrors.appNotFound(appId)
        agentScope.update { current ->
            current.copy(
                allowedAppIds = current.allowedAppIds - appId,
                exemptEditableAppIds = current.exemptEditableAppIds - appId,
            )
        }
        return jsonResponse(200, buildJsonObject {
            put("deleted", true)
            put("appId", appId)
            put("trashId", trashed.first().trashId)
        })
    }

    private suspend fun handleClearAppData(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val active = runtime.snapshot().appId
        if (active == appId) runCatching { runtime.stop(appId) }
        runCatching { runtime.clearAppData(appId) }
        return jsonResponse(
            200,
            ApiJson.encodeToJsonElement(ClearDataResult.serializer(), ClearDataResult(cleared = true, appId = appId)),
        )
    }

    private fun handleListSnapshots(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val response = workspace.listSnapshots(appId)
        return jsonResponse(200, ApiJson.encodeToJsonElement(SnapshotListResponse.serializer(), response))
    }

    private suspend fun handleCreateSnapshot(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val body = readJsonObject(
            ctx.call,
            allowedKeys = setOf("label"),
            allowEmpty = true,
        )
        val label = body.optionalString("label")
        val snapshot = workspace.createSnapshot(appId, label)
        return jsonResponse(201, ApiJson.encodeToJsonElement(SnapshotInfo.serializer(), snapshot))
    }

    private fun handleRestoreSnapshot(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val snapshotId = ctx.path["snapshotId"]
            ?: throw ApiErrors.badRequest("Missing snapshotId.", parameter = "snapshotId")
        val active = runtime.snapshot().appId
        if (active == appId) runCatching { runtime.stop(appId) }
        val detail = workspace.restoreSnapshot(appId, snapshotId)
        return jsonResponse(200, ApiJson.encodeToJsonElement(com.aiplayground.host.workspace.AppDetail.serializer(), detail))
    }

    private fun handleListTrash(ctx: RequestContext): ApiResponse {
        val scope = agentScope.current()
        val filtered = workspace.listTrash().trash.filter { scope.canView(it.appId) }
        return jsonResponse(
            200,
            ApiJson.encodeToJsonElement(TrashListResponse.serializer(), TrashListResponse(trash = filtered)),
        )
    }

    private fun handleRestoreTrash(ctx: RequestContext): ApiResponse {
        val trashId = ctx.path["trashId"]
            ?: throw ApiErrors.badRequest("Missing trashId.", parameter = "trashId")
        val entry = workspace.listTrash().trash.firstOrNull { it.trashId == trashId }
            ?: throw ApiErrors.trashNotFound(trashId)
        val scope = agentScope.current()
        if (!scope.canView(entry.appId)) throw ApiErrors.appNotFound(entry.appId)
        if (!scope.canModify(entry.appId)) throw ApiErrors.agentScopeDenied("modify_or_delete_apps", entry.appId)
        val detail = workspace.restoreTrash(trashId)
        return jsonResponse(200, ApiJson.encodeToJsonElement(com.aiplayground.host.workspace.AppDetail.serializer(), detail))
    }

    // ------------------------------------------------------------ runtime handlers

    private suspend fun handleRuntimeRun(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        val detail = workspace.getApp(appId)
        val manifest = detail.manifest
        ensureEntryExists(appId, manifest.entry)
        val settings = settingsProvider.current()
        val requested = ctx.query.long("waitForForegroundMs", min = 0, max = 30_000)?.toInt()
        val effective = settings.effectiveWaitMs(requested)
        val waited = waitForCondition(effective, settings, appId) { runtime.hostForeground() }
        if (!runtime.hostForeground()) throw ApiErrors.hostNotForeground(settings, effective, waited)
        val result = runtime.run(appId, manifest, manifest.entry)
        return jsonResponse(200, runResultJson(result))
    }

    private suspend fun handleRuntimeReload(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        val settings = settingsProvider.current()
        val requested = ctx.query.long("waitForForegroundMs", min = 0, max = 30_000)?.toInt()
        val effective = settings.effectiveWaitMs(requested)
        val initial = runtime.snapshot()
        if (initial.appId != appId || initial.sessionId == null) throw ApiErrors.appNotActive(appId)
        val waited = waitForCondition(effective, settings, appId) {
            val snapshot = runtime.snapshot()
            snapshot.appId == appId && snapshot.visible
        }
        val afterWait = runtime.snapshot()
        if (afterWait.appId != appId || afterWait.sessionId == null) throw ApiErrors.appNotActive(appId)
        if (!afterWait.visible) throw ApiErrors.runtimeNotVisible(settings, effective, waited)
        val detail = workspace.getApp(appId)
        ensureEntryExists(appId, detail.manifest.entry)
        val result = runtime.reload(appId, detail.manifest, detail.manifest.entry)
        return jsonResponse(200, runResultJson(result))
    }

    private fun handleRuntimeStop(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        runtime.stop(appId)
        return jsonResponse(200, buildJsonObject { put("state", "idle") })
    }

    private fun handleRuntimeLogs(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        val sessionId = ctx.query.optional("sessionId")
        val after = ctx.query.long("after", min = 0) ?: 0L
        val limit = (ctx.query.long("limit", min = 1, max = 500) ?: 200L).toInt()
        val result: RuntimeLogsResult = runtime.logs(appId, sessionId, after, limit)
        return jsonResponse(200, logsResultJson(result))
    }

    private suspend fun handleRuntimeScreenshot(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        val format = ctx.query.optional("format") ?: "jpeg"
        if (format != "jpeg" && format != "png") {
            throw ApiErrors.badRequest(
                message = "Query parameter 'format' must be 'jpeg' or 'png'.",
                parameter = "format",
                reason = "invalid_value",
            )
        }
        val quality = (ctx.query.long("quality", min = 60, max = 95) ?: 80L).toInt()
        val maxSide = (ctx.query.long("maxSide", min = 320, max = 4096) ?: 1280L).toInt()
        val settings = settingsProvider.current()
        val requested = ctx.query.long("waitForForegroundMs", min = 0, max = 30_000)?.toInt()
        val effective = settings.effectiveWaitMs(requested)
        requireLoadedForObservation(appId)
        val waited = waitForCondition(effective, settings, appId) {
            val snapshot = runtime.snapshot()
            snapshot.appId == appId && snapshot.visible
        }
        requireLoadedForObservation(appId)
        val afterWait = runtime.snapshot()
        if (!afterWait.visible) throw ApiErrors.runtimeNotVisible(settings, effective, waited)
        val shot = runtime.screenshot(appId, format, quality, maxSide)
        val contentType = if (format == "png") "image/png" else "image/jpeg"
        return ApiResponse(
            status = 200,
            bytes = shot.bytes,
            contentType = contentType,
            headers = mapOf(
                "X-PG-Capture-Width" to shot.width.toString(),
                "X-PG-Capture-Height" to shot.height.toString(),
                "X-PG-Css-Viewport" to shot.cssViewport,
                "X-PG-Scale" to String.format(Locale.US, "%.4f", shot.scale),
                "X-PG-Session-Id" to shot.sessionId,
                "X-PG-Captured-At" to isoTimestamp(shot.capturedAtMs),
            ),
        )
    }

    private suspend fun handleRuntimeEval(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        val body = readJsonObject(
            ctx.call,
            allowedKeys = setOf("code", "timeoutMs"),
            requiredKeys = setOf("code"),
        )
        val code = body.requiredString("code")
        val timeoutMs = (body.optionalLong("timeoutMs", min = 200, max = 10_000) ?: 2000L).toInt()
        val settings = settingsProvider.current()
        val requested = ctx.query.long("waitForForegroundMs", min = 0, max = 30_000)?.toInt()
        val effective = settings.effectiveWaitMs(requested)
        requireLoadedForObservation(appId)
        val waited = waitForCondition(effective, settings, appId) {
            val snapshot = runtime.snapshot()
            snapshot.appId == appId && snapshot.visible
        }
        requireLoadedForObservation(appId)
        val afterWait = runtime.snapshot()
        if (!afterWait.visible) throw ApiErrors.runtimeNotVisible(settings, effective, waited)
        val result = runtime.eval(appId, code, timeoutMs)
        return jsonResponse(200, evalResultJson(result))
    }

    private suspend fun handleRuntimePerf(ctx: RequestContext): ApiResponse {
        val appId = ctx.requireAppId()
        requireAppExists(appId)
        val seconds = (ctx.query.long("seconds", min = 1, max = 5) ?: 2L).toInt()
        val settings = settingsProvider.current()
        val requested = ctx.query.long("waitForForegroundMs", min = 0, max = 30_000)?.toInt()
        val effective = settings.effectiveWaitMs(requested)
        requireLoadedForObservation(appId)
        val waited = waitForCondition(effective, settings, appId) {
            val snapshot = runtime.snapshot()
            snapshot.appId == appId && snapshot.visible
        }
        requireLoadedForObservation(appId)
        val afterWait = runtime.snapshot()
        if (!afterWait.visible) throw ApiErrors.runtimeNotVisible(settings, effective, waited)
        val perf = runtime.perf(appId, seconds)
        return jsonResponse(200, buildJsonObject {
            put("sessionId", perf.sessionId)
            put("seconds", perf.seconds)
            put("frames", perf.frames)
            put("fps", perf.fps)
            putJsonObject("frameMs") {
                put("avg", perf.frameAvgMs)
                put("p50", perf.frameP50Ms)
                put("p95", perf.frameP95Ms)
                put("max", perf.frameMaxMs)
            }
            put("longFrames", perf.longFrames)
            put("longFrameThresholdMs", perf.longFrameThresholdMs)
        })
    }

    private fun requireAppExists(appId: String) {
        if (!workspace.appExists(appId)) throw ApiErrors.appNotFound(appId)
    }

    private fun ensureEntryExists(appId: String, entry: String) {
        val metadata = runCatching { workspace.statFile(appId, entry) }.getOrNull()
        if (metadata == null || metadata.type != "file") throw ApiErrors.entryMissing(appId, entry)
    }

    /**
     * Ownership/load precedence before waiting for foreground (contract 7.4.3/7.4.4).
     * Returns the snapshot when the app has a loaded active session; throws otherwise.
     */
    private fun requireLoadedForObservation(appId: String): RuntimeSnapshot {
        val snapshot = runtime.snapshot()
        if (snapshot.appId != appId || snapshot.sessionId == null) throw ApiErrors.appNotActive(appId)
        if (snapshot.state != RuntimeSessionState.LOADED) {
            throw ApiErrors.notLoaded(appId, snapshot.sessionId, snapshot.state.wire)
        }
        return snapshot
    }

    private suspend fun waitForCondition(
        effectiveWaitMs: Int,
        settings: ForegroundSettings,
        appId: String?,
        condition: () -> Boolean,
    ): Int {
        if (condition()) return 0
        if (effectiveWaitMs <= 0) return 0
        if (settings.foregroundNotify) {
            runCatching { runtime.notifyForegroundNeeded(appId) }
        }
        val startedNs = System.nanoTime()
        while (!condition()) {
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            if (elapsedMs >= effectiveWaitMs) break
            delay(minOf(25L, effectiveWaitMs - elapsedMs))
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return elapsedMs.coerceIn(0L, effectiveWaitMs.toLong()).toInt()
    }

    private fun runtimeInfoJson(snapshot: RuntimeSnapshot): JsonObject = buildJsonObject {
        put("state", snapshot.state.wire)
        put("appId", snapshot.appId ?: "")
        put("sessionId", snapshot.sessionId ?: "")
        put("visible", snapshot.visible)
        put("orientation", snapshot.orientation)
        putJsonArray("viewportCssPx") {
            add(snapshot.viewportCssPx.first)
            add(snapshot.viewportCssPx.second)
        }
        put("dpr", snapshot.dpr)
        putJsonObject("safeAreaCssPx") {
            put("top", snapshot.safeAreaCssPx.top)
            put("right", snapshot.safeAreaCssPx.right)
            put("bottom", snapshot.safeAreaCssPx.bottom)
            put("left", snapshot.safeAreaCssPx.left)
        }
        put("colorScheme", snapshot.colorScheme)
        put("fontScale", snapshot.fontScale)
        if (snapshot.pendingPermission == null) put("pendingPermission", JsonNull)
        else put("pendingPermission", snapshot.pendingPermission)
    }

    private fun runResultJson(result: RuntimeRunResult): JsonObject {
        val snapshot = runtime.snapshot()
        return buildJsonObject {
            put("appId", result.appId)
            put("sessionId", result.sessionId)
            put("state", result.state.wire)
            if (result.error == null) {
                put("error", JsonNull)
            } else {
                putJsonObject("error") {
                    put("code", result.error.code)
                    put("message", result.error.message)
                }
            }
            putJsonObject("timing") { put("elapsedMs", result.elapsedMs) }
            putJsonObject("runtime") {
                put("visible", snapshot.visible)
                if (snapshot.pendingPermission == null) put("pendingPermission", JsonNull)
                else put("pendingPermission", snapshot.pendingPermission)
            }
        }
    }

    private fun logsResultJson(result: RuntimeLogsResult): JsonObject = buildJsonObject {
        if (result.sessionId == null) put("sessionId", JsonNull) else put("sessionId", result.sessionId)
        put("active", result.active)
        put("reset", result.reset)
        putJsonArray("events") {
            result.events.forEach { event ->
                add(ApiJson.encodeToJsonElement(RuntimeLogEvent.serializer(), event))
            }
        }
        put("nextCursor", result.nextCursor)
        put("truncated", result.truncated)
    }

    private fun evalResultJson(result: RuntimeEvalResult): JsonObject = buildJsonObject {
        put("result", result.result)
        put("elapsedMs", result.elapsedMs)
        put("truncated", result.truncated)
        if (result.unserializable) put("unserializable", true)
        if (result.undefined) {
            put("undefined", true)
            put("note", "The expression returned undefined; result is null.")
        }
    }

    private fun isoTimestamp(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).truncatedTo(ChronoUnit.SECONDS).toString()

    // ------------------------------------------------------------ JSON/body helpers

    private suspend fun readJsonObject(
        call: ApplicationCall,
        allowedKeys: Set<String>,
        requiredKeys: Set<String> = emptySet(),
        maxBytes: Long = ApiContract.MAX_JSON_BODY_BYTES.toLong(),
        allowEmpty: Boolean = false,
    ): JsonObject {
        val bytes = readBodyBytes(call, maxBytes) { jsonBodyTooLarge(maxBytes) }
        if (allowEmpty && bytes.isEmpty()) return JsonObject(emptyMap())
        val text = decodeUtf8Strict(bytes) ?: throw ApiErrors.badRequest(
            message = "Request body must be valid UTF-8 JSON.",
            reason = "invalid_utf8",
        )
        val element = try {
            ApiJson.parseToJsonElement(text)
        } catch (_: Exception) {
            throw ApiErrors.badRequest(
                message = "Request body must be valid JSON.",
                reason = "invalid_json",
                hint = "Send a single JSON object matching the endpoint schema; read GET /api/v1/agent-tools.",
            )
        }
        val obj = element as? JsonObject ?: throw ApiErrors.badRequest(
            message = "Request body must be a JSON object.",
            reason = "not_object",
        )
        rejectUnknownFields(obj, allowedKeys)
        for (field in requiredKeys) {
            if (!obj.containsKey(field)) {
                throw ApiErrors.badRequest(
                    message = "Field '$field' is required.",
                    field = field,
                    reason = "missing",
                )
            }
        }
        return obj
    }

    private fun rejectUnknownFields(obj: JsonObject, allowed: Set<String>) {
        val unknown = obj.keys.firstOrNull { it !in allowed }
        if (unknown != null) {
            throw ApiErrors.badRequest(
                message = "Unknown field '$unknown'.",
                field = unknown,
                reason = "unknown_field",
                hint = "Remove the field or check docs/API_CONTRACT.md / GET /api/v1/agent-tools.",
            )
        }
    }

    private fun JsonObject.requiredString(
        field: String,
        fieldPath: String = field,
        allowEmpty: Boolean = false,
    ): String {
        val value = this[field] ?: throw ApiErrors.badRequest(
            message = "Field '$fieldPath' is required.", field = fieldPath, reason = "missing",
        )
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw ApiErrors.badRequest(
                message = "Field '$fieldPath' must be a string.", field = fieldPath, reason = "invalid_type",
            )
        }
        if (!allowEmpty && primitive.content.isEmpty()) {
            throw ApiErrors.badRequest(
                message = "Field '$fieldPath' must not be empty.", field = fieldPath, reason = "empty",
            )
        }
        return primitive.content
    }

    private fun JsonObject.optionalString(field: String, fieldPath: String = field): String? {
        if (!containsKey(field)) return null
        val value = this[field]
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw ApiErrors.badRequest(
                message = "Field '$fieldPath' must be a string.", field = fieldPath, reason = "invalid_type",
            )
        }
        return primitive.content
    }

    private fun JsonObject.optionalBoolean(field: String, default: Boolean = false): Boolean {
        if (!containsKey(field)) return default
        val value = this[field]
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw ApiErrors.badRequest(
                message = "Field '$field' must be a boolean.", field = field, reason = "invalid_type",
            )
        }
        return primitive.booleanOrNull ?: throw ApiErrors.badRequest(
            message = "Field '$field' must be a boolean.", field = field, reason = "invalid_type",
        )
    }

    private fun JsonObject.requiredLong(field: String, min: Long? = null, max: Long? = null): Long {
        val value = this[field] ?: throw ApiErrors.badRequest(
            message = "Field '$field' is required.", field = field, reason = "missing",
        )
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw ApiErrors.badRequest(
                message = "Field '$field' must be an integer.", field = field, reason = "invalid_type",
            )
        }
        val parsed = primitive.longOrNull ?: throw ApiErrors.badRequest(
            message = "Field '$field' must be an integer.", field = field, reason = "invalid_type",
        )
        checkLongRange(field, parsed, min, max)
        return parsed
    }

    private fun JsonObject.optionalLong(field: String, min: Long? = null, max: Long? = null): Long? {
        if (!containsKey(field)) return null
        val value = this[field]
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw ApiErrors.badRequest(
                message = "Field '$field' must be an integer.", field = field, reason = "invalid_type",
            )
        }
        val parsed = primitive.longOrNull ?: throw ApiErrors.badRequest(
            message = "Field '$field' must be an integer.", field = field, reason = "invalid_type",
        )
        checkLongRange(field, parsed, min, max)
        return parsed
    }

    private fun checkLongRange(field: String, value: Long, min: Long?, max: Long?) {
        if ((min != null && value < min) || (max != null && value > max)) {
            throw ApiErrors.badRequest(
                message = "Field '$field' is out of range.",
                field = field,
                reason = "invalid_value",
            )
        }
    }

    private suspend fun readBodyBytes(
        call: ApplicationCall,
        maxBytes: Long,
        tooLarge: (Long) -> ApiException,
    ): ByteArray {
        call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { declared ->
            if (declared > maxBytes) throw tooLarge(maxBytes)
        }
        val channel = call.receiveChannel()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read == -1) break
            if (read > 0) {
                if (output.size().toLong() + read > maxBytes) throw tooLarge(maxBytes)
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun validateQuerySha(expectedSha: String?) {
        if (expectedSha != null && !shaRegex.matches(expectedSha)) {
            throw ApiErrors.badRequest(
                message = "expectedSha256 must be exactly 64 hexadecimal characters.",
                parameter = "expectedSha256",
                reason = "invalid_format",
            )
        }
    }

    private fun patchResponseJson(outcome: PatchOutcome): JsonObject {
        val metadata = outcome.metadata
        return buildJsonObject {
            put("path", metadata.path)
            put("name", metadata.name)
            put("type", metadata.type)
            put("sizeBytes", metadata.sizeBytes)
            put("sha256", metadata.sha256 ?: "")
            put("revision", metadata.revision)
            put("modifiedAt", metadata.modifiedAt)
            put("replacedCount", outcome.replacedCount)
        }
    }

    private fun RequestContext.requireAppId(): String =
        path["appId"] ?: throw ApiErrors.badRequest("Missing appId.", parameter = "appId")

    private fun jsonResponse(status: Int, element: JsonElement): ApiResponse =
        ApiResponse(status = status, body = element.toString())

    private fun jsonBodyTooLarge(maxBytes: Long): ApiException = ApiException(
        status = 413,
        code = ErrorCode.REQUEST_TOO_LARGE,
        message = "Request body exceeds the maximum size of $maxBytes bytes.",
        hint = "Reduce the request body size and retry.",
        details = buildJsonObject { put("maxBytes", maxBytes) },
    )

    private fun fileBodyTooLarge(): ApiException = ApiException(
        status = 413,
        code = ErrorCode.FILE_TOO_LARGE,
        message = "File body exceeds the maximum size of ${ApiContract.MAX_FILE_BYTES} bytes.",
        hint = "Reduce the file size below ${ApiContract.MAX_FILE_BYTES} bytes (32 MiB) and retry.",
        details = buildJsonObject {
            put("maxBytes", ApiContract.MAX_FILE_BYTES.toLong())
            put("sizeBytes", ApiContract.MAX_FILE_BYTES.toLong() + 1)
        },
    )

    // ------------------------------------------------------------ responses

    private suspend fun writeResponse(call: ApplicationCall, response: ApiResponse) {
        call.response.headers.append("Cache-Control", "no-store")
        call.response.headers.append("X-Content-Type-Options", "nosniff")
        response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
        val status = HttpStatusCode.fromValue(response.status)
        if (response.bytes != null) {
            call.respondBytes(response.bytes, ContentType.parse(response.contentType), status)
        } else {
            call.respondText(response.body ?: "", ContentType.parse(response.contentType), status)
        }
    }

    private suspend fun writeError(call: ApplicationCall, error: ApiException) {
        call.response.headers.append("Cache-Control", "no-store")
        call.response.headers.append("X-Content-Type-Options", "nosniff")
        error.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
        val body = ApiJson.encodeToString(ApiErrorResponse.serializer(), error.toResponse())
        call.respondText(
            body,
            ContentType.parse(ApiResponse.JSON_CONTENT_TYPE),
            HttpStatusCode.fromValue(error.status),
        )
    }

    private companion object {
        val longRegex = Regex("^[0-9]+$")
        val shaRegex = Regex("^[0-9a-fA-F]{64}$")
    }
}
