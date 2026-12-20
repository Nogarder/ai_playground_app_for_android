package com.aiplayground.host.probe.protocol

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale

data class ProbeHttpResponse(
    val status: HttpStatusCode,
    val body: String? = null,
    val bytes: ByteArray? = null,
    val contentType: ContentType = ContentType.Application.Json,
    val headers: Map<String, String> = emptyMap(),
)

private sealed interface PathResult {
    data class Valid(val relative: String, val file: File) : PathResult
    data class Invalid(val response: ProbeHttpResponse) : PathResult
}

/**
 * Phase 0 P0-07 L1 file-editing probe workspace. It implements the core file
 * editing subset (list/stat/read/raw write/JSON+Base64 write/patch with
 * conditions, hashes, revisions and atomic replacement) in private app storage.
 * The workspace is recreated at service start; no shell, archive or symlink
 * support is included.
 */
class FileWorkspaceProbe(context: Context) {
    private val lock = Any()
    private val workspaceRoot = File(context.applicationContext.filesDir, "p0-07-workspace")
    private val appsRoot = File(workspaceRoot, "apps")
    private val appDir = File(appsRoot, APP_ID)
    private var revision: Long = 1L

    init {
        synchronized(lock) {
            recreateWorkspaceLocked()
        }
    }

    private fun recreateWorkspaceLocked() {
        workspaceRoot.deleteRecursively()
        appDir.mkdirs()
        writeSeed("app.json", SEED_APP_JSON)
        writeSeed("index.html", SEED_INDEX_HTML)
        writeSeed("src/app.js", SEED_APP_JS)
        writeSeed("notes.txt", SEED_NOTES)
        revision = 1L
    }

    private fun writeSeed(relativePath: String, text: String) {
        val file = File(appDir, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    fun listApps(): ProbeHttpResponse = synchronized(lock) {
        val totalBytes = appDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val updatedAt = appDir.walkTopDown().filter { it.isFile }.maxOfOrNull { it.lastModified() }
            ?: appDir.lastModified()
        val app = buildJsonObject {
            put("id", APP_ID)
            put("name", "P0-07 Probe App")
            put("permissions", buildJsonArray { })
            put("revision", revision)
            put("sizeBytes", totalBytes)
            put("updatedAt", isoTime(updatedAt))
        }
        jsonResponse(HttpStatusCode.OK, buildJsonArray { add(app) }.toString())
    }

    fun list(appId: String?, rawPath: String?, recursiveRaw: String?): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val recursive = parseBoolean(recursiveRaw, default = false)
            ?: return badRequest("recursive must be true or false.")
        val path = when (val validated = validatePath(rawPath, allowRoot = true)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        if (!path.file.exists()) return fileNotFound(path.relative)
        if (!path.file.isDirectory) {
            return errorResponse(
                HttpStatusCode.BadRequest,
                "not_a_directory",
                "Path '${path.relative}' is not a directory.",
                "List a parent directory or read the file with GET /files/content.",
                buildJsonObject { put("path", path.relative) },
            )
        }
        val entries = mutableListOf<File>()
        if (recursive) {
            path.file.walkTopDown()
                .onEnter { it != path.file || it == path.file }
                .filter { it != path.file }
                .forEach { entries += it }
            entries.sortBy { relativePath(it) }
        } else {
            path.file.listFiles()?.sortedBy { it.name }?.let { entries += it }
        }
        val entryArray = buildJsonArray {
            entries.forEach { add(entryJson(it)) }
        }
        val body = buildJsonObject {
            put("appId", APP_ID)
            put("path", path.relative)
            put("revision", revision)
            put("entries", entryArray)
        }
        jsonResponse(HttpStatusCode.OK, body.toString())
    }

    fun stat(appId: String?, rawPath: String?): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val path = when (val validated = validatePath(rawPath, allowRoot = true)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        if (!path.file.exists()) return fileNotFound(path.relative)
        jsonResponse(HttpStatusCode.OK, metadataJson(path.relative, path.file).toString())
    }

    fun readContent(
        appId: String?,
        rawPath: String?,
        offsetRaw: String?,
        limitRaw: String?,
    ): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val path = when (val validated = validatePath(rawPath, allowRoot = false)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        if (!path.file.exists()) return fileNotFound(path.relative)
        if (path.file.isDirectory) {
            return badRequest("Path '${path.relative}' is a directory.", "Use a file path with GET /files/content.")
        }
        val offset = if (offsetRaw == null) {
            0L
        } else {
            val value = offsetRaw.toLongOrNull()
            if (value == null || value < 0L) {
                return badRequest("offset must be a non-negative integer.", "Use offset=0 or omit it.")
            }
            value
        }
        val limit = if (limitRaw == null) {
            null
        } else {
            val value = limitRaw.toLongOrNull()
            if (value == null || value <= 0L) {
                return badRequest("limit must be a positive integer.", "Omit limit or use limit=1 or more.")
            }
            value
        }
        val allBytes = try {
            path.file.readBytes()
        } catch (error: Throwable) {
            return internalError("Could not read the file.", error)
        }
        val sha = sha256Hex(allBytes)
        if (offset >= allBytes.size.toLong()) {
            return ProbeHttpResponse(
                status = HttpStatusCode.OK,
                bytes = ByteArray(0),
                contentType = ContentType.Application.OctetStream,
                headers = mapOf("ETag" to "\"$sha\"", "X-PG-Revision" to revision.toString()),
            )
        }
        val from = offset.toInt()
        val to = if (limit == null) {
            allBytes.size
        } else {
            minOf(allBytes.size.toLong(), offset + limit).toInt()
        }
        return ProbeHttpResponse(
            status = HttpStatusCode.OK,
            bytes = allBytes.copyOfRange(from, to),
            contentType = ContentType.Application.OctetStream,
            headers = mapOf("ETag" to "\"$sha\"", "X-PG-Revision" to revision.toString()),
        )
    }

    fun putContent(
        appId: String?,
        rawPath: String?,
        bytes: ByteArray,
        createParentsRaw: String?,
        expectedShaRaw: String?,
        expectedRevisionRaw: String?,
    ): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val createParents = parseBoolean(createParentsRaw, default = true)
            ?: return badRequest("createParents must be true or false.")
        val expectedRevision = if (expectedRevisionRaw == null) {
            null
        } else {
            val value = expectedRevisionRaw.toLongOrNull()
            if (value == null || value < 0L) {
                return badRequest("expectedRevision must be a non-negative integer.", "Omit it or pass the current application revision.")
            }
            value
        }
        val expectedSha = if (expectedShaRaw == null || expectedShaRaw.isEmpty()) {
            null
        } else {
            val normalized = expectedShaRaw.lowercase(Locale.ROOT)
            if (!SHA256_PATTERN.matches(normalized)) {
                return badRequest("expectedSha256 must be 64 hex characters.", "Use the sha256 returned by stat or patch.")
            }
            normalized
        }
        val path = when (val validated = validatePath(rawPath, allowRoot = false)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        if (bytes.size > MAX_FILE_BYTES) {
            return fileTooLarge(bytes.size.toLong())
        }
        writeWithConditions(path, bytes, createParents, expectedSha, expectedRevision)
    }

    fun writeJson(appId: String?, body: String): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val root = parseJsonObject(body)
            ?: return badRequest("Request body must be a JSON object.", "Send path, contentBase64 and optional condition fields.")
        if (root.keys.any { it !in WRITE_FIELDS }) {
            return badRequest("Request contains an unknown field.", "Use only path, contentBase64, createParents, expectedSha256 and expectedRevision.")
        }
        val rawPath = stringField(root, "path")
            ?: return badRequest("path is required as a string.", "Set path to an app-relative POSIX file path.")
        val contentBase64 = stringField(root, "contentBase64")
            ?: return badRequest("contentBase64 is required as a string.", "Base64-encode the raw file bytes.")
        val bytes = try {
            Base64.getDecoder().decode(contentBase64)
        } catch (_: IllegalArgumentException) {
            return badRequest("contentBase64 is not valid Base64.", "Encode raw bytes with standard Base64.")
        }
        if (bytes.size > MAX_FILE_BYTES) {
            return fileTooLarge(bytes.size.toLong())
        }
        val createParents = when {
            !root.containsKey("createParents") -> true
            root["createParents"] is JsonNull -> true
            else -> booleanField(root, "createParents")
                ?: return badRequest("createParents must be a boolean.", "Omit it or send true/false.")
        }
        val expectedSha = when {
            !root.containsKey("expectedSha256") || root["expectedSha256"] is JsonNull -> null
            else -> {
                val value = stringField(root, "expectedSha256")
                    ?: return badRequest("expectedSha256 must be a string.", "Omit it for a new file or provide the current sha256.")
                val normalized = value.lowercase(Locale.ROOT)
                if (!SHA256_PATTERN.matches(normalized)) {
                    return badRequest("expectedSha256 must be 64 hex characters.", "Use the sha256 returned by stat or list.")
                }
                normalized
            }
        }
        val expectedRevision = when {
            !root.containsKey("expectedRevision") || root["expectedRevision"] is JsonNull -> null
            else -> {
                val value = longField(root, "expectedRevision")
                if (value == null || value < 0L) {
                    return badRequest("expectedRevision must be a non-negative integer.", "Omit it or pass the current application revision.")
                }
                value
            }
        }
        val path = when (val validated = validatePath(rawPath, allowRoot = false)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        writeWithConditions(path, bytes, createParents, expectedSha, expectedRevision)
    }

    fun patchJson(appId: String?, body: String): ProbeHttpResponse = synchronized(lock) {
        appError(appId)?.let { return it }
        val root = parseJsonObject(body)
            ?: return badRequest("Request body must be a JSON object.", "Send path, oldText, newText and optional condition fields.")
        if (root.keys.any { it !in PATCH_FIELDS }) {
            return badRequest("Request contains an unknown field.", "Use only path, oldText, newText, replaceAll, expectedSha256 and expectedRevision.")
        }
        val rawPath = stringField(root, "path")
            ?: return badRequest("path is required as a string.", "Set path to an app-relative POSIX file path.")
        val oldText = stringField(root, "oldText")
            ?: return badRequest("oldText is required as a string.", "Provide the exact non-empty UTF-8 text to replace.")
        if (oldText.isEmpty()) {
            return badRequest("oldText must not be empty.", "Provide the exact non-empty UTF-8 text to replace.")
        }
        val newText = stringField(root, "newText")
            ?: return badRequest("newText is required as a string.", "Provide the replacement UTF-8 text; it may be empty.")
        val replaceAll = when {
            !root.containsKey("replaceAll") || root["replaceAll"] is JsonNull -> false
            else -> booleanField(root, "replaceAll")
                ?: return badRequest("replaceAll must be a boolean.", "Omit it or send true/false.")
        }
        val expectedSha = when {
            !root.containsKey("expectedSha256") || root["expectedSha256"] is JsonNull -> null
            else -> {
                val value = stringField(root, "expectedSha256")
                    ?: return badRequest("expectedSha256 must be a string.", "Omit it or provide the current sha256.")
                val normalized = value.lowercase(Locale.ROOT)
                if (!SHA256_PATTERN.matches(normalized)) {
                    return badRequest("expectedSha256 must be 64 hex characters.", "Use the sha256 returned by stat.")
                }
                normalized
            }
        }
        val expectedRevision = when {
            !root.containsKey("expectedRevision") || root["expectedRevision"] is JsonNull -> null
            else -> {
                val value = longField(root, "expectedRevision")
                if (value == null || value < 0L) {
                    return badRequest("expectedRevision must be a non-negative integer.", "Omit it or pass the current application revision.")
                }
                value
            }
        }
        val path = when (val validated = validatePath(rawPath, allowRoot = false)) {
            is PathResult.Invalid -> return validated.response
            is PathResult.Valid -> validated
        }
        if (!path.file.exists()) return fileNotFound(path.relative)
        if (path.file.isDirectory) {
            return errorResponse(
                HttpStatusCode.BadRequest,
                "bad_request",
                "Patch target is a directory.",
                "Use a file path.",
                buildJsonObject { put("path", path.relative) },
            )
        }
        val bytes = try {
            path.file.readBytes()
        } catch (error: Throwable) {
            return internalError("Could not read the file for patching.", error)
        }
        val currentSha = sha256Hex(bytes)
        val text = decodeUtf8Strict(bytes)
            ?: return errorResponse(
                HttpStatusCode.UnprocessableEntity,
                "encoding_invalid",
                "File is not valid UTF-8 text.",
                "Use raw byte replacement or convert the file before patching.",
                buildJsonObject { put("path", path.relative); put("sha256", currentSha); put("revision", revision) },
            )
        val matches = countOccurrences(text, oldText)
        if (expectedRevision != null && expectedRevision != revision) {
            return patchConflict("revision_mismatch", matches, currentSha, extra = buildJsonObject { put("expectedRevision", expectedRevision) })
        }
        if (expectedSha != null && expectedSha != currentSha) {
            return patchConflict("sha256_mismatch", matches, currentSha, extra = buildJsonObject { put("expectedSha256", expectedSha) })
        }
        if (matches == 0) {
            return patchConflict("old_text_not_found", 0, currentSha)
        }
        if (!replaceAll && matches > 1) {
            return patchConflict("multiple_matches", matches, currentSha, "Set replaceAll=true to replace every match or make oldText unique.")
        }
        val updatedText = if (replaceAll) {
            text.replace(oldText, newText)
        } else {
            val index = text.indexOf(oldText)
            text.substring(0, index) + newText + text.substring(index + oldText.length)
        }
        val updatedBytes = updatedText.toByteArray(Charsets.UTF_8)
        if (updatedBytes.size > MAX_FILE_BYTES) {
            return fileTooLarge(updatedBytes.size.toLong())
        }
        if (relativePath(path.file) == "app.json") {
            validateManifest(updatedBytes)?.let { return it }
        }
        try {
            atomicWrite(path.file, updatedBytes)
        } catch (error: Throwable) {
            return internalError("Could not write patched file.", error)
        }
        revision += 1
        val metadata = metadataJson(path.relative, path.file)
        val response = buildJsonObject {
            metadata.forEach { (key, value) -> put(key, value) }
            put("replacedCount", if (replaceAll) matches else 1)
        }
        jsonResponse(HttpStatusCode.OK, response.toString())
    }

    private fun writeWithConditions(
        path: PathResult.Valid,
        bytes: ByteArray,
        createParents: Boolean,
        expectedSha: String?,
        expectedRevision: Long?,
    ): ProbeHttpResponse {
        val target = path.file
        if (expectedRevision != null && expectedRevision != revision) {
            return errorResponse(
                HttpStatusCode.Conflict,
                "file_conflict",
                "Revision condition does not match.",
                "Re-read the file metadata or app revision and retry.",
                buildJsonObject {
                    put("reason", "revision_mismatch")
                    put("revision", revision)
                    put("expectedRevision", expectedRevision)
                },
            )
        }
        if (target.exists() && target.isDirectory) {
            return errorResponse(
                HttpStatusCode.Conflict,
                "file_conflict",
                "Target path is a directory.",
                "Use a file path.",
                buildJsonObject { put("reason", "target_is_directory"); put("revision", revision) },
            )
        }
        if (expectedSha != null) {
            if (!target.isFile) {
                return errorResponse(
                    HttpStatusCode.Conflict,
                    "file_conflict",
                    "expectedSha256 was provided but the file does not exist.",
                    "Omit expectedSha256 when creating a new file, or stat the existing file first.",
                    buildJsonObject {
                        put("reason", "file_missing")
                        put("revision", revision)
                        put("sha256", JsonNull)
                        put("expectedSha256", expectedSha)
                    },
                )
            }
            val currentSha = try {
                sha256Hex(target.readBytes())
            } catch (error: Throwable) {
                return internalError("Could not read current file content.", error)
            }
            if (currentSha != expectedSha) {
                return errorResponse(
                    HttpStatusCode.Conflict,
                    "file_conflict",
                    "File content changed; expectedSha256 does not match.",
                    "Re-read the file and retry with the current sha256.",
                    buildJsonObject {
                        put("reason", "sha256_mismatch")
                        put("revision", revision)
                        put("sha256", currentSha)
                        put("expectedSha256", expectedSha)
                    },
                )
            }
        }
        if (path.relative == "app.json") {
            validateManifest(bytes)?.let { return it }
        }
        val parent = target.parentFile
            ?: return badRequest("Target has no parent directory.", "Use an app-relative file path.")
        if (!parent.exists()) {
            if (!createParents) {
                return errorResponse(
                    HttpStatusCode.NotFound,
                    "file_not_found",
                    "Parent directory does not exist.",
                    "Retry with createParents=true or create the parent directory first.",
                    buildJsonObject { put("parent", relativePath(parent)) },
                )
            }
            if (!parent.mkdirs() && !parent.isDirectory) {
                return errorResponse(
                    HttpStatusCode.Conflict,
                    "file_conflict",
                    "Could not create parent directories.",
                    "Check for a conflicting file in the parent path.",
                    buildJsonObject { put("parent", relativePath(parent)) },
                )
            }
        } else if (!parent.isDirectory) {
            return errorResponse(
                HttpStatusCode.Conflict,
                "file_conflict",
                "Parent path exists but is not a directory.",
                "Choose a different path or remove the conflicting file.",
                buildJsonObject { put("reason", "parent_not_directory"); put("parent", relativePath(parent)) },
            )
        }
        try {
            atomicWrite(target, bytes)
        } catch (error: Throwable) {
            return internalError("Could not write the file atomically.", error)
        }
        revision += 1
        return jsonResponse(HttpStatusCode.OK, metadataJson(path.relative, target).toString())
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("No parent directory")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("Cannot create parent directory")
        val temp = File.createTempFile(".pg-tmp-", ".part", parent)
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun validateManifest(bytes: ByteArray): ProbeHttpResponse? {
        val text = decodeUtf8Strict(bytes) ?: return manifestInvalid("file", "app.json must be valid UTF-8 JSON.")
        val root = parseJsonObject(text) ?: return manifestInvalid("file", "app.json must be a JSON object.")
        val unknown = root.keys - MANIFEST_FIELDS
        if (unknown.isNotEmpty()) return manifestInvalid(unknown.first(), "Unknown manifest field.")
        val schema = (root["schema"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (schema != 1) return manifestInvalid("schema", "schema must be integer 1.")
        val id = stringField(root, "id")
        if (id != APP_ID) {
            return errorResponse(
                HttpStatusCode.UnprocessableEntity,
                "manifest_id_immutable",
                "app.json id must stay '$APP_ID'.",
                "Preserve the host-assigned id.",
                buildJsonObject { put("field", "id") },
            )
        }
        val name = stringField(root, "name")?.trim()
        if (name == null || name.isEmpty() || name.length > 32) {
            return manifestInvalid("name", "name must be 1-32 characters.")
        }
        val entry = stringField(root, "entry")
        if (entry == null || entry.isEmpty()) return manifestInvalid("entry", "entry is required.")
        val permissions = root["permissions"] as? JsonArray
            ?: return manifestInvalid("permissions", "permissions must be an array.")
        val seen = mutableSetOf<String>()
        for (element in permissions) {
            val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return manifestInvalid("permissions", "permissions entries must be strings.")
            if (value !in CAPABILITIES) return manifestInvalid("permissions", "Unknown capability '$value'.")
            if (!seen.add(value)) return manifestInvalid("permissions", "Duplicate capability '$value'.")
        }
        if (root.containsKey("icon")) {
            val icon = stringField(root, "icon") ?: return manifestInvalid("icon", "icon must be a string path.")
            if (validatePath(icon, allowRoot = false) is PathResult.Invalid) {
                return manifestInvalid("icon", "icon must be a valid app-relative path.")
            }
        }
        if (root.containsKey("orientation")) {
            val orientation = stringField(root, "orientation")
            if (orientation !in setOf("any", "portrait", "landscape")) {
                return manifestInvalid("orientation", "orientation must be any, portrait or landscape.")
            }
        }
        if (root.containsKey("keepAwake") && booleanField(root, "keepAwake") == null) {
            return manifestInvalid("keepAwake", "keepAwake must be a boolean.")
        }
        return null
    }

    private fun manifestInvalid(field: String, message: String): ProbeHttpResponse =
        errorResponse(
            HttpStatusCode.UnprocessableEntity,
            "manifest_invalid",
            message,
            "Fix app.json and rewrite it; the previous file is unchanged.",
            buildJsonObject { put("field", field) },
        )

    private fun validatePath(rawPath: String?, allowRoot: Boolean): PathResult {
        val value = rawPath ?: if (allowRoot) "" else return invalidPath("path is required.")
        if (value.isEmpty()) {
            return if (allowRoot) {
                PathResult.Valid("", appDir)
            } else {
                invalidPath("Path must not be empty.")
            }
        }
        if (value.startsWith("/") ||
            value.contains('\\') ||
            value.contains('\u0000') ||
            value.any { it.isISOControl() }
        ) {
            return invalidPath("Path must be a relative POSIX path without backslashes or control characters.")
        }
        val byteLength = value.toByteArray(Charsets.UTF_8).size
        if (byteLength > 1024) return invalidPath("Path exceeds 1024 UTF-8 bytes.")
        val segments = value.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return invalidPath("Path must not contain empty segments, '.' or '..'.")
        }
        if (segments.any { it.toByteArray(Charsets.UTF_8).size > 255 }) {
            return invalidPath("A path segment exceeds 255 UTF-8 bytes.")
        }
        val canonicalRoot = try {
            appDir.canonicalFile
        } catch (_: Throwable) {
            return invalidPath("App directory is unavailable.")
        }
        var current = appDir
        for (segment in segments) {
            current = File(current, segment)
            if (current.exists() || Files.isSymbolicLink(current.toPath())) {
                if (Files.isSymbolicLink(current.toPath())) {
                    return invalidPath("Symbolic links are not followed.")
                }
            }
        }
        val canonicalTarget = try {
            current.canonicalFile
        } catch (_: Throwable) {
            return invalidPath("Path cannot be resolved.")
        }
        if (canonicalTarget != canonicalRoot &&
            !canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)
        ) {
            return invalidPath("Path escapes the app directory.")
        }
        return PathResult.Valid(segments.joinToString("/"), current)
    }

    private fun appError(appId: String?): ProbeHttpResponse? {
        if (appId == APP_ID) return null
        return errorResponse(
            HttpStatusCode.NotFound,
            "app_not_found",
            "App '$appId' does not exist.",
            "Call GET /api/v1/apps to list available app ids.",
            buildJsonObject { put("appId", appId ?: "") },
        )
    }

    private fun entryJson(file: File): JsonObject = buildJsonObject {
        val relative = relativePath(file)
        put("path", relative)
        put("name", file.name.ifEmpty { APP_ID })
        put("type", if (file.isDirectory) "directory" else "file")
        put("sizeBytes", if (file.isFile) file.length() else 0L)
        put("modifiedAt", isoTime(file.lastModified()))
        if (file.isFile) put("sha256", sha256Hex(file.readBytes()))
    }

    private fun metadataJson(relative: String, file: File): JsonObject = buildJsonObject {
        put("path", relative)
        put("name", file.name.ifEmpty { APP_ID })
        put("type", if (file.isDirectory) "directory" else "file")
        put("sizeBytes", if (file.isFile) file.length() else 0L)
        if (file.isFile) put("sha256", sha256Hex(file.readBytes()))
        put("revision", revision)
        put("modifiedAt", isoTime(file.lastModified()))
    }

    private fun relativePath(file: File): String =
        file.relativeTo(appDir).invariantSeparatorsPath

    private fun fileNotFound(relative: String): ProbeHttpResponse =
        errorResponse(
            HttpStatusCode.NotFound,
            "file_not_found",
            "File or directory '${relative.ifEmpty { "/" }}' does not exist.",
            "List the parent directory with GET /files to see existing paths.",
            buildJsonObject { put("path", relative) },
        )

    private fun invalidPath(message: String): PathResult.Invalid =
        PathResult.Invalid(
            errorResponse(
                HttpStatusCode.BadRequest,
                "path_invalid",
                message,
                "Use a relative app path such as src/app.js without '..' or leading '/'.",
            ),
        )

    private fun patchConflict(
        reason: String,
        matches: Int,
        currentSha: String,
        hint: String = "Re-read the file with GET /files/stat or /files/content, then patch against the current content.",
        extra: JsonObject? = null,
    ): ProbeHttpResponse {
        val details = buildJsonObject {
            put("reason", reason)
            put("matches", matches)
            put("sha256", currentSha)
            put("revision", revision)
            extra?.forEach { (key, value) -> put(key, value) }
        }
        return errorResponse(
            HttpStatusCode.Conflict,
            "patch_conflict",
            "Patch could not be applied: $reason.",
            hint,
            details,
        )
    }

    private fun fileTooLarge(size: Long): ProbeHttpResponse =
        errorResponse(
            HttpStatusCode.PayloadTooLarge,
            "file_too_large",
            "File content is $size bytes; the limit is $MAX_FILE_BYTES bytes.",
            "Reduce the file size or split resources.",
        )

    private fun badRequest(message: String, hint: String = "Correct the request fields and retry."): ProbeHttpResponse =
        errorResponse(HttpStatusCode.BadRequest, "bad_request", message, hint)

    private fun internalError(message: String, error: Throwable): ProbeHttpResponse {
        return errorResponse(
            HttpStatusCode.InternalServerError,
            "internal_error",
            message,
            "Check host logs and retry; if it persists, report the issue.",
            buildJsonObject { put("error", error.message ?: error.toString()) },
        )
    }

    private fun errorResponse(
        status: HttpStatusCode,
        code: String,
        message: String,
        hint: String? = null,
        details: JsonObject? = null,
    ): ProbeHttpResponse {
        val payload = buildJsonObject {
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
                if (hint != null) put("hint", hint)
                if (details != null) put("details", details)
            })
        }
        return jsonResponse(status, payload.toString())
    }

    private fun jsonResponse(status: HttpStatusCode, body: String): ProbeHttpResponse =
        ProbeHttpResponse(status, body = body, contentType = ContentType.Application.Json)

    private fun parseBoolean(raw: String?, default: Boolean): Boolean? = when (raw) {
        null -> default
        "true" -> true
        "false" -> false
        else -> null
    }

    private fun parseJsonObject(body: String): JsonObject? = try {
        Json.parseToJsonElement(body).jsonObject
    } catch (_: Throwable) {
        null
    }

    private fun stringField(root: JsonObject, key: String): String? {
        val primitive = root[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun booleanField(root: JsonObject, key: String): Boolean? {
        val primitive = root[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.booleanOrNull
    }

    private fun longField(root: JsonObject, key: String): Long? {
        val primitive = root[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.longOrNull
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return text.length + 1
        var count = 0
        var index = 0
        while (true) {
            val found = text.indexOf(needle, index)
            if (found < 0) break
            count++
            index = found + needle.length
        }
        return count
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }

    private fun isoTime(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).truncatedTo(ChronoUnit.SECONDS).toString()

    companion object {
        const val APP_ID = "p0-07-app"
        private const val MAX_FILE_BYTES = 32 * 1024 * 1024
        private val SHA256_PATTERN = Regex("^[0-9a-fA-F]{64}$")
        private val WRITE_FIELDS = setOf(
            "path", "contentBase64", "createParents", "expectedSha256", "expectedRevision",
        )
        private val PATCH_FIELDS = setOf(
            "path", "oldText", "newText", "replaceAll", "expectedSha256", "expectedRevision",
        )
        private val MANIFEST_FIELDS = setOf(
            "schema", "id", "name", "icon", "entry", "permissions", "orientation", "keepAwake",
        )
        private val CAPABILITIES = setOf("motion", "haptics", "camera", "network", "microphone", "location")

        private val SEED_APP_JSON = """
            {
              "schema": 1,
              "id": "p0-07-app",
              "name": "P0-07 Probe App",
              "entry": "index.html",
              "permissions": []
            }
        """.trimIndent() + "\n"

        private val SEED_INDEX_HTML = """
            <!doctype html>
            <html lang="en">
            <head><meta charset="utf-8"><title>P0-07 Probe App</title></head>
            <body><h1>P0-07 file editing probe</h1></body>
            </html>
        """.trimIndent() + "\n"

        private val SEED_APP_JS = """
            const greeting = "Hello from P0-07";
            const words = ["alpha", "beta", "alpha"];
            console.log(greeting, words.join(","));
        """.trimIndent() + "\n"

        private val SEED_NOTES = "L1 file editing probe\n"
    }
}
