package com.aiplayground.host.api

import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.settings.ForegroundSettings
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Generates GET /api/v1/agent-tools from ApiRegistry and the current foreground
 * settings (contract section 6). Foreground annotations and wait-for-foreground
 * limits are always derived from live settings, never hard-coded in tool metadata.
 */
object ToolSpec {
    private val PrettyJson: Json = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun build(
        settings: ForegroundSettings = ForegroundSettings.DEFAULTS,
        manualVersion: String = ApiContract.MANUAL_VERSION,
    ): JsonObject = buildJsonObject {
        put("specVersion", ApiContract.TOOL_SPEC_VERSION)
        put("apiVersion", ApiContract.API_VERSION)
        put("manualVersion", manualVersion)
        putJsonArray("tools") {
            ApiRegistry.tools.forEach { add(toolJson(it, settings)) }
        }
    }

    fun toolJson(tool: ToolDefinition, settings: ForegroundSettings): JsonObject = buildJsonObject {
        put("name", tool.name)
        put("title", tool.title)
        put("description", tool.description)
        put("method", tool.method)
        put("path", tool.path)
        put("params", paramsJson(tool))
        put("result", resultJson(tool))
        if (tool.foregroundTool) {
            put("annotations", buildJsonObject {
                put("requiresForeground", true)
                put("foregroundRetry", buildJsonObject {
                    put("maxRetries", settings.foregroundMaxRetries)
                    put("retryAfterMs", settings.foregroundRetryAfterMs)
                })
                put("foregroundWaitMs", settings.foregroundWaitMs)
            })
        }
    }

    private fun paramsJson(tool: ToolDefinition): JsonObject = buildJsonObject {
        if (tool.pathParams.isNotEmpty()) {
            putJsonObject("path") {
                tool.pathParams.forEach { (name, schema) -> put(name, schema) }
            }
        }
        if (tool.queryParams.isNotEmpty()) {
            putJsonObject("query") {
                tool.queryParams.forEach { (name, schema) -> put(name, schema) }
            }
        }
        tool.bodySchema?.let { put("body", it) }
    }

    private fun resultJson(tool: ToolDefinition): JsonObject = buildJsonObject {
        put("kind", tool.resultKind)
        tool.resultMimeTypes?.let { mimeTypes ->
            putJsonArray("mimeTypes") { mimeTypes.forEach { add(it) } }
        }
        tool.resultVariants?.let { variants ->
            putJsonArray("variants") { variants.forEach { add(it) } }
        }
    }

    fun prettyPrint(
        settings: ForegroundSettings = ForegroundSettings.DEFAULTS,
        manualVersion: String = ApiContract.MANUAL_VERSION,
    ): String = PrettyJson.encodeToString(JsonObject.serializer(), build(settings, manualVersion))

    /** Markdown catalog table generated from the same registry (for docs pipelines). */
    fun catalogMarkdown(settings: ForegroundSettings = ForegroundSettings.DEFAULTS): String =
        ApiRegistry.catalogMarkdown() + "\n\n" +
            "Generated tool annotations (current settings): " +
            "foregroundWaitMs=${settings.foregroundWaitMs}, " +
            "foregroundRetryAfterMs=${settings.foregroundRetryAfterMs}, " +
            "foregroundMaxRetries=${settings.foregroundMaxRetries}."
}
