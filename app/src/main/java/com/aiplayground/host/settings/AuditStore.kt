package com.aiplayground.host.settings

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class AuditEvent(
    val ts: Long,
    val type: String,
    val detail: String = "",
)

/**
 * Local audit trail (non-secret events only). Callers must never pass long keys,
 * verification codes, raw tickets, prompts or full request bodies in detail.
 */
class AuditStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun record(type: String, detail: String = "", nowMs: Long = System.currentTimeMillis()) {
        val safeDetail = detail.filterNot { Character.isISOControl(it) }.take(MAX_DETAIL_LENGTH)
        val events = (loadLocked() + AuditEvent(nowMs, type.take(64), safeDetail)).takeLast(MAX_EVENTS)
        prefs.edit()
            .putString(KEY_EVENTS, json.encodeToString(ListSerializer(AuditEvent.serializer()), events))
            .apply()
    }

    @Synchronized
    fun recent(limit: Int = 50): List<AuditEvent> = loadLocked().takeLast(limit.coerceIn(1, MAX_EVENTS))

    private fun loadLocked(): List<AuditEvent> {
        val raw = prefs.getString(KEY_EVENTS, null) ?: return emptyList()
        return try {
            json.decodeFromString(ListSerializer(AuditEvent.serializer()), raw)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private companion object {
        const val PREFS = "pg_host_audit"
        const val KEY_EVENTS = "events"
        const val MAX_EVENTS = 200
        const val MAX_DETAIL_LENGTH = 160
    }
}
