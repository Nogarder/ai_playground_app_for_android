package com.aiplayground.host.workspace

import com.aiplayground.host.api.ApiErrors
import com.aiplayground.host.api.ApiException
import com.aiplayground.host.api.ApiJson
import com.aiplayground.host.api.ErrorCode
import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.core.TemplateInfo
import java.io.File
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class WorkspaceLimits(
    val maxFileBytes: Long = ApiContract.MAX_FILE_BYTES.toLong(),
    val maxAppBytes: Long = ApiContract.MAX_APP_BYTES.toLong(),
    val maxWorkspaceBytes: Long = ApiContract.MAX_WORKSPACE_BYTES.toLong(),
)

@Serializable
private data class AppMeta(
    val appId: String,
    val revision: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastValidName: String? = null,
    val creationPrompt: String? = null,
    val favorite: Boolean = false,
    val userCategory: String? = null,
    val userTags: List<String>? = null,
)

@Serializable
private data class SnapshotMeta(
    val snapshotId: String,
    val appId: String,
    val reason: String,
    val label: String? = null,
    val createdAtMs: Long,
    val revision: Long,
    val sizeBytes: Long,
)

@Serializable
private data class TrashMeta(
    val trashId: String,
    val appId: String,
    val name: String,
    val revision: Long,
    val deletedAtMs: Long,
    val expiresAtMs: Long,
    val sizeBytes: Long,
)

/**
 * Persistent app workspace and file store (P1-05/P1-06/P1-07 core).
 *
 * Layout (metadata is never visible through file APIs):
 *   <root>/apps/<appId>/...          app files (only this tree is exposed)
 *   <root>/meta/apps/<appId>.json    revision/timestamps/last valid name
 *
 * All operations are serialized with one ReentrantLock; writes are atomic within
 * the app tree and metadata is written atomically after a successful mutation.
 * JVM unit tests construct this with a temp directory and small limits.
 */
class WorkspaceStore(
    private val rootDir: File,
    private val templateRepository: TemplateRepository = MvpTemplateRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idSuffix: () -> String = { randomSuffix() },
    private val limits: WorkspaceLimits = WorkspaceLimits(),
) {
    private val lock = ReentrantLock()
    private val appsRoot = File(rootDir, "apps")
    private val metaRoot = File(rootDir, "meta/apps")
    private val snapshotsRoot = File(rootDir, ".snapshots")
    private val trashRoot = File(rootDir, ".trash")
    private val metaJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val shaRegex = Regex("^[0-9a-fA-F]{64}$")
    private val base64Regex = Regex("^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$")

    init {
        appsRoot.mkdirs()
        metaRoot.mkdirs()
        cleanupStaging()
    }

    private data class AppContext(val appId: String, val dir: File, val meta: AppMeta)

    private data class ResolvedPath(val relative: String, val segments: List<String>, val file: File)

    private enum class ConflictStyle { FILE, PATCH }

    // ---------------------------------------------------------------- reads

    fun listTemplates(): List<TemplateInfo> = templateRepository.templates

    fun listApps(): List<AppSummary> = lock.withLock {
        val mapped = appDirectoriesLocked().mapNotNull { dir ->
            val appId = dir.name
            val meta = readMetaLocked(appId, dir)
            val manifest = readManifestOrNullLocked(appId, dir)
            val summary = AppSummary(
                id = appId,
                name = manifest?.name ?: meta.lastValidName ?: appId,
                permissions = manifest?.permissions ?: emptyList(),
                revision = meta.revision,
                sizeBytes = appSizeLocked(dir),
                updatedAt = isoTimestamp(meta.updatedAtMs),
                description = manifest?.description,
                icon = manifest?.icon,
                category = effectiveCategory(meta, manifest),
                tags = effectiveTags(meta, manifest),
                favorite = meta.favorite,
            )
            Triple(summary, meta.updatedAtMs, appId)
        }
        mapped.sortedWith(compareByDescending<Triple<AppSummary, Long, String>> { it.second }.thenBy { it.third })
            .map { it.first }
    }

    fun getApp(appId: String): AppDetail = lock.withLock {
        val context = appContextLocked(appId)
        val manifest = readRequiredManifestLocked(appId, context.dir)
        appDetailLocked(context, manifest)
    }

    /** Reads the icon/thumbnail file referenced by a valid manifest (PNG/SVG bytes), bounded for UI use. */
    fun readIconBytes(appId: String): ByteArray? = lock.withLock {
        val context = runCatching { appContextLocked(appId) }.getOrNull() ?: return@withLock null
        val manifest = readManifestOrNullLocked(appId, context.dir) ?: return@withLock null
        val icon = manifest.icon ?: return@withLock null
        val resolved = runCatching { resolvePathLocked(context.dir, icon, allowRoot = false) }.getOrNull()
            ?: return@withLock null
        val file = resolved.file
        if (!file.isFile || file.length() > MAX_ICON_BYTES) return@withLock null
        runCatching { file.readBytes() }.getOrNull()
    }

    /** Permanently deletes the selected apps' files and metadata; returns deleted app ids. */
    fun deleteApps(appIds: Collection<String>): List<String> = lock.withLock {
        val unique = appIds.distinct()
        val contexts = unique.map { appContextLocked(it) }
        for (context in contexts) {
            val dir = File(appsRoot, context.appId)
            if (dir.exists() && !dir.deleteRecursively()) {
                throw IllegalStateException("failed to delete app directory: ${context.appId}")
            }
            metaFile(context.appId).delete()
        }
        unique
    }

    // ---------------------------------------------------------- snapshots (P2)

    fun listSnapshots(appId: String): SnapshotListResponse = lock.withLock {
        appContextLocked(appId)
        val entries = snapshotEntriesLocked(appId)
            .sortedWith(compareByDescending<Pair<File, SnapshotMeta>> { it.second.createdAtMs }.thenByDescending { it.second.snapshotId })
            .map { (_, meta) -> meta.toInfo() }
        SnapshotListResponse(appId = appId, snapshots = entries)
    }

    fun createSnapshot(appId: String, label: String?): SnapshotInfo = lock.withLock {
        val context = appContextLocked(appId)
        val cleanLabel = normalizeSnapshotLabel(label)
        createSnapshotLocked(context, reason = "manual", label = cleanLabel)
    }

    fun restoreSnapshot(appId: String, snapshotId: String): AppDetail = lock.withLock {
        if (!SNAPSHOT_OR_TRASH_ID_REGEX.matches(snapshotId)) throw ApiErrors.snapshotNotFound(appId, snapshotId)
        val context = appContextLocked(appId)
        val entry = snapshotEntriesLocked(appId).firstOrNull { it.second.snapshotId == snapshotId }
            ?: throw ApiErrors.snapshotNotFound(appId, snapshotId)
        val sourceData = File(entry.first, "data")
        if (!sourceData.isDirectory) throw ApiErrors.snapshotNotFound(appId, snapshotId)
        val manifestBytes = File(sourceData, "app.json").takeIf { it.isFile }?.readBytes()
            ?: throw ApiException(
                status = 422,
                code = ErrorCode.MANIFEST_INVALID,
                message = "Snapshot '$snapshotId' does not contain app.json.",
                hint = "Choose another snapshot; the damaged snapshot was left untouched.",
                details = buildJsonObject {
                    put("appId", appId)
                    put("snapshotId", snapshotId)
                    put("path", "app.json")
                    put("reason", "missing_manifest")
                },
            )
        val manifest = ManifestValidator.validate(appId, manifestBytes)

        // Restoring is destructive: always keep a pre-restore automatic snapshot first.
        createSnapshotLocked(context, reason = "pre_restore", label = "恢复快照前自动备份")

        val staging = Files.createTempDirectory(appsRoot.toPath(), ".pg-tmp-restore-").toFile()
        var backup: File? = null
        var movedCurrent = false
        var installedStaging = false
        try {
            copyTreeContents(sourceData, staging)
            val backupDir = allocateTempPathLocked(appsRoot, ".pg-tmp-old-")
            backup = backupDir
            movePathLocked(context.dir, backupDir, replaceExisting = false)
            movedCurrent = true
            movePathLocked(staging, context.dir, replaceExisting = false)
            installedStaging = true
            val newMeta = context.meta.copy(
                revision = context.meta.revision + 1,
                updatedAtMs = clock(),
                lastValidName = manifest.name,
            )
            persistMetaLocked(appId, newMeta)
            installedStaging = false
            runCatching { backupDir.deleteRecursively() }
            backup = null
            appDetailLocked(context.copy(meta = newMeta), manifest)
        } catch (error: Throwable) {
            if (installedStaging) runCatching { context.dir.deleteRecursively() }
            if (movedCurrent) {
                backup?.takeIf { it.exists() }?.let { backupDir ->
                    runCatching { movePathLocked(backupDir, context.dir, replaceExisting = false) }
                    backup = null
                }
            }
            throw error
        } finally {
            runCatching { if (staging.exists()) staging.deleteRecursively() }
        }
    }

    private fun createSnapshotLocked(context: AppContext, reason: String, label: String?): SnapshotInfo {
        val nowMs = clock()
        val sizeBytes = appSizeLocked(context.dir)
        val usedBytes = workspaceBytesLocked()
        if (usedBytes + sizeBytes > limits.maxWorkspaceBytes) {
            throw quotaExceeded("workspace", usedBytes, limits.maxWorkspaceBytes, sizeBytes)
        }
        snapshotsRoot.mkdirs()
        val appSnapshots = File(snapshotsRoot, context.appId)
        val snapshotId = generateUniqueSnapshotIdLocked(context.appId)
        val staging = Files.createTempDirectory(snapshotsRoot.toPath(), ".pg-tmp-snap-").toFile()
        val finalDir = File(appSnapshots, snapshotId)
        val meta = SnapshotMeta(
            snapshotId = snapshotId,
            appId = context.appId,
            reason = reason,
            label = label,
            createdAtMs = nowMs,
            revision = context.meta.revision,
            sizeBytes = sizeBytes,
        )
        try {
            copyTreeContents(context.dir, File(staging, "data"))
            File(staging, "snapshot.json").writeText(
                metaJson.encodeToString(SnapshotMeta.serializer(), meta),
                Charsets.UTF_8,
            )
            appSnapshots.mkdirs()
            movePathLocked(staging, finalDir, replaceExisting = false)
        } catch (error: Throwable) {
            runCatching { if (staging.exists()) staging.deleteRecursively() }
            throw error
        }
        trimAutomaticSnapshotsLocked(context.appId)
        return meta.toInfo()
    }

    private fun maybeAutoSnapshotLocked(context: AppContext) {
        val nowMs = clock()
        val latestAutomatic = snapshotEntriesLocked(context.appId)
            .map { it.second }
            .filter { it.reason != "manual" }
            .maxOfOrNull { it.createdAtMs }
        if (latestAutomatic != null && nowMs >= latestAutomatic && nowMs - latestAutomatic < SNAPSHOT_AUTO_INTERVAL_MS) return
        createSnapshotLocked(context, reason = "auto", label = null)
    }

    private fun trimAutomaticSnapshotsLocked(appId: String) {
        val automatic = snapshotEntriesLocked(appId)
            .filter { it.second.reason != "manual" }
            .sortedWith(compareByDescending<Pair<File, SnapshotMeta>> { it.second.createdAtMs }.thenByDescending { it.second.snapshotId })
        automatic.drop(SNAPSHOT_MAX_AUTOMATIC).forEach { (dir, _) ->
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun snapshotEntriesLocked(appId: String): List<Pair<File, SnapshotMeta>> {
        val root = File(snapshotsRoot, appId)
        if (!root.isDirectory) return emptyList()
        return root.listFiles()?.mapNotNull { dir ->
            if (!dir.isDirectory || dir.name.startsWith(".pg-tmp-")) return@mapNotNull null
            val metaFile = File(dir, "snapshot.json")
            if (!metaFile.isFile) return@mapNotNull null
            val meta = runCatching {
                metaJson.decodeFromString(SnapshotMeta.serializer(), metaFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@mapNotNull null
            if (meta.appId != appId || meta.snapshotId != dir.name) null else dir to meta
        } ?: emptyList()
    }

    private fun generateUniqueSnapshotIdLocked(appId: String): String {
        repeat(200) {
            val candidate = "snap-" + randomToken(8)
            if (!File(File(snapshotsRoot, appId), candidate).exists()) return candidate
        }
        throw ApiErrors.internalError("Unable to allocate a unique snapshot id; retry the request.")
    }

    private fun normalizeSnapshotLabel(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.length > SNAPSHOT_LABEL_MAX_LENGTH) {
            throw ApiErrors.badRequest(
                message = "label must be at most $SNAPSHOT_LABEL_MAX_LENGTH characters.",
                field = "label",
                reason = "too_long",
            )
        }
        if (value.any { Character.isISOControl(it) }) {
            throw ApiErrors.badRequest(
                message = "label must not contain control characters.",
                field = "label",
                reason = "control_characters",
            )
        }
        return value
    }

    // ------------------------------------------------------------- trash (P2)

    fun listTrash(): TrashListResponse = lock.withLock {
        purgeExpiredTrashLocked()
        val entries = trashEntriesLocked()
            .sortedWith(compareByDescending<Pair<File, TrashMeta>> { it.second.deletedAtMs }.thenBy { it.first.name })
            .map { (_, meta) -> meta.toEntry() }
        TrashListResponse(trash = entries)
    }

    /**
     * Soft-deletes user apps: stops nothing itself (API/UI stops active runtime
     * first), moves app contents and metadata into the 7-day trash, and returns
     * the trash entries. App ids stay reserved while the entry exists.
     */
    fun trashApps(appIds: Collection<String>): List<TrashEntry> = lock.withLock {
        purgeExpiredTrashLocked()
        val contexts = appIds.distinct().map { appContextLocked(it) }
        if (contexts.isEmpty()) return@withLock emptyList()
        trashRoot.mkdirs()
        val result = mutableListOf<TrashEntry>()
        for (context in contexts) {
            val nowMs = clock()
            val sizeBytes = appSizeLocked(context.dir)
            val manifest = readManifestOrNullLocked(context.appId, context.dir)
            val name = manifest?.name ?: context.meta.lastValidName ?: context.appId
            val trashId = generateUniqueTrashIdLocked()
            val staging = Files.createTempDirectory(trashRoot.toPath(), ".pg-tmp-trash-").toFile()
            val finalDir = File(trashRoot, trashId)
            val meta = TrashMeta(
                trashId = trashId,
                appId = context.appId,
                name = name,
                revision = context.meta.revision,
                deletedAtMs = nowMs,
                expiresAtMs = nowMs + TRASH_RETENTION_MS,
                sizeBytes = sizeBytes,
            )
            var appMoved = false
            try {
                movePathLocked(context.dir, File(staging, "app"), replaceExisting = false)
                appMoved = true
                File(staging, "appmeta.json").writeText(
                    metaJson.encodeToString(AppMeta.serializer(), context.meta),
                    Charsets.UTF_8,
                )
                val storedMeta = metaFile(context.appId)
                if (storedMeta.exists() && !storedMeta.delete()) {
                    throw IOException("Unable to remove app metadata for ${context.appId}")
                }
                File(staging, "trash.json").writeText(
                    metaJson.encodeToString(TrashMeta.serializer(), meta),
                    Charsets.UTF_8,
                )
                movePathLocked(staging, finalDir, replaceExisting = false)
                result += meta.toEntry()
            } catch (error: Throwable) {
                if (appMoved) {
                    val storedMetaBackup = File(staging, "appmeta.json")
                    if (!metaFile(context.appId).exists() && storedMetaBackup.isFile) {
                        runCatching { storedMetaBackup.copyTo(metaFile(context.appId), overwrite = true) }
                    }
                    val movedApp = File(staging, "app")
                    if (movedApp.exists() && !context.dir.exists()) {
                        runCatching { movePathLocked(movedApp, context.dir, replaceExisting = false) }
                    }
                }
                runCatching { if (staging.exists()) staging.deleteRecursively() }
                throw error
            }
        }
        result
    }

    fun restoreTrash(trashId: String): AppDetail = lock.withLock {
        purgeExpiredTrashLocked()
        if (!SNAPSHOT_OR_TRASH_ID_REGEX.matches(trashId)) throw ApiErrors.trashNotFound(trashId)
        val dir = File(trashRoot, trashId)
        val trashMeta = readTrashMetaLocked(dir) ?: throw ApiErrors.trashNotFound(trashId)
        val storedApp = File(dir, "app")
        if (!storedApp.isDirectory) throw ApiErrors.trashNotFound(trashId)
        readRequiredManifestLocked(trashMeta.appId, storedApp)
        val targetDir = File(appsRoot, trashMeta.appId)
        val targetMeta = metaFile(trashMeta.appId)
        if (targetDir.exists() || targetMeta.exists()) throw ApiErrors.trashConflict(trashMeta.appId, trashId)
        val storedMeta = File(dir, "appmeta.json")
        var appMoved = false
        var metaMoved = false
        try {
            movePathLocked(storedApp, targetDir, replaceExisting = false)
            appMoved = true
            if (storedMeta.isFile) {
                movePathLocked(storedMeta, targetMeta, replaceExisting = false)
                metaMoved = true
            }
            val context = appContextLocked(trashMeta.appId)
            val manifest = readRequiredManifestLocked(context.appId, context.dir)
            val detail = appDetailLocked(context, manifest)
            runCatching { dir.deleteRecursively() }
            detail
        } catch (error: Throwable) {
            if (metaMoved && targetMeta.exists()) {
                runCatching { movePathLocked(targetMeta, storedMeta, replaceExisting = false) }
            }
            if (appMoved && targetDir.exists()) {
                runCatching { movePathLocked(targetDir, storedApp, replaceExisting = false) }
            }
            throw error
        }
    }

    fun purgeExpiredTrash(): Int = lock.withLock { purgeExpiredTrashLocked() }

    fun emptyTrash(): Int = lock.withLock {
        purgeExpiredTrashLocked()
        val entries = trashEntriesLocked()
        var removed = 0
        for ((dir, _) in entries) {
            if (dir.deleteRecursively()) removed += 1
        }
        removed
    }

    /** Permanently drops trash entries for the given app ids (test cleanup helper; not exposed via API). */
    fun deleteTrashEntriesForApps(appIds: Collection<String>): Int = lock.withLock {
        val ids = appIds.toSet()
        var removed = 0
        for ((dir, meta) in trashEntriesLocked()) {
            if (meta.appId in ids && dir.deleteRecursively()) removed += 1
        }
        removed
    }

    private fun purgeExpiredTrashLocked(): Int {
        val nowMs = clock()
        var removed = 0
        val dirs = trashRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".pg-tmp-") } ?: emptyList()
        for (dir in dirs) {
            val meta = readTrashMetaLocked(dir)
            if (meta != null && meta.expiresAtMs <= nowMs) {
                if (dir.deleteRecursively()) removed += 1
            }
        }
        return removed
    }

    private fun trashEntriesLocked(): List<Pair<File, TrashMeta>> {
        val dirs = trashRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".pg-tmp-") } ?: emptyList()
        return dirs.mapNotNull { dir -> readTrashMetaLocked(dir)?.let { dir to it } }
    }

    private fun trashedAppIdsLocked(): Set<String> =
        trashEntriesLocked().map { it.second.appId }.toSet()

    private fun readTrashMetaLocked(dir: File): TrashMeta? {
        val file = File(dir, "trash.json")
        if (!file.isFile) return null
        val meta = runCatching {
            metaJson.decodeFromString(TrashMeta.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return if (meta.trashId == dir.name && ApiContract.APP_ID_REGEX.matches(meta.appId)) meta else null
    }

    private fun generateUniqueTrashIdLocked(): String {
        repeat(200) {
            val candidate = "trash-" + randomToken(8)
            if (!File(trashRoot, candidate).exists()) return candidate
        }
        throw ApiErrors.internalError("Unable to allocate a unique trash id; retry the request.")
    }

    // --------------------------------------------------------- file search (P2)

    fun searchFiles(appId: String, rawQuery: String): FileSearchResult = lock.withLock {
        val context = appContextLocked(appId)
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            throw ApiErrors.badRequest(
                message = "query must not be empty.",
                field = "query",
                reason = "empty",
                hint = "Provide a non-empty file-name search string (1–$FILE_SEARCH_QUERY_MAX_LENGTH characters).",
            )
        }
        if (query.length > FILE_SEARCH_QUERY_MAX_LENGTH) {
            throw ApiErrors.badRequest(
                message = "query must be at most $FILE_SEARCH_QUERY_MAX_LENGTH characters.",
                field = "query",
                reason = "too_long",
            )
        }
        val lowered = query.lowercase(Locale.ROOT)
        val matches = collectChildrenLocked(context.dir, context.dir, recursive = true)
            .filter { it.isFile && it.name.lowercase(Locale.ROOT).contains(lowered) }
            .sortedBy { relativeTo(context.dir, it) }
            .take(FILE_SEARCH_MAX_RESULTS)
            .map { fileEntryLocked(context.dir, it) }
        FileSearchResult(appId = appId, query = query, matches = matches)
    }

    private fun SnapshotMeta.toInfo(): SnapshotInfo = SnapshotInfo(
        snapshotId = snapshotId,
        appId = appId,
        reason = reason,
        label = label,
        createdAt = isoTimestamp(createdAtMs),
        revision = revision,
        sizeBytes = sizeBytes,
    )

    private fun TrashMeta.toEntry(): TrashEntry = TrashEntry(
        trashId = trashId,
        appId = appId,
        name = name,
        revision = revision,
        deletedAt = isoTimestamp(deletedAtMs),
        expiresAt = isoTimestamp(expiresAtMs),
        sizeBytes = sizeBytes,
    )

    private fun copyTreeContents(source: File, target: File) {
        target.mkdirs()
        val children = source.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (child.name.startsWith(".pg-tmp-") || Files.isSymbolicLink(child.toPath())) continue
            val dest = File(target, child.name)
            if (child.isDirectory) {
                copyTreeContents(child, dest)
            } else if (child.isFile) {
                child.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
                dest.setLastModified(child.lastModified())
            }
        }
    }

    private fun allocateTempPathLocked(parent: File, prefix: String): File {
        repeat(200) {
            val candidate = File(parent, prefix + randomToken(8))
            if (!candidate.exists()) return candidate
        }
        throw ApiErrors.internalError("Unable to allocate a temporary path; retry the request.")
    }

    /**
     * Exports the app directory as a zip whose root contains app.json plus every app file.
     * Writes to the caller's stream but does not close it; caller is responsible for closing.
     */
    fun writeAppZip(appId: String, output: OutputStream) = lock.withLock {
        val context = appContextLocked(appId)
        val files = context.dir.walkTopDown()
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .sortedBy { it.relativeTo(context.dir).path.replace(File.separatorChar, '/') }
            .toList()
        if (files.isEmpty()) throw AppArchiveException("应用目录为空，无法导出。")
        val zip = ZipOutputStream(BufferedOutputStream(output))
        for (file in files) {
            val relative = file.relativeTo(context.dir).path.replace(File.separatorChar, '/')
            if (PathRules.validate(relative, allowRoot = false) !is PathRules.Parsed.Valid) {
                throw AppArchiveException("应用内存在无法安全导出的路径：$relative")
            }
            val entry = ZipEntry(relative)
            entry.time = file.lastModified()
            zip.putNextEntry(entry)
            file.inputStream().use { input -> input.copyTo(zip, 16 * 1024) }
            zip.closeEntry()
        }
        zip.finish()
        zip.flush()
    }

    /**
     * Imports a zip produced by [writeAppZip] (root app.json required) as a NEW app with a new id.
     * All file names and sizes are validated before anything becomes visible in the workspace.
     */
    fun importAppZip(input: InputStream): AppDetail = lock.withLock {
        val staging = Files.createTempDirectory(appsRoot.toPath(), ".pg-tmp-import-").toFile()
        var movedDir: File? = null
        var movedId: String? = null
        try {
            val stagingCanonical = staging.canonicalFile.toPath()
            val files = linkedSetOf<String>()
            var totalBytes = 0L
            var entryCount = 0
            try {
                ZipInputStream(BufferedInputStream(input)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entryCount += 1
                        if (entryCount > AppArchive.MAX_ENTRIES) {
                            throw AppArchiveException("压缩包文件数量过多（上限 ${AppArchive.MAX_ENTRIES} 个）。")
                        }
                        val rawName = entry.name
                        if (rawName.isEmpty()) throw AppArchiveException("压缩包包含空文件名。")
                        val isDirectory = rawName.endsWith("/")
                        val relativeRaw = if (isDirectory) rawName.dropLast(1) else rawName
                        val parsed = PathRules.validate(relativeRaw, allowRoot = false)
                        if (parsed !is PathRules.Parsed.Valid) {
                            throw AppArchiveException("压缩包包含不安全的路径：$rawName")
                        }
                        val relative = parsed.relative
                        val target = File(staging, relative)
                        val targetPath = try {
                            target.canonicalFile.toPath()
                        } catch (_: IOException) {
                            throw AppArchiveException("压缩包内路径无法解析：$rawName")
                        }
                        if (!targetPath.startsWith(stagingCanonical)) {
                            throw AppArchiveException("压缩包包含不安全的路径：$rawName")
                        }
                        if (isDirectory) {
                            if (target.exists() && !target.isDirectory) {
                                throw AppArchiveException("压缩包内文件与目录冲突：$relative")
                            }
                            if (!target.exists() && !target.mkdirs()) {
                                throw AppArchiveException("无法创建压缩包内目录：$relative")
                            }
                        } else {
                            if (!files.add(relative)) throw AppArchiveException("压缩包包含重复文件：$relative")
                            val parent = target.parentFile
                            if (parent != null) {
                                if (parent.exists() && !parent.isDirectory) {
                                    throw AppArchiveException("压缩包内文件与目录冲突：$relative")
                                }
                                if (!parent.exists() && !parent.mkdirs()) {
                                    throw AppArchiveException("无法创建压缩包内目录：$relative")
                                }
                            }
                            if (target.exists() && target.isDirectory) {
                                throw AppArchiveException("压缩包内文件与目录冲突：$relative")
                            }
                            var fileBytes = 0L
                            target.outputStream().use { out ->
                                val buffer = ByteArray(16 * 1024)
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    fileBytes += read
                                    if (fileBytes > limits.maxFileBytes) {
                                        throw AppArchiveException("压缩包内文件超过单文件大小上限：$relative")
                                    }
                                    totalBytes += read
                                    if (totalBytes > limits.maxAppBytes) {
                                        throw AppArchiveException("压缩包解压后超过应用大小上限。")
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }
            } catch (error: AppArchiveException) {
                throw error
            } catch (error: IOException) {
                throw AppArchiveException("读取压缩包失败：${error.message ?: "文件损坏或格式不支持"}")
            }
            if ("app.json" !in files) {
                throw AppArchiveException("压缩包根目录缺少 app.json，无法识别为 AI Playground 应用。请导入本应用导出的 .zip 文件。")
            }
            val manifestFile = File(staging, "app.json")
            val rawManifestBytes = manifestFile.readBytes()
            if (rawManifestBytes.size > ApiContract.MAX_JSON_BODY_BYTES) {
                throw AppArchiveException("app.json 超过大小上限。")
            }
            val rawManifestText = decodeUtf8Strict(rawManifestBytes)
                ?: throw AppArchiveException("app.json 不是合法的 UTF-8 文本。")
            val parsedManifest = try {
                Json { isLenient = false; ignoreUnknownKeys = false }.parseToJsonElement(rawManifestText)
            } catch (_: Throwable) {
                throw AppArchiveException("app.json 不是合法的 JSON。")
            }
            val manifestObject = parsedManifest as? JsonObject
                ?: throw AppArchiveException("app.json 顶层必须是 JSON 对象。")
            val looseName = (manifestObject["name"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() } ?: "import"
            val newId = generateUniqueAppIdLocked(looseName)
            val rewritten = JsonObject(manifestObject + ("id" to JsonPrimitive(newId)))
            val candidateBytes = ApiJson.encodeToString(JsonElement.serializer(), rewritten)
                .toByteArray(Charsets.UTF_8)
            val manifest = try {
                ManifestValidator.validate(newId, candidateBytes)
            } catch (error: ApiException) {
                throw AppArchiveException("app.json 校验失败：${error.message}")
            }
            val entryFile = File(staging, manifest.entry)
            val entryCanonical = try {
                entryFile.canonicalFile.toPath()
            } catch (_: IOException) {
                throw AppArchiveException("压缩包内入口路径无法解析：${manifest.entry}")
            }
            if (!entryFile.isFile || !entryCanonical.startsWith(stagingCanonical)) {
                throw AppArchiveException("压缩包内缺少入口文件：${manifest.entry}")
            }
            manifestFile.writeBytes(ApiJson.encodeToString(Manifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
            val appBytes = staging.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (appBytes > limits.maxAppBytes) throw AppArchiveException("导入应用超过大小上限。")
            val workspaceBytes = workspaceBytesLocked()
            if (workspaceBytes + appBytes > limits.maxWorkspaceBytes) {
                throw AppArchiveException("工作区空间不足，无法导入应用。")
            }
            val target = File(appsRoot, newId)
            if (target.exists()) throw AppArchiveException("生成的应用目录冲突，请重试。")
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), target.toPath())
            }
            movedDir = target
            movedId = newId
            val now = now()
            val meta = AppMeta(
                appId = newId,
                revision = 1,
                createdAtMs = now,
                updatedAtMs = now,
                lastValidName = manifest.name,
            )
            try {
                persistMetaLocked(newId, meta)
            } catch (error: Throwable) {
                target.deleteRecursively()
                throw error
            }
            appDetailLocked(AppContext(newId, target, meta), manifest)
        } catch (error: Throwable) {
            if (staging.exists()) staging.deleteRecursively()
            val createdId = movedId
            if (createdId != null && !metaFile(createdId).exists()) {
                movedDir?.deleteRecursively()
                metaFile(createdId).delete()
            }
            throw error
        }
    }

    /** User favorite toggle, stored in app metadata (does not change file revision or sort time). */
    fun setFavorite(appId: String, favorite: Boolean): Unit = lock.withLock {
        val context = appContextLocked(appId)
        persistMetaLocked(appId, context.meta.copy(favorite = favorite))
    }

    /**
     * User-owned category/tags overrides for the launcher. Pass null to follow the manifest,
     * an empty string/empty list to explicitly clear. Values are normalized defensively.
     */
    fun setUserLabels(appId: String, category: String?, tags: List<String>?): Unit = lock.withLock {
        val context = appContextLocked(appId)
        val normalizedCategory = category?.let { raw ->
            raw.trim().filterNot { Character.isISOControl(it) }.take(ManifestValidator.MAX_CATEGORY_CHARS)
        }
        val normalizedTags = tags?.let { values ->
            values.map { raw ->
                raw.trim().filterNot { Character.isISOControl(it) }.take(ManifestValidator.MAX_TAG_CHARS)
            }.filter { it.isNotEmpty() }.distinct().take(ManifestValidator.MAX_TAGS)
        }
        persistMetaLocked(
            appId,
            context.meta.copy(userCategory = normalizedCategory, userTags = normalizedTags),
        )
    }

    private fun effectiveCategory(meta: AppMeta, manifest: Manifest?): String? =
        if (meta.userCategory != null) meta.userCategory.ifBlank { null } else manifest?.category

    private fun effectiveTags(meta: AppMeta, manifest: Manifest?): List<String> =
        meta.userTags ?: manifest?.tags ?: emptyList()

    /** True when the app id is syntactically valid and its directory exists (even if app.json is corrupt). */
    fun appExists(appId: String): Boolean = lock.withLock {
        if (!ApiContract.APP_ID_REGEX.matches(appId)) return@withLock false
        val dir = File(appsRoot, appId)
        dir.isDirectory && !Files.isSymbolicLink(dir.toPath())
    }

    fun listFiles(appId: String, path: String, recursive: Boolean): FileListResponse = lock.withLock {
        val context = appContextLocked(appId)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = true)
        if (!resolved.file.exists()) throw fileNotFound(resolved.relative)
        if (!resolved.file.isDirectory) {
            throw ApiException(
                status = 400,
                code = ErrorCode.NOT_A_DIRECTORY,
                message = "Path '${resolved.relative}' is not a directory.",
                hint = "List a parent directory or read the file with GET /files/content.",
                details = buildJsonObject { put("path", resolved.relative) },
            )
        }
        val files = collectChildrenLocked(context.dir, resolved.file, recursive)
        val entries = files.map { file ->
            fileEntryLocked(context.dir, file)
        }
        FileListResponse(
            appId = appId,
            path = resolved.relative,
            revision = context.meta.revision,
            entries = entries,
        )
    }

    fun statFile(appId: String, path: String): FileMetadata = lock.withLock {
        val context = appContextLocked(appId)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (!resolved.file.exists()) throw fileNotFound(resolved.relative)
        metadataLocked(context.dir, resolved.relative, resolved.file, context.meta.revision, appId)
    }

    fun readFile(
        appId: String,
        path: String,
        offset: Long? = null,
        limit: Long? = null,
    ): FileReadOutcome = lock.withLock {
        val context = appContextLocked(appId)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (!resolved.file.exists()) throw fileNotFound(resolved.relative)
        if (resolved.file.isDirectory) {
            throw fileConflict("target_is_directory", resolved.relative, context.meta, targetType = "directory")
        }
        val startOffset = offset ?: 0L
        if (startOffset < 0) {
            throw ApiErrors.badRequest("offset must be >= 0.", parameter = "offset", reason = "invalid_value")
        }
        if (limit != null && limit < 1) {
            throw ApiErrors.badRequest("limit must be >= 1.", parameter = "limit", reason = "invalid_value")
        }
        val bytes = resolved.file.readBytes()
        val length = bytes.size.toLong()
        val start = minOf(startOffset, length).toInt()
        val end = if (limit == null) bytes.size else {
            val proposed = if (startOffset > Long.MAX_VALUE - limit) Long.MAX_VALUE else startOffset + limit
            minOf(proposed, length).toInt()
        }
        val metadata = metadataLocked(context.dir, resolved.relative, resolved.file, context.meta.revision, appId)
        FileReadOutcome(metadata, bytes.copyOfRange(start, end))
    }

    // ---------------------------------------------------------------- app mutations

    fun createApp(rawName: String, templateId: String?, creationPrompt: String? = null): AppDetail = lock.withLock {
        val name = ManifestValidator.normalizeCreateName(rawName)
        val normalizedCreationPrompt = normalizeCreationPrompt(creationPrompt)
        val template = templateRepository.templates.firstOrNull { it.id == (templateId ?: "blank") }
            ?: throw unknownTemplate(templateId ?: "")
        val sourceFiles = templateRepository.files(template.id)
        require(!sourceFiles.containsKey("app.json")) { "template files must not include app.json" }
        val templateBytes = sourceFiles.entries.associate { (path, bytes) ->
            if (PathRules.validate(path, allowRoot = false) !is PathRules.Parsed.Valid) {
                throw IllegalStateException("template file path is invalid: $path")
            }
            if (bytes.size.toLong() > limits.maxFileBytes) {
                throw IllegalStateException("template file exceeds maxFileBytes: $path")
            }
            path to bytes
        }
        val appId = generateUniqueAppIdLocked(name)
        val now = now()
        val icon = ManifestValidator.usableIconPath("icon.svg")?.takeIf { sourceFiles.containsKey("icon.svg") }
            ?: ManifestValidator.usableIconPath("icon.png")?.takeIf { sourceFiles.containsKey("icon.png") }
        val manifest = Manifest(
            schema = 1,
            id = appId,
            name = name,
            description = template.description,
            icon = icon,
            entry = template.entry,
            permissions = template.permissions.toList(),
            orientation = "any",
            keepAwake = false,
            category = template.category,
            tags = template.tags,
        )
        val manifestBytes = ApiJson.encodeToString(Manifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
        val allFiles: Map<String, ByteArray> = templateBytes + ("app.json" to manifestBytes)
        val totalBytes = allFiles.values.sumOf { it.size.toLong() }
        if (totalBytes > limits.maxAppBytes) throw quotaExceeded("app", 0, limits.maxAppBytes, totalBytes)
        val workspaceBytes = workspaceBytesLocked()
        if (workspaceBytes + totalBytes > limits.maxWorkspaceBytes) {
            throw quotaExceeded("workspace", workspaceBytes, limits.maxWorkspaceBytes, totalBytes)
        }

        val finalDir = File(appsRoot, appId)
        val staging = Files.createTempDirectory(appsRoot.toPath(), ".pg-tmp-app-").toFile()
        try {
            allFiles.forEach { (relative, bytes) ->
                val target = File(staging, relative)
                ensureLocalParent(target)
                target.writeBytes(bytes)
                target.setLastModified(now)
            }
            try {
                Files.move(staging.toPath(), finalDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), finalDir.toPath())
            }
            staging.setLastModified(now)
            val meta = AppMeta(
                appId = appId,
                revision = 1,
                createdAtMs = now,
                updatedAtMs = now,
                lastValidName = name,
                creationPrompt = normalizedCreationPrompt,
            )
            try {
                persistMetaLocked(appId, meta)
            } catch (error: Throwable) {
                finalDir.deleteRecursively()
                throw error
            }
            appDetailLocked(AppContext(appId, finalDir, meta), manifest)
        } catch (error: Throwable) {
            if (staging.exists()) staging.deleteRecursively()
            if (finalDir.exists() && !metaFile(appId).exists()) finalDir.deleteRecursively()
            throw error
        }
    }

    fun writeFile(
        appId: String,
        path: String,
        bytes: ByteArray,
        createParents: Boolean = true,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): FileMetadata = lock.withLock {
        val context = appContextLocked(appId)
        val expectedSha = normalizeExpectedSha(expectedSha256)
        validateExpectedRevision(expectedRevision)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (bytes.size.toLong() > limits.maxFileBytes) throw fileTooLarge(resolved.relative, bytes.size.toLong())
        if (resolved.file.exists() && resolved.file.isDirectory) {
            throw fileConflict("target_is_directory", resolved.relative, context.meta, targetType = "directory")
        }
        val targetExists = resolved.file.exists()
        val currentSha = if (targetExists && resolved.file.isFile) sha256HexLocked(resolved.file) else null
        conflictIfNeeded(
            style = ConflictStyle.FILE,
            path = resolved.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = expectedSha,
            currentSha = currentSha,
            includeNullSha = expectedSha != null && currentSha == null,
        )?.let { throw it }

        var newLastValidName = context.meta.lastValidName
        if (PathRules.isManifestPath(resolved.relative)) {
            newLastValidName = ManifestValidator.validate(appId, bytes).name
        }
        val oldSize = if (targetExists && resolved.file.isFile) resolved.file.length() else 0L
        maybeAutoSnapshotLocked(context)
        checkQuotaLocked(context, deltaBytes = bytes.size.toLong() - oldSize, requestedBytes = bytes.size.toLong())
        ensureParentDirectoriesLocked(context.dir, resolved, createParents, context.meta)
        atomicWriteLocked(resolved.file, bytes)
        val newMeta = context.meta.copy(
            revision = context.meta.revision + 1,
            updatedAtMs = clock(),
            lastValidName = newLastValidName,
        )
        persistMetaLocked(appId, newMeta)
        metadataLocked(context.dir, resolved.relative, resolved.file, newMeta.revision, appId)
    }

    fun writeFileBase64(
        appId: String,
        path: String,
        contentBase64: String,
        createParents: Boolean = true,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): FileMetadata {
        if (!base64Regex.matches(contentBase64)) {
            throw ApiErrors.badRequest(
                message = "contentBase64 is not valid standard Base64.",
                field = "contentBase64",
                reason = "invalid_base64",
                hint = "Send RFC 4648 standard Base64 with padding and no whitespace, or use PUT /files/content for raw bytes.",
            )
        }
        val bytes = try {
            Base64.getDecoder().decode(contentBase64)
        } catch (_: IllegalArgumentException) {
            throw ApiErrors.badRequest(
                message = "contentBase64 is not valid standard Base64.",
                field = "contentBase64",
                reason = "invalid_base64",
                hint = "Send RFC 4648 standard Base64 with padding and no whitespace.",
            )
        }
        return writeFile(
            appId = appId,
            path = path,
            bytes = bytes,
            createParents = createParents,
            expectedRevision = expectedRevision,
            expectedSha256 = expectedSha256,
        )
    }

    fun patchFile(
        appId: String,
        path: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): PatchOutcome = lock.withLock {
        val context = appContextLocked(appId)
        val expectedSha = normalizeExpectedSha(expectedSha256)
        validateExpectedRevision(expectedRevision)
        if (oldText.isEmpty()) {
            throw ApiErrors.badRequest(
                message = "oldText must not be empty.",
                field = "oldText",
                reason = "empty",
                hint = "Use a non-empty exact UTF-8 substring; use PUT/write_file_base64 to replace a whole file.",
            )
        }
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (!resolved.file.exists()) throw fileNotFound(resolved.relative)
        if (resolved.file.isDirectory) {
            throw fileConflict("target_is_directory", resolved.relative, context.meta, targetType = "directory")
        }
        val oldBytes = resolved.file.readBytes()
        val oldSha = sha256HexLocked(resolved.file)
        val text = decodeUtf8Strict(oldBytes) ?: throw ApiException(
            status = 422,
            code = ErrorCode.ENCODING_INVALID,
            message = "File '${resolved.relative}' is not valid UTF-8 text.",
            hint = "Use raw byte writes (PUT /files/content or write_file_base64) for non-UTF-8 content.",
            details = buildJsonObject {
                put("path", resolved.relative)
                put("appId", appId)
            },
        )
        val matches = countMatches(text, oldText)
        conflictIfNeeded(
            style = ConflictStyle.PATCH,
            path = resolved.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = expectedSha,
            currentSha = oldSha,
            matches = matches,
            includeNullSha = false,
        )?.let { throw it }
        if (matches == 0) {
            throw conflictException(
                style = ConflictStyle.PATCH,
                reason = "old_text_not_found",
                path = resolved.relative,
                meta = context.meta,
                expectedRevision = expectedRevision,
                expectedSha = expectedSha,
                currentSha = oldSha,
                matches = 0,
            )
        }
        if (!replaceAll && matches > 1) {
            throw conflictException(
                style = ConflictStyle.PATCH,
                reason = "old_text_multiple_matches",
                path = resolved.relative,
                meta = context.meta,
                expectedRevision = expectedRevision,
                expectedSha = expectedSha,
                currentSha = oldSha,
                matches = matches,
            )
        }
        val replacedText = if (replaceAll) {
            text.replace(oldText, newText)
        } else {
            val at = text.indexOf(oldText)
            text.substring(0, at) + newText + text.substring(at + oldText.length)
        }
        val newBytes = replacedText.toByteArray(Charsets.UTF_8)
        if (newBytes.size.toLong() > limits.maxFileBytes) throw fileTooLarge(resolved.relative, newBytes.size.toLong())
        var newLastValidName = context.meta.lastValidName
        if (PathRules.isManifestPath(resolved.relative)) {
            newLastValidName = ManifestValidator.validate(appId, newBytes).name
        }
        maybeAutoSnapshotLocked(context)
        checkQuotaLocked(
            context,
            deltaBytes = newBytes.size.toLong() - oldBytes.size.toLong(),
            requestedBytes = newBytes.size.toLong(),
        )
        atomicWriteLocked(resolved.file, newBytes)
        val newMeta = context.meta.copy(
            revision = context.meta.revision + 1,
            updatedAtMs = clock(),
            lastValidName = newLastValidName,
        )
        persistMetaLocked(appId, newMeta)
        PatchOutcome(
            metadata = metadataLocked(context.dir, resolved.relative, resolved.file, newMeta.revision, appId),
            replacedCount = if (replaceAll) matches else 1,
        )
    }

    fun makeDirectory(appId: String, path: String, expectedRevision: Long? = null): FileMetadata = lock.withLock {
        val context = appContextLocked(appId)
        validateExpectedRevision(expectedRevision)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (resolved.file.exists() && !resolved.file.isDirectory) {
            throw fileConflict("target_is_file", resolved.relative, context.meta, targetType = "file")
        }
        if (resolved.file.isDirectory) {
            conflictIfNeeded(
                style = ConflictStyle.FILE,
                path = resolved.relative,
                meta = context.meta,
                expectedRevision = expectedRevision,
                expectedSha = null,
                currentSha = null,
                includeNullSha = false,
            )?.let { throw it }
            return@withLock metadataLocked(context.dir, resolved.relative, resolved.file, context.meta.revision, appId)
        }
        conflictIfNeeded(
            style = ConflictStyle.FILE,
            path = resolved.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = null,
            currentSha = null,
            includeNullSha = false,
        )?.let { throw it }
        maybeAutoSnapshotLocked(context)
        ensureDirectoryChainLocked(context.dir, resolved, context.meta)
        val newMeta = context.meta.copy(revision = context.meta.revision + 1, updatedAtMs = clock())
        persistMetaLocked(appId, newMeta)
        metadataLocked(context.dir, resolved.relative, resolved.file, newMeta.revision, appId)
    }

    fun moveFile(
        appId: String,
        from: String,
        to: String,
        overwrite: Boolean = false,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): FileMetadata = lock.withLock {
        val context = appContextLocked(appId)
        val expectedSha = normalizeExpectedSha(expectedSha256)
        validateExpectedRevision(expectedRevision)
        val source = resolvePathLocked(context.dir, from, allowRoot = false)
        val target = resolvePathLocked(context.dir, to, allowRoot = false)
        if (!source.file.exists()) throw fileNotFound(source.relative)
        val sourceIsDir = source.file.isDirectory
        if (expectedSha != null && sourceIsDir) {
            throw ApiErrors.badRequest(
                message = "expectedSha256 can only be used with a regular file source.",
                field = "expectedSha256",
                reason = "not_a_file",
            )
        }
        if (PathRules.isManifestPath(source.relative)) {
            throw fileConflict("manifest_protected", source.relative, context.meta, targetType = null)
        }
        val currentSha = if (sourceIsDir) null else sha256HexLocked(source.file)
        conflictIfNeeded(
            style = ConflictStyle.FILE,
            path = source.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = expectedSha,
            currentSha = currentSha,
            includeNullSha = false,
        )?.let { throw it }
        if (source.relative == target.relative) {
            return@withLock metadataLocked(context.dir, source.relative, source.file, context.meta.revision, appId)
        }
        if (sourceIsDir && target.relative.startsWith(source.relative + "/")) {
            throw ApiErrors.pathInvalid(target.relative, "target_inside_source")
        }
        if (PathRules.isManifestPath(target.relative)) {
            if (sourceIsDir) throw ApiErrors.pathInvalid(target.relative, "manifest_target_must_be_file")
        }
        if (target.file.exists()) {
            if (!overwrite) throw fileExists(target.relative, context.meta)
            val targetIsDir = target.file.isDirectory
            if (sourceIsDir && targetIsDir) {
                throw fileConflict(
                    "directory_overwrite_unsupported", target.relative, context.meta, targetType = "directory",
                )
            }
            if (sourceIsDir != targetIsDir) {
                throw fileConflict(
                    "target_type_mismatch",
                    target.relative,
                    context.meta,
                    targetType = if (targetIsDir) "directory" else "file",
                    sourceType = if (sourceIsDir) "directory" else "file",
                )
            }
        }
        var newLastValidName = context.meta.lastValidName
        if (PathRules.isManifestPath(target.relative)) {
            newLastValidName = ManifestValidator.validate(appId, source.file.readBytes()).name
        }
        maybeAutoSnapshotLocked(context)
        ensureParentDirectoriesLocked(context.dir, target, createParents = true, meta = context.meta)
        try {
            movePathLocked(source.file, target.file, replaceExisting = overwrite && !sourceIsDir)
        } catch (error: IOException) {
            throw ApiErrors.internalError("Unable to move the requested path. Check the source and target paths.")
        }
        val newMeta = context.meta.copy(
            revision = context.meta.revision + 1,
            updatedAtMs = clock(),
            lastValidName = newLastValidName,
        )
        persistMetaLocked(appId, newMeta)
        metadataLocked(context.dir, target.relative, target.file, newMeta.revision, appId)
    }

    fun copyFile(
        appId: String,
        from: String,
        to: String,
        recursive: Boolean = false,
        overwrite: Boolean = false,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): FileMetadata = lock.withLock {
        val context = appContextLocked(appId)
        val expectedSha = normalizeExpectedSha(expectedSha256)
        validateExpectedRevision(expectedRevision)
        val source = resolvePathLocked(context.dir, from, allowRoot = false)
        val target = resolvePathLocked(context.dir, to, allowRoot = false)
        if (!source.file.exists()) throw fileNotFound(source.relative)
        val sourceIsDir = source.file.isDirectory
        if (expectedSha != null && sourceIsDir) {
            throw ApiErrors.badRequest(
                message = "expectedSha256 can only be used with a regular file source.",
                field = "expectedSha256",
                reason = "not_a_file",
            )
        }
        val currentSha = if (sourceIsDir) null else sha256HexLocked(source.file)
        conflictIfNeeded(
            style = ConflictStyle.FILE,
            path = source.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = expectedSha,
            currentSha = currentSha,
            includeNullSha = false,
        )?.let { throw it }
        if (source.relative == target.relative) {
            return@withLock metadataLocked(context.dir, source.relative, source.file, context.meta.revision, appId)
        }
        if (sourceIsDir && target.relative.startsWith(source.relative + "/")) {
            throw ApiErrors.pathInvalid(target.relative, "target_inside_source")
        }
        if (PathRules.isManifestPath(target.relative) && sourceIsDir) {
            throw ApiErrors.pathInvalid(target.relative, "manifest_target_must_be_file")
        }
        if (target.file.exists()) {
            if (!overwrite) throw fileExists(target.relative, context.meta)
            val targetIsDir = target.file.isDirectory
            if (sourceIsDir && targetIsDir) {
                throw fileConflict(
                    "directory_overwrite_unsupported", target.relative, context.meta, targetType = "directory",
                )
            }
            if (sourceIsDir != targetIsDir) {
                throw fileConflict(
                    "target_type_mismatch",
                    target.relative,
                    context.meta,
                    targetType = if (targetIsDir) "directory" else "file",
                    sourceType = if (sourceIsDir) "directory" else "file",
                )
            }
        }

        var newLastValidName = context.meta.lastValidName
        if (sourceIsDir) {
            val sourceFiles = collectChildrenLocked(context.dir, source.file, recursive = true)
            if (!recursive && sourceFiles.isNotEmpty()) {
                throw ApiErrors.badRequest(
                    message = "Copying a non-empty directory requires recursive=true.",
                    field = "recursive",
                    reason = "recursive_required",
                    hint = "Set recursive=true to copy the whole directory, or copy individual files.",
                )
            }
            val bytesToCopy = sourceFiles.sumOf { it.length() }
            sourceFiles.firstOrNull { it.length() > limits.maxFileBytes }?.let {
                throw fileTooLarge(relativeTo(context.dir, it), it.length())
            }
            maybeAutoSnapshotLocked(context)
            val oldTargetSize = if (target.file.exists() && target.file.isFile) target.file.length() else 0L
            checkQuotaLocked(
                context,
                deltaBytes = bytesToCopy - oldTargetSize,
                requestedBytes = bytesToCopy,
            )
            ensureParentDirectoriesLocked(context.dir, target, createParents = true, meta = context.meta)
            val targetParent = target.file.parentFile
                ?: throw ApiErrors.internalError("Target directory has no parent.")
            val staging = Files.createTempDirectory(targetParent.toPath(), ".pg-tmp-copy-").toFile()
            try {
                val sourceChildren = collectChildrenLocked(context.dir, source.file, recursive = true)
                // Create directories first (including empty ones), then files; copy bytes without following symlinks.
                sourceChildren.filter { it.isDirectory }.forEach { dir ->
                    val rel = relativeTo(source.file, dir)
                    File(staging, rel).mkdirs()
                }
                sourceChildren.filter { it.isFile }.forEach { file ->
                    val rel = relativeTo(source.file, file)
                    val dest = File(staging, rel)
                    ensureLocalParent(dest)
                    file.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
                    dest.setLastModified(file.lastModified())
                }
                movePathLocked(staging, target.file, replaceExisting = false)
            } catch (error: Throwable) {
                if (staging.exists()) staging.deleteRecursively()
                throw error
            }
        } else {
            if (source.file.length() > limits.maxFileBytes) {
                throw fileTooLarge(source.relative, source.file.length())
            }
            val bytes = source.file.readBytes()
            if (PathRules.isManifestPath(target.relative)) {
                newLastValidName = ManifestValidator.validate(appId, bytes).name
            }
            maybeAutoSnapshotLocked(context)
            val oldTargetSize = if (target.file.exists() && target.file.isFile) target.file.length() else 0L
            checkQuotaLocked(
                context,
                deltaBytes = bytes.size.toLong() - oldTargetSize,
                requestedBytes = bytes.size.toLong(),
            )
            ensureParentDirectoriesLocked(context.dir, target, createParents = true, meta = context.meta)
            atomicWriteLocked(target.file, bytes)
        }
        val newMeta = context.meta.copy(
            revision = context.meta.revision + 1,
            updatedAtMs = clock(),
            lastValidName = newLastValidName,
        )
        persistMetaLocked(appId, newMeta)
        metadataLocked(context.dir, target.relative, target.file, newMeta.revision, appId)
    }

    fun deleteFile(
        appId: String,
        path: String,
        recursive: Boolean = false,
        expectedRevision: Long? = null,
        expectedSha256: String? = null,
    ): DeleteResult = lock.withLock {
        val context = appContextLocked(appId)
        val expectedSha = normalizeExpectedSha(expectedSha256)
        validateExpectedRevision(expectedRevision)
        val resolved = resolvePathLocked(context.dir, path, allowRoot = false)
        if (!resolved.file.exists()) throw fileNotFound(resolved.relative)
        if (PathRules.isManifestPath(resolved.relative)) {
            throw fileConflict("manifest_protected", resolved.relative, context.meta, targetType = null)
        }
        val isDir = resolved.file.isDirectory
        if (isDir && expectedSha != null) {
            throw ApiErrors.badRequest(
                message = "expectedSha256 can only be used with a regular file target.",
                field = "expectedSha256",
                reason = "not_a_file",
            )
        }
        val currentSha = if (isDir) null else sha256HexLocked(resolved.file)
        conflictIfNeeded(
            style = ConflictStyle.FILE,
            path = resolved.relative,
            meta = context.meta,
            expectedRevision = expectedRevision,
            expectedSha = expectedSha,
            currentSha = currentSha,
            includeNullSha = false,
        )?.let { throw it }
        val children = if (isDir) collectChildrenLocked(context.dir, resolved.file, recursive = true) else emptyList()
        if (isDir && !recursive && children.isNotEmpty()) {
            throw ApiException(
                status = 409,
                code = ErrorCode.DIRECTORY_NOT_EMPTY,
                message = "Directory '${resolved.relative}' is not empty.",
                hint = "Set recursive=true to delete the directory and its contents, or delete its children first.",
                details = buildJsonObject { put("path", resolved.relative) },
            )
        }
        maybeAutoSnapshotLocked(context)
        val deletedEntries = if (isDir) {
            if (!resolved.file.deleteRecursively()) throw ApiErrors.internalError("Unable to delete the directory.")
            1 + children.size
        } else {
            if (!resolved.file.delete()) throw ApiErrors.internalError("Unable to delete the file.")
            1
        }
        val newMeta = context.meta.copy(revision = context.meta.revision + 1, updatedAtMs = clock())
        persistMetaLocked(appId, newMeta)
        DeleteResult(
            path = resolved.relative,
            type = if (isDir) "directory" else "file",
            revision = newMeta.revision,
            deletedEntries = deletedEntries,
        )
    }

    // ---------------------------------------------------------------- app context / metadata

    private fun appContextLocked(appId: String): AppContext {
        if (!ApiContract.APP_ID_REGEX.matches(appId)) throw ApiErrors.appNotFound(appId)
        val dir = File(appsRoot, appId)
        if (!dir.isDirectory) throw ApiErrors.appNotFound(appId)
        return AppContext(appId, dir, readMetaLocked(appId, dir))
    }

    private fun readMetaLocked(appId: String, appDir: File): AppMeta {
        val file = metaFile(appId)
        val parsed = try {
            if (file.isFile) metaJson.decodeFromString(AppMeta.serializer(), file.readText(Charsets.UTF_8)) else null
        } catch (_: Throwable) {
            null
        }
        if (parsed != null && parsed.appId == appId && parsed.revision >= 1) return parsed
        val recovered = recoverMetaLocked(appId, appDir)
        try {
            persistMetaLocked(appId, recovered)
        } catch (_: IOException) {
            // Recovery still works in memory; a later successful mutation retries persistence.
        }
        return recovered
    }

    private fun recoverMetaLocked(appId: String, appDir: File): AppMeta {
        val files = collectChildrenLocked(appDir, appDir, recursive = true).filter { it.isFile }
        val now = now()
        val times = files.map { it.lastModified().takeIf { value -> value > 0 } ?: now }.toMutableList()
        appDir.lastModified().takeIf { it > 0 }?.let { times += it }
        val created = times.minOrNull() ?: now
        val updated = times.maxOrNull() ?: now
        var name: String? = null
        val manifestFile = File(appDir, "app.json")
        if (manifestFile.isFile) {
            try {
                name = ManifestValidator.validate(appId, manifestFile.readBytes()).name
            } catch (_: Throwable) {
                name = null
            }
        }
        return AppMeta(
            appId = appId,
            revision = 1,
            createdAtMs = created,
            updatedAtMs = updated,
            lastValidName = name,
        )
    }

    private fun persistMetaLocked(appId: String, meta: AppMeta) {
        metaRoot.mkdirs()
        val target = metaFile(appId)
        val temp = File.createTempFile(".pg-tmp-meta-", ".part", metaRoot)
        try {
            FileOutputStream(temp).use { output ->
                output.write(metaJson.encodeToString(AppMeta.serializer(), meta).toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            moveReplace(temp, target)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun metaFile(appId: String): File = File(metaRoot, "$appId.json")

    private fun readManifestOrNullLocked(appId: String, appDir: File): Manifest? {
        val file = File(appDir, "app.json")
        if (!file.isFile) return null
        return try {
            ManifestValidator.validate(appId, file.readBytes())
        } catch (_: ApiException) {
            null
        }
    }

    private fun readRequiredManifestLocked(appId: String, appDir: File): Manifest {
        val file = File(appDir, "app.json")
        if (!file.isFile) {
            throw ApiException(
                status = 422,
                code = ErrorCode.MANIFEST_INVALID,
                message = "App '$appId' has a missing app.json.",
                hint = "Rewrite a valid app.json with id '$appId' using the file API; the app needs repair.",
                details = buildJsonObject {
                    put("appId", appId)
                    put("path", "app.json")
                    put("reason", "missing_manifest")
                },
            )
        }
        return ManifestValidator.validate(appId, file.readBytes())
    }

    private fun appDetailLocked(context: AppContext, manifest: Manifest): AppDetail = AppDetail(
        appId = context.appId,
        manifest = manifest,
        revision = context.meta.revision,
        sizeBytes = appSizeLocked(context.dir),
        createdAt = isoTimestamp(context.meta.createdAtMs),
        updatedAt = isoTimestamp(context.meta.updatedAtMs),
        creationPrompt = context.meta.creationPrompt,
    )

    private fun normalizeCreationPrompt(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val invalidControl = trimmed.any { Character.isISOControl(it) && it != '\n' && it != '\t' }
        if (invalidControl) {
            throw ApiErrors.badRequest(
                message = "creationPrompt must not contain control characters other than newline and tab.",
                field = "creationPrompt",
                reason = "control_char",
                hint = "Pass the prompt as plain text (newlines/tabs allowed); it is stored as app metadata and never interpreted as code.",
            )
        }
        if (trimmed.codePointCount(0, trimmed.length) > ApiContract.MAX_CREATION_PROMPT_CHARS) {
            throw ApiErrors.badRequest(
                message = "creationPrompt must be at most ${ApiContract.MAX_CREATION_PROMPT_CHARS} Unicode code points.",
                field = "creationPrompt",
                reason = "too_long",
                hint = "Keep the creation prompt concise; summarize the task that created this app.",
            )
        }
        return trimmed
    }

    private fun appDirectoriesLocked(): List<File> =
        appsRoot.listFiles()?.filter { it.isDirectory && ApiContract.APP_ID_REGEX.matches(it.name) } ?: emptyList()

    private fun cleanupStaging() {
        appsRoot.listFiles()?.filter { it.name.startsWith(".pg-tmp-") }?.forEach { it.deleteRecursively() }
        metaRoot.listFiles()?.filter { it.name.startsWith(".pg-tmp-") }?.forEach { it.delete() }
        snapshotsRoot.listFiles()?.filter { it.name.startsWith(".pg-tmp-") }?.forEach { it.deleteRecursively() }
        trashRoot.listFiles()?.filter { it.name.startsWith(".pg-tmp-") }?.forEach { it.deleteRecursively() }
    }

    private fun generateUniqueAppIdLocked(name: String): String {
        val slug = buildString {
            name.lowercase().forEach { ch ->
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> append(ch)
                    ch == ' ' || ch == '-' || ch == '_' -> append('-')
                    else -> Unit
                }
            }
        }.trim('-').take(24).trimEnd('-')
        var prefix = slug
        if (prefix.isEmpty()) prefix = "app"
        if (!prefix[0].isLetter()) prefix = "app-$prefix"
        prefix = prefix.take(24).trimEnd('-')
        if (prefix.isEmpty()) prefix = "app"
        val trashedIds = trashedAppIdsLocked()
        repeat(200) {
            val suffix = idSuffix()
            val candidate = "$prefix-$suffix"
            if (ApiContract.APP_ID_REGEX.matches(candidate) && !File(appsRoot, candidate).exists() &&
                !metaFile(candidate).exists() && candidate !in trashedIds
            ) {
                return candidate
            }
        }
        throw ApiErrors.internalError("Unable to allocate a unique app id; retry the request.")
    }

    private fun appSizeLocked(appDir: File): Long =
        collectChildrenLocked(appDir, appDir, recursive = true).filter { it.isFile }.sumOf { it.length() }

    private fun treeBytesLocked(root: File): Long =
        if (!root.isDirectory) 0L
        else collectChildrenLocked(root, root, recursive = true).filter { it.isFile }.sumOf { it.length() }

    private fun workspaceBytesLocked(): Long =
        appDirectoriesLocked().sumOf { appSizeLocked(it) } + treeBytesLocked(snapshotsRoot) + treeBytesLocked(trashRoot)

    // ---------------------------------------------------------------- path resolution and file helpers

    private fun resolvePathLocked(appDir: File, rawPath: String?, allowRoot: Boolean): ResolvedPath {
        return when (val parsed = PathRules.validate(rawPath, allowRoot)) {
            is PathRules.Parsed.Invalid -> throw ApiErrors.pathInvalid(rawPath ?: "", parsed.reason, parsed.message)
            is PathRules.Parsed.Valid -> {
                val canonicalRoot = try {
                    appDir.canonicalFile
                } catch (_: IOException) {
                    throw ApiErrors.pathInvalid(rawPath ?: "", "unresolvable", "App directory is unavailable.")
                }
                var current = appDir
                for (segment in parsed.segments) {
                    current = File(current, segment)
                    val currentPath = current.toPath()
                    if (Files.isSymbolicLink(currentPath)) {
                        throw ApiErrors.pathInvalid(parsed.relative, "symlink", "Symbolic links are not followed.")
                    }
                }
                val canonicalTarget = try {
                    current.canonicalFile
                } catch (_: IOException) {
                    throw ApiErrors.pathInvalid(parsed.relative, "unresolvable", "Path cannot be resolved.")
                }
                if (canonicalTarget != canonicalRoot &&
                    !canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)
                ) {
                    throw ApiErrors.pathInvalid(parsed.relative, "traversal", "Path escapes the app directory.")
                }
                ResolvedPath(parsed.relative, parsed.segments, current)
            }
        }
    }

    private fun ensureParentDirectoriesLocked(
        appDir: File,
        resolved: ResolvedPath,
        createParents: Boolean,
        meta: AppMeta,
    ) {
        if (resolved.segments.size <= 1) return
        var current = appDir
        for (index in 0 until resolved.segments.size - 1) {
            current = File(current, resolved.segments[index])
            if (Files.isSymbolicLink(current.toPath())) {
                throw ApiErrors.pathInvalid(resolved.relative, "symlink", "Symbolic links are not followed.")
            }
            if (current.exists()) {
                if (!current.isDirectory) {
                    throw fileConflict(
                        "parent_not_directory", resolved.relative, meta, targetType = "directory",
                    )
                }
            } else {
                if (!createParents) {
                    throw ApiException(
                        status = 404,
                        code = ErrorCode.FILE_NOT_FOUND,
                        message = "Parent directory for '${resolved.relative}' does not exist.",
                        hint = "Create parent directories first or set createParents=true.",
                        details = buildJsonObject {
                            put("path", resolved.relative)
                            put("reason", "parent_missing")
                        },
                    )
                }
                if (!current.mkdir()) {
                    if (!current.isDirectory) throw ApiErrors.internalError("Unable to create a parent directory.")
                }
            }
        }
    }

    private fun ensureDirectoryChainLocked(appDir: File, resolved: ResolvedPath, meta: AppMeta) {
        var current = appDir
        for (segment in resolved.segments) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw ApiErrors.pathInvalid(resolved.relative, "symlink", "Symbolic links are not followed.")
            }
            if (current.exists()) {
                if (!current.isDirectory) {
                    if (current == resolved.file) {
                        throw fileConflict("target_is_file", resolved.relative, meta, targetType = "file")
                    }
                    throw fileConflict("parent_not_directory", resolved.relative, meta, targetType = "directory")
                }
            } else if (!current.mkdir() && !current.isDirectory) {
                throw ApiErrors.internalError("Unable to create directory '${resolved.relative}'.")
            }
        }
    }

    private fun ensureLocalParent(file: File) {
        val parent = file.parentFile ?: throw IOException("No parent directory")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("Cannot create parent directory")
    }

    private fun atomicWriteLocked(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw ApiErrors.internalError("No parent directory for file.")
        ensureLocalParent(target)
        val temp = File.createTempFile(".pg-tmp-", ".part", parent)
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            moveReplace(temp, target)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun moveReplace(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun movePathLocked(source: File, target: File, replaceExisting: Boolean) {
        val options = mutableListOf(StandardCopyOption.ATOMIC_MOVE)
        if (replaceExisting) options += StandardCopyOption.REPLACE_EXISTING
        try {
            Files.move(source.toPath(), target.toPath(), *options.toTypedArray())
        } catch (_: AtomicMoveNotSupportedException) {
            val fallback = mutableListOf<StandardCopyOption>()
            if (replaceExisting) fallback += StandardCopyOption.REPLACE_EXISTING
            Files.move(source.toPath(), target.toPath(), *fallback.toTypedArray())
        }
    }

    /** All direct/recursive children, skipping temp files and symlinks; sorted by app-relative path. */
    private fun collectChildrenLocked(appDir: File, startDir: File, recursive: Boolean): List<File> {
        val result = mutableListOf<File>()
        fun visit(dir: File) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (child.name.startsWith(".pg-tmp-")) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                result += child
                if (recursive && child.isDirectory) visit(child)
            }
        }
        if (recursive) visit(startDir) else {
            startDir.listFiles()?.sortedBy { it.name }?.forEach { child ->
                if (!child.name.startsWith(".pg-tmp-") && !Files.isSymbolicLink(child.toPath())) result += child
            }
        }
        return result.sortedBy { relativeTo(appDir, it) }
    }

    private fun relativeTo(root: File, file: File): String = file.relativeTo(root).invariantSeparatorsPath

    private fun fileEntryLocked(appDir: File, file: File): FileEntry {
        val isDirectory = file.isDirectory
        return FileEntry(
            path = relativeTo(appDir, file),
            name = file.name,
            type = if (isDirectory) "directory" else "file",
            sizeBytes = if (isDirectory) 0L else file.length(),
            modifiedAt = isoTimestamp(file.lastModified()),
            sha256 = if (isDirectory) null else sha256HexLocked(file),
        )
    }

    private fun metadataLocked(
        appDir: File,
        relativePath: String,
        file: File,
        revision: Long,
        appId: String,
    ): FileMetadata {
        val isDirectory = file.isDirectory
        return FileMetadata(
            path = relativePath,
            name = file.name.ifEmpty { appId },
            type = if (isDirectory) "directory" else "file",
            sizeBytes = if (isDirectory) 0L else file.length(),
            revision = revision,
            modifiedAt = isoTimestamp(file.lastModified()),
            sha256 = if (isDirectory) null else sha256HexLocked(file),
        )
    }

    private fun sha256HexLocked(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    private fun countMatches(text: String, oldText: String): Int {
        var count = 0
        var index = 0
        while (true) {
            val found = text.indexOf(oldText, index)
            if (found < 0) break
            count += 1
            index = found + oldText.length
        }
        return count
    }

    // ---------------------------------------------------------------- errors / conditions

    private fun normalizeExpectedSha(value: String?): String? {
        if (value == null) return null
        if (!shaRegex.matches(value)) {
            throw ApiErrors.badRequest(
                message = "expectedSha256 must be exactly 64 hexadecimal characters.",
                field = "expectedSha256",
                reason = "invalid_format",
            )
        }
        return value.lowercase()
    }

    private fun validateExpectedRevision(value: Long?) {
        if (value != null && value < 0) {
            throw ApiErrors.badRequest(
                message = "expectedRevision must be a non-negative integer.",
                field = "expectedRevision",
                reason = "invalid_value",
            )
        }
    }

    private fun conflictIfNeeded(
        style: ConflictStyle,
        path: String,
        meta: AppMeta,
        expectedRevision: Long?,
        expectedSha: String?,
        currentSha: String?,
        includeNullSha: Boolean,
        matches: Int? = null,
    ): ApiException? {
        if (expectedRevision != null && expectedRevision != meta.revision) {
            return conflictException(
                style, "revision_mismatch", path, meta, expectedRevision, expectedSha, currentSha, matches, includeNullSha,
            )
        }
        if (expectedSha != null && expectedSha != currentSha) {
            return conflictException(
                style, "sha256_mismatch", path, meta, expectedRevision, expectedSha, currentSha, matches, includeNullSha,
            )
        }
        return null
    }

    private fun conflictException(
        style: ConflictStyle,
        reason: String,
        path: String,
        meta: AppMeta,
        expectedRevision: Long?,
        expectedSha: String?,
        currentSha: String?,
        matches: Int? = null,
        includeNullSha: Boolean = false,
    ): ApiException {
        val details = buildJsonObject {
            put("path", path)
            put("reason", reason)
            put("revision", meta.revision)
            if (expectedRevision != null) put("expectedRevision", expectedRevision)
            if (expectedSha != null) put("expectedSha256", expectedSha)
            if (currentSha != null) put("sha256", currentSha) else if (includeNullSha) put("sha256", JsonNull)
            if (matches != null) put("matches", matches)
        }
        val hint = when (reason) {
            "revision_mismatch" -> "Read current metadata (GET /files/stat or GET /files) and retry with the latest revision."
            "sha256_mismatch" -> "Read the current file metadata/content and retry with the latest sha256."
            "old_text_not_found" -> "Read the file again; oldText must match exactly once in the current UTF-8 text."
            "old_text_multiple_matches" -> "Provide more surrounding text so oldText matches once, or set replaceAll=true."
            else -> "Re-read current metadata and retry with conditions matching the current state."
        }
        val code = if (style == ConflictStyle.PATCH) ErrorCode.PATCH_CONFLICT else ErrorCode.FILE_CONFLICT
        val message = when (style) {
            ConflictStyle.PATCH -> "Patch conflict on '$path' ($reason)."
            ConflictStyle.FILE -> "File conflict on '$path' ($reason)."
        }
        return ApiException(409, code, message, hint, details)
    }

    private fun fileConflict(
        reason: String,
        path: String,
        meta: AppMeta,
        targetType: String? = null,
        sourceType: String? = null,
    ): ApiException {
        val details = buildJsonObject {
            put("path", path)
            put("reason", reason)
            put("revision", meta.revision)
            if (targetType != null) put("targetType", targetType)
            if (sourceType != null) put("sourceType", sourceType)
        }
        val hint = when (reason) {
            "target_is_directory" -> "Use a file path, or remove/replace the directory first."
            "target_is_file" -> "Choose a different directory path or remove the file first."
            "parent_not_directory" -> "Use a path whose parent components are directories."
            "target_type_mismatch" -> "Source and target types must both be regular files when overwriting."
            "directory_overwrite_unsupported" -> "Phase 1 does not overwrite directories; delete the target or choose a new path."
            "manifest_protected" -> "app.json cannot be deleted or moved through the file API; rewrite it instead."
            else -> "Re-read the current workspace state and retry with a valid path."
        }
        return ApiException(409, ErrorCode.FILE_CONFLICT, "File conflict on '$path' ($reason).", hint, details)
    }

    private fun fileExists(path: String, meta: AppMeta): ApiException = ApiException(
        status = 409,
        code = ErrorCode.FILE_EXISTS,
        message = "Target '$path' already exists.",
        hint = "Use a different path or set overwrite=true (regular files only).",
        details = buildJsonObject {
            put("path", path)
            put("reason", "target_exists")
            put("revision", meta.revision)
        },
    )

    private fun fileNotFound(path: String): ApiException {
        val display = path.ifEmpty { "/" }
        return ApiErrors.fileNotFound(display)
    }

    private fun fileTooLarge(path: String, sizeBytes: Long): ApiException = ApiException(
        status = 413,
        code = ErrorCode.FILE_TOO_LARGE,
        message = "File '$path' exceeds the maximum size of ${limits.maxFileBytes} bytes.",
        hint = "Reduce the file size below ${limits.maxFileBytes} bytes (32 MiB) and retry.",
        details = buildJsonObject {
            put("path", path)
            put("maxBytes", limits.maxFileBytes)
            put("sizeBytes", sizeBytes)
        },
    )

    private fun checkQuotaLocked(context: AppContext, deltaBytes: Long, requestedBytes: Long) {
        if (deltaBytes <= 0) return
        val appBytes = appSizeLocked(context.dir)
        if (appBytes + deltaBytes > limits.maxAppBytes) {
            throw quotaExceeded("app", appBytes, limits.maxAppBytes, requestedBytes)
        }
        val workspaceBytes = workspaceBytesLocked()
        if (workspaceBytes + deltaBytes > limits.maxWorkspaceBytes) {
            throw quotaExceeded("workspace", workspaceBytes, limits.maxWorkspaceBytes, requestedBytes)
        }
    }

    private fun quotaExceeded(scope: String, usedBytes: Long, limitBytes: Long, requestedBytes: Long): ApiException =
        ApiException(
            status = 409,
            code = ErrorCode.QUOTA_EXCEEDED,
            message = "The $scope quota would be exceeded.",
            hint = "Delete unused files or apps to free space, then retry.",
            details = buildJsonObject {
                put("scope", scope)
                put("usedBytes", usedBytes)
                put("limitBytes", limitBytes)
                put("requestedBytes", requestedBytes)
            },
        )

    private fun unknownTemplate(templateId: String): ApiException = ApiErrors.badRequest(
        message = "Unknown template '$templateId'.",
        field = "template",
        reason = "unknown_value",
        hint = "Use one of the templates from GET /api/v1/templates.",
        details = buildJsonObject {
            putJsonArray("allowed") { ApiContract.TEMPLATE_IDS.forEach { add(it) } }
        },
    )

    private fun isoTimestamp(epochMs: Long): String {
        val safe = if (epochMs > 0) epochMs else clock()
        return Instant.ofEpochMilli(safe).truncatedTo(ChronoUnit.SECONDS).toString()
    }

    private fun now(): Long = clock()

    companion object {
        const val MAX_ICON_BYTES = 512 * 1024L
        const val SNAPSHOT_AUTO_INTERVAL_MS = 5L * 60 * 1000
        const val SNAPSHOT_MAX_AUTOMATIC = 20
        const val SNAPSHOT_LABEL_MAX_LENGTH = 80
        const val TRASH_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        const val FILE_SEARCH_QUERY_MAX_LENGTH = 128
        const val FILE_SEARCH_MAX_RESULTS = 100
        private val random = SecureRandom()
        private const val SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
        private val SNAPSHOT_OR_TRASH_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

        private fun randomSuffix(): String = buildString {
            repeat(4) { append(SUFFIX_ALPHABET[random.nextInt(SUFFIX_ALPHABET.length)]) }
        }

        private fun randomToken(length: Int): String = buildString {
            repeat(length) { append(SUFFIX_ALPHABET[random.nextInt(SUFFIX_ALPHABET.length)]) }
        }
    }
}
