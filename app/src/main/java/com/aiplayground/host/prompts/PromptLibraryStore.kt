package com.aiplayground.host.prompts

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One saved prompt document in the local prompt library (not exposed through the HTTP API). */
@Serializable
data class PromptDocument(
    val id: String,
    val title: String,
    val content: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/**
 * Local prompt library: a small text-editor document store with default app
 * prompt templates. Persisted as an atomic JSON file under the app's private
 * files directory so it works without Android dependencies and can be unit
 * tested on the JVM. Defaults are seeded only when no library file exists;
 * deleting them does not silently recreate them unless the user taps restore.
 */
class PromptLibraryStore(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private var cache: MutableList<PromptDocument>? = null

    fun list(): List<PromptDocument> = synchronized(lock) {
        docsLocked().sortedWith(compareByDescending<PromptDocument> { it.updatedAtMs }.thenBy { it.id })
            .map { it.copy() }
    }

    fun get(id: String): PromptDocument? = synchronized(lock) {
        docsLocked().firstOrNull { it.id == id }?.copy()
    }

    /** Creates a new document. Null/blank title auto-assigns "未命名提示词 N". */
    fun create(title: String? = null, content: String = ""): PromptDocument = synchronized(lock) {
        val docs = docsLocked()
        val now = clock()
        val normalizedContent = normalizeContent(content)
        val finalTitle = if (title.isNullOrBlank()) {
            uniqueTitleLocked(docs, "未命名提示词")
        } else {
            validateTitleLocked(docs, title, excludingId = null)
        }
        val doc = PromptDocument(
            id = newIdLocked(docs),
            title = finalTitle,
            content = normalizedContent,
            createdAtMs = now,
            updatedAtMs = now,
        )
        docs.add(doc)
        persistLocked(docs)
        doc.copy()
    }

    fun update(id: String, title: String, content: String): PromptDocument = synchronized(lock) {
        val docs = docsLocked()
        val index = docs.indexOfFirst { it.id == id }
        require(index >= 0) { "提示词不存在或已被删除。" }
        val existing = docs[index]
        val normalizedTitle = validateTitleLocked(docs, title, excludingId = id)
        val normalizedContent = normalizeContent(content)
        val updated = existing.copy(
            title = normalizedTitle,
            content = normalizedContent,
            updatedAtMs = maxOf(clock(), existing.updatedAtMs),
        )
        docs[index] = updated
        persistLocked(docs)
        updated.copy()
    }

    fun rename(id: String, newTitle: String): PromptDocument = synchronized(lock) {
        val existing = docsLocked().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("提示词不存在或已被删除。")
        updateLocked(id, newTitle, existing.content)
    }

    fun duplicate(id: String): PromptDocument = synchronized(lock) {
        val docs = docsLocked()
        val source = docs.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("提示词不存在或已被删除。")
        val now = clock()
        val copy = PromptDocument(
            id = newIdLocked(docs),
            title = uniqueTitleLocked(docs, "${source.title} 副本"),
            content = source.content,
            createdAtMs = now,
            updatedAtMs = now,
        )
        docs.add(copy)
        persistLocked(docs)
        copy.copy()
    }

    /**
     * Duplicates several selected prompts as new documents. All ids are
     * validated before any copy is added, and every copy gets a unique
     * "<title> 副本" title (with a numeric suffix if that title is taken).
     */
    fun duplicateAll(ids: Collection<String>): List<PromptDocument> = synchronized(lock) {
        val targetIds = ids.distinct()
        if (targetIds.isEmpty()) return emptyList()
        val docs = docsLocked()
        val sources = targetIds.map { id ->
            docs.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("提示词不存在或已被删除。")
        }
        val now = clock()
        val copies = sources.map { source ->
            val copy = PromptDocument(
                id = newIdLocked(docs),
                title = uniqueTitleLocked(docs, "${source.title} 副本"),
                content = source.content,
                createdAtMs = now,
                updatedAtMs = now,
            )
            docs.add(copy)
            copy.copy()
        }
        persistLocked(docs)
        copies
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val docs = docsLocked()
        val removed = docs.removeAll { it.id == id }
        if (removed) persistLocked(docs)
        removed
    }

    /** Deletes all selected ids in one persisted operation and returns how many existed. */
    fun deleteAll(ids: Collection<String>): Int = synchronized(lock) {
        if (ids.isEmpty()) return 0
        val docs = docsLocked()
        val targets = ids.toSet()
        val before = docs.size
        docs.removeAll { it.id in targets }
        val removed = before - docs.size
        if (removed > 0) persistLocked(docs)
        removed
    }

    /**
     * Re-adds any missing built-in templates (matched by fixed id) without
     * touching user documents. Titles are de-duplicated if a user document
     * already uses the same title.
     */
    fun restoreDefaults(): List<PromptDocument> = synchronized(lock) {
        val docs = docsLocked()
        val existingIds = docs.map { it.id }.toSet()
        val now = clock()
        for (default in DEFAULT_PROMPTS) {
            if (default.id in existingIds) continue
            val title = uniqueTitleLocked(docs, default.title)
            docs.add(
                PromptDocument(
                    id = default.id,
                    title = title,
                    content = default.content,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
        }
        persistLocked(docs)
        docs.sortedWith(compareByDescending<PromptDocument> { it.updatedAtMs }.thenBy { it.id }).map { it.copy() }
    }

    private fun updateLocked(id: String, title: String, content: String): PromptDocument {
        val docs = docsLocked()
        val index = docs.indexOfFirst { it.id == id }
        require(index >= 0) { "提示词不存在或已被删除。" }
        val existing = docs[index]
        val updated = existing.copy(
            title = validateTitleLocked(docs, title, excludingId = id),
            content = normalizeContent(content),
            updatedAtMs = maxOf(clock(), existing.updatedAtMs),
        )
        docs[index] = updated
        persistLocked(docs)
        return updated.copy()
    }

    private fun docsLocked(): MutableList<PromptDocument> {
        cache?.let { return it }
        val loaded: MutableList<PromptDocument>? = if (file.isFile) {
            runCatching {
                val text = file.readText(Charsets.UTF_8)
                json.decodeFromString<List<PromptDocument>>(text).toMutableList()
            }.getOrNull()
        } else null
        if (loaded != null) {
            cache = loaded
            return loaded
        }
        val now = clock()
        val seeded = DEFAULT_PROMPTS.map { template ->
            PromptDocument(
                id = template.id,
                title = template.title,
                content = template.content,
                createdAtMs = now,
                updatedAtMs = now,
            )
        }.toMutableList()
        cache = seeded
        persistLocked(seeded)
        return seeded
    }

    private fun persistLocked(docs: List<PromptDocument>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val encoded = json.encodeToString(docs)
        val temp = File(parent ?: File("."), file.name + ".tmp-" + randomSuffix())
        try {
            temp.writeText(encoded, Charsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun normalizeContent(content: String): String {
        require(!content.contains('\u0000')) { "提示词内容不能包含空字符。" }
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        require(normalized.codePointCount(0, normalized.length) <= MAX_CONTENT_CHARS) {
            "提示词内容最多 $MAX_CONTENT_CHARS 个字符。"
        }
        return normalized
    }

    private fun validateTitleLocked(docs: List<PromptDocument>, raw: String, excludingId: String?): String {
        val title = raw.trim()
        require(title.isNotEmpty()) { "提示词标题不能为空。" }
        require(title.codePointCount(0, title.length) <= MAX_TITLE_CHARS) { "提示词标题最多 $MAX_TITLE_CHARS 个字符。" }
        require(title.none { Character.isISOControl(it) }) { "提示词标题不能包含控制字符。" }
        require(docs.none { it.id != excludingId && it.title.equals(title, ignoreCase = true) }) {
            "已有同名提示词“$title”，请换一个标题。"
        }
        return title
    }

    private fun uniqueTitleLocked(docs: List<PromptDocument>, base: String): String {
        val trimmed = base.trim().ifEmpty { "未命名提示词" }.take(MAX_TITLE_CHARS - 6)
        if (docs.none { it.title.equals(trimmed, ignoreCase = true) }) return trimmed
        var n = 2
        while (true) {
            val candidate = "$trimmed $n".take(MAX_TITLE_CHARS)
            if (docs.none { it.title.equals(candidate, ignoreCase = true) }) return candidate
            n += 1
        }
    }

    private fun newIdLocked(docs: List<PromptDocument>): String {
        repeat(20) {
            val id = "pr-" + UUID.randomUUID().toString().replace("-", "").take(12)
            if (docs.none { it.id == id }) return id
        }
        return "pr-" + clock().toString(36) + randomSuffix()
    }

    private fun randomSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    private data class PromptTemplate(val id: String, val title: String, val content: String)

    companion object {
        const val MAX_TITLE_CHARS = 60
        const val MAX_CONTENT_CHARS = 20_000
        const val FILE_NAME = "prompt-library.json"

        /** Built-in starter templates; content is editable/deletable like any document. */
        val DEFAULT_PROMPTS: List<PromptDocument> = listOf(
            PromptTemplate(
                "default-1-pelican",
                "鹈鹕骑自行车",
                "创建一个应用，内容是鹈鹕骑自行车。",
            ),
            PromptTemplate(
                "default-2-space-shooter",
                "3D 太空射击游戏",
                "创建一个 3D 太空射击小游戏：控制飞船躲避并击落敌人，支持得分、生命值和重新开始。",
            ),
            PromptTemplate(
                "default-3-pomodoro",
                "番茄钟专注计时器",
                "创建一个番茄钟专注计时器应用，支持开始、暂停、重置，25 分钟专注与 5 分钟休息循环，并在结束时给出提示。",
            ),
            PromptTemplate(
                "default-4-todo",
                "待办清单",
                "创建一个待办清单应用，支持添加、完成、删除任务，按分类筛选，并把数据保存在本地。",
            ),
            PromptTemplate(
                "default-5-ledger",
                "个人记账本",
                "创建一个个人记账本应用，支持记录收入与支出、按分类统计本月情况，并把数据保存在本地。",
            ),
        ).mapIndexed { index, template ->
            PromptDocument(
                id = template.id,
                title = template.title,
                content = template.content,
                createdAtMs = index.toLong(),
                updatedAtMs = index.toLong(),
            )
        }
    }
}
