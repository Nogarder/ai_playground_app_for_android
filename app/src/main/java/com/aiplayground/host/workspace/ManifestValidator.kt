package com.aiplayground.host.workspace

import com.aiplayground.host.api.ApiErrors
import com.aiplayground.host.api.ApiException
import com.aiplayground.host.api.ErrorCode
import com.aiplayground.host.core.ApiContract
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Strict app.json validation (contract 2.1) and display-name helpers. Errors are
 * canonical ApiExceptions (422 manifest_invalid / manifest_id_immutable) and never
 * modify files; the caller validates before an atomic write.
 */
object ManifestValidator {
    private val json = Json {
        isLenient = false
        ignoreUnknownKeys = false
    }
    private val fields = setOf(
        "schema", "id", "name", "description", "category", "tags", "icon", "entry",
        "permissions", "orientation", "keepAwake",
    )
    private val orientations = setOf("any", "portrait", "landscape")
    private val iconExtensions = setOf("svg", "png")
    const val MAX_DESCRIPTION_CHARS = 160
    const val MAX_CATEGORY_CHARS = 24
    const val MAX_TAG_CHARS = 24
    const val MAX_TAGS = 8

    fun validate(appId: String, bytes: ByteArray): Manifest {
        val text = decodeUtf8Strict(bytes) ?: throw manifestInvalid(
            appId, field = null, reason = "invalid_utf8", message = "app.json must be valid UTF-8 JSON.",
        )
        val root = try {
            json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw manifestInvalid(
                appId, field = null, reason = "invalid_json", message = "app.json must be a valid JSON object.",
            )
        } catch (_: IllegalArgumentException) {
            throw manifestInvalid(
                appId, field = null, reason = "invalid_json", message = "app.json must be a valid JSON object.",
            )
        } as? JsonObject ?: throw manifestInvalid(
            appId, field = null, reason = "not_object", message = "app.json must contain one JSON object.",
        )

        val unknownFields = root.keys.filter { it !in fields }
        if (unknownFields.isNotEmpty()) {
            throw manifestInvalid(
                appId, field = unknownFields.first(), reason = "unknown_field",
                message = "Unknown manifest field '${unknownFields.first()}'.",
            )
        }

        val schemaValue = root["schema"]
        if (schemaValue !is JsonPrimitive || schemaValue.isString || schemaValue.intOrNull != 1) {
            throw manifestInvalid(appId, field = "schema", reason = "invalid_value", message = "schema must be integer 1.")
        }

        val rawId = root["id"]
        if (rawId == null) throw manifestIdImmutable(appId, actualId = null)
        val id = (rawId as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw manifestInvalid(appId, field = "id", reason = "invalid_type", message = "id must be a string.")
        if (id != appId) throw manifestIdImmutable(appId, actualId = id)

        val rawName = root["name"]
        val name = (rawName as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw manifestInvalid(appId, field = "name", reason = "invalid_type", message = "name must be a string.")
        val nameProblem = storedNameProblem(name)
        if (nameProblem != null) {
            throw manifestInvalid(appId, field = "name", reason = nameProblem.first, message = nameProblem.second)
        }

        var description: String? = null
        if (root.containsKey("description")) {
            val rawDescription = root["description"]
            if (rawDescription !is JsonNull) {
                val text = (rawDescription as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw manifestInvalid(
                        appId, field = "description", reason = "invalid_type",
                        message = "description must be a string or null.",
                    )
                val trimmed = text.trim()
                if (trimmed.any { Character.isISOControl(it) }) {
                    throw manifestInvalid(
                        appId, field = "description", reason = "control_char",
                        message = "description must not contain control characters.",
                    )
                }
                if (trimmed.codePointCount(0, trimmed.length) > MAX_DESCRIPTION_CHARS) {
                    throw manifestInvalid(
                        appId, field = "description", reason = "too_long",
                        message = "description must be at most $MAX_DESCRIPTION_CHARS Unicode code points.",
                    )
                }
                description = trimmed.ifEmpty { null }
            }
        }

        var category: String? = null
        if (root.containsKey("category")) {
            val rawCategory = root["category"]
            if (rawCategory !is JsonNull) {
                val text = (rawCategory as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw manifestInvalid(
                        appId, field = "category", reason = "invalid_type",
                        message = "category must be a string or null.",
                    )
                val trimmed = text.trim()
                if (trimmed.any { Character.isISOControl(it) }) {
                    throw manifestInvalid(
                        appId, field = "category", reason = "control_char",
                        message = "category must not contain control characters.",
                    )
                }
                if (trimmed.codePointCount(0, trimmed.length) > MAX_CATEGORY_CHARS) {
                    throw manifestInvalid(
                        appId, field = "category", reason = "too_long",
                        message = "category must be at most $MAX_CATEGORY_CHARS Unicode code points.",
                    )
                }
                category = trimmed.ifEmpty { null }
            }
        }

        val tags = mutableListOf<String>()
        if (root.containsKey("tags")) {
            val rawTags = root["tags"]
            if (rawTags !is JsonArray) {
                throw manifestInvalid(
                    appId, field = "tags", reason = "invalid_type",
                    message = "tags must be an array of strings.",
                )
            }
            val seenTags = mutableSetOf<String>()
            for (element in rawTags) {
                val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw manifestInvalid(
                        appId, field = "tags", reason = "invalid_type",
                        message = "tags entries must be strings.",
                    )
                val trimmed = value.trim()
                if (trimmed.isEmpty()) {
                    throw manifestInvalid(
                        appId, field = "tags", reason = "invalid_value",
                        message = "tags must not contain empty values.",
                    )
                }
                if (trimmed.any { Character.isISOControl(it) }) {
                    throw manifestInvalid(
                        appId, field = "tags", reason = "control_char",
                        message = "tags must not contain control characters.",
                    )
                }
                if (trimmed.codePointCount(0, trimmed.length) > MAX_TAG_CHARS) {
                    throw manifestInvalid(
                        appId, field = "tags", reason = "too_long",
                        message = "each tag must be at most $MAX_TAG_CHARS Unicode code points.",
                    )
                }
                if (!seenTags.add(trimmed)) {
                    throw manifestInvalid(
                        appId, field = "tags", reason = "duplicate",
                        message = "tags must not contain duplicates.",
                    )
                }
                if (tags.size >= MAX_TAGS) {
                    throw manifestInvalid(
                        appId, field = "tags", reason = "too_long",
                        message = "tags must contain at most $MAX_TAGS values.",
                    )
                }
                tags += trimmed
            }
        }

        val rawEntry = root["entry"]
        val entry = (rawEntry as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw manifestInvalid(appId, field = "entry", reason = "invalid_type", message = "entry must be a string.")
        if (PathRules.validate(entry, allowRoot = false) !is PathRules.Parsed.Valid) {
            throw manifestInvalid(
                appId, field = "entry", reason = "invalid_path",
                message = "entry must be a valid app-relative path.",
            )
        }

        val rawPermissions = root["permissions"]
        if (rawPermissions !is JsonArray) {
            throw manifestInvalid(
                appId, field = "permissions", reason = "invalid_type", message = "permissions must be an array of strings.",
            )
        }
        val permissions = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (element in rawPermissions) {
            val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw manifestInvalid(
                    appId, field = "permissions", reason = "invalid_type",
                    message = "permissions entries must be strings.",
                )
            if (value !in ApiContract.ALLOWED_PERMISSIONS) {
                throw manifestInvalid(
                    appId, field = "permissions", reason = "unknown_value",
                    message = "Unknown or unsupported Phase 1 capability '$value'.",
                )
            }
            if (!seen.add(value)) {
                throw manifestInvalid(
                    appId, field = "permissions", reason = "duplicate",
                    message = "Duplicate capability '$value' in permissions.",
                )
            }
            permissions += value
        }

        var effectiveIcon: String? = null
        if (root.containsKey("icon")) {
            val rawIcon = root["icon"]
            val icon = (rawIcon as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw manifestInvalid(appId, field = "icon", reason = "invalid_type", message = "icon must be a string.")
            effectiveIcon = usableIconPath(icon)
        }

        var orientation = "any"
        if (root.containsKey("orientation")) {
            val rawOrientation = root["orientation"]
            val value = (rawOrientation as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (value == null || value !in orientations) {
                throw manifestInvalid(
                    appId, field = "orientation", reason = "invalid_enum",
                    message = "orientation must be any, portrait or landscape.",
                )
            }
            orientation = value
        }

        var keepAwake = false
        if (root.containsKey("keepAwake")) {
            val rawKeep = root["keepAwake"]
            val value = (rawKeep as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: throw manifestInvalid(
                    appId, field = "keepAwake", reason = "invalid_type", message = "keepAwake must be a boolean.",
                )
            keepAwake = value
        }

        return Manifest(
            schema = 1,
            id = appId,
            name = name,
            description = description,
            icon = effectiveIcon,
            entry = entry,
            permissions = permissions.toList(),
            orientation = orientation,
            keepAwake = keepAwake,
            category = category,
            tags = tags.toList(),
        )
    }

    /** Strip surrounding Unicode whitespace for POST /apps names, then enforce stored-name rules. */
    fun normalizeCreateName(raw: String): String {
        val trimmed = raw.trim()
        val problem = storedNameProblem(trimmed)
        if (problem != null) {
            throw ApiErrors.badRequest(
                message = problem.second,
                field = "name",
                reason = problem.first,
                hint = "Use a display name of 1–32 Unicode code points without control characters or surrounding whitespace after trimming.",
            )
        }
        return trimmed
    }

    /** Returns (reason, message) when a stored/effective display name is invalid, otherwise null. */
    fun storedNameProblem(name: String): Pair<String, String>? {
        if (name.isEmpty()) return "empty" to "name must not be empty."
        if (name != name.trim()) return "surrounding_whitespace" to "name must not have leading or trailing whitespace."
        val codePoints = name.codePointCount(0, name.length)
        if (codePoints > 32) return "too_long" to "name must be 1–32 Unicode code points."
        if (name.any { Character.isISOControl(it) }) {
            return "control_char" to "name must not contain control characters."
        }
        return null
    }

    fun usableIconPath(icon: String): String? {
        if (PathRules.validate(icon, allowRoot = false) !is PathRules.Parsed.Valid) return null
        val extension = icon.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return icon.takeIf { extension in iconExtensions }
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

    private fun manifestInvalid(appId: String, field: String?, reason: String, message: String): ApiException =
        ApiException(
            status = 422,
            code = ErrorCode.MANIFEST_INVALID,
            message = message,
            hint = "Fix app.json and rewrite it; the previous file is unchanged.",
            details = buildJsonObject {
                put("appId", appId)
                put("path", "app.json")
                if (field != null) put("field", field)
                put("reason", reason)
            },
        )

    private fun manifestIdImmutable(appId: String, actualId: String?): ApiException = ApiException(
        status = 422,
        code = ErrorCode.MANIFEST_ID_IMMUTABLE,
        message = if (actualId == null) "app.json must keep the host-assigned id." else "app.json id must stay '$appId'.",
        hint = "Preserve the host-assigned id and rewrite app.json; the previous file is unchanged.",
        details = buildJsonObject {
            put("appId", appId)
            put("path", "app.json")
            put("field", "id")
            put("reason", "id_immutable")
            put("expectedAppId", appId)
            if (actualId == null) put("actualId", JsonNull) else put("actualId", actualId)
        },
    )
}
