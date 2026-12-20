package com.aiplayground.host.runtime

data class LogQueryResult(
    val events: List<RuntimeLogEvent>,
    val nextCursor: Long,
    val truncated: Boolean,
)

/**
 * Per-session in-memory log buffer: 1000 events max, 8 KiB per text/parameter,
 * 200 events/second flood control with a merged dropped-summary event.
 */
class RuntimeLogBuffer(
    private val maxEvents: Int = MAX_EVENTS,
    private val maxEntryBytes: Int = MAX_ENTRY_BYTES,
    private val maxEventsPerSecond: Int = MAX_EVENTS_PER_SECOND,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val events = ArrayDeque<RuntimeLogEvent>()
    private var nextSeq: Long = 1
    private var windowSecond: Long = -1
    private var windowCount: Int = 0
    private var droppedPending: Long = 0
    private var totalDropped: Long = 0

    fun add(
        type: String,
        message: String,
        level: String? = null,
        source: String? = null,
        stack: String? = null,
    ) {
        val now = clock()
        synchronized(lock) {
            val second = now / 1000L
            if (second != windowSecond) {
                maybeEmitDroppedSummaryLocked(now)
                windowSecond = second
                windowCount = 0
            }
            if (windowCount >= maxEventsPerSecond) {
                droppedPending += 1
                totalDropped += 1
                return
            }
            windowCount += 1
            appendLocked(
                RuntimeLogEvent(
                    seq = nextSeq++,
                    ts = now,
                    type = type,
                    message = truncate(message),
                    level = level,
                    source = source?.let(::truncate),
                    stack = stack?.let(::truncate),
                ),
            )
        }
    }

    fun size(): Int = synchronized(lock) { events.size }

    fun totalDropped(): Long = synchronized(lock) { totalDropped }

    fun snapshot(): List<RuntimeLogEvent> {
        val now = clock()
        return synchronized(lock) {
            maybeEmitDroppedSummaryLocked(now)
            events.toList()
        }
    }

    fun query(after: Long, limit: Int): LogQueryResult {
        val list = snapshot()
        val filtered = list.filter { it.seq > after }
        val page = filtered.take(limit)
        return LogQueryResult(
            events = page,
            nextCursor = page.lastOrNull()?.seq ?: after,
            truncated = filtered.size > limit,
        )
    }

    private fun maybeEmitDroppedSummaryLocked(nowMs: Long) {
        if (droppedPending <= 0) return
        val count = droppedPending
        droppedPending = 0
        appendLocked(
            RuntimeLogEvent(
                seq = nextSeq++,
                ts = nowMs,
                type = "runtime",
                message = "Dropped $count log event(s) because the per-second log limit was exceeded.",
                level = "warn",
                dropped = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            ),
        )
    }

    private fun appendLocked(event: RuntimeLogEvent) {
        while (events.size >= maxEvents) events.removeFirst()
        events.addLast(event)
    }

    private fun truncate(value: String): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxEntryBytes) return value
        var bytes = 0
        val builder = StringBuilder()
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val chunk = String(Character.toChars(codePoint))
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (bytes + chunkBytes > maxEntryBytes - 3) break
            builder.append(chunk)
            bytes += chunkBytes
            index += Character.charCount(codePoint)
        }
        builder.append("...")
        return builder.toString()
    }

    companion object {
        const val MAX_EVENTS = 1000
        const val MAX_ENTRY_BYTES = 8 * 1024
        const val MAX_EVENTS_PER_SECOND = 200
    }
}
