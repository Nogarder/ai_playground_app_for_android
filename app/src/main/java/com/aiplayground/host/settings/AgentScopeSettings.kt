package com.aiplayground.host.settings

import android.content.Context
import com.aiplayground.host.core.ApiContract

/**
 * User-controlled limits for what the connected Agent may do with user apps.
 * Defaults keep the historical full-access behavior so existing connections do
 * not break until the user deliberately changes a switch.
 *
 * `allowedAppIds` is only consulted when `viewAllApps == false`.
 * `exemptEditableAppIds` records apps created by the Agent while
 * `allowModifyExistingApps == false`; those newly-created apps stay editable
 * and deletable by the Agent (apps that already existed stay read-only).
 */
data class AgentScopeSettings(
    val viewAllApps: Boolean = true,
    val allowedAppIds: Set<String> = emptySet(),
    val allowCreateApps: Boolean = true,
    val allowModifyExistingApps: Boolean = true,
    val allowRunApps: Boolean = true,
    val exemptEditableAppIds: Set<String> = emptySet(),
) {
    fun normalized(): AgentScopeSettings {
        val validAllowed = allowedAppIds.filterTo(linkedSetOf()) { ApiContract.APP_ID_REGEX.matches(it) }
        val validExempt = exemptEditableAppIds.filterTo(linkedSetOf()) { ApiContract.APP_ID_REGEX.matches(it) }
        return copy(
            allowedAppIds = validAllowed,
            exemptEditableAppIds = if (allowModifyExistingApps) emptySet() else validExempt,
        )
    }

    fun canView(appId: String): Boolean = viewAllApps || appId in allowedAppIds

    fun canModify(appId: String): Boolean = allowModifyExistingApps || appId in exemptEditableAppIds
}

/** Read/update surface shared by the settings UI, HTTP API and JVM tests. */
interface AgentScopeAccess {
    fun current(): AgentScopeSettings

    fun update(transform: (AgentScopeSettings) -> AgentScopeSettings): AgentScopeSettings
}

/** Thread-safe in-memory implementation used by JVM tests and as the default API fallback. */
class InMemoryAgentScopeAccess(initial: AgentScopeSettings = AgentScopeSettings()) : AgentScopeAccess {
    private val lock = Any()
    private var value = initial.normalized()

    override fun current(): AgentScopeSettings = synchronized(lock) { value }

    override fun update(transform: (AgentScopeSettings) -> AgentScopeSettings): AgentScopeSettings =
        synchronized(lock) {
            value = transform(value).normalized()
            value
        }
}

/** Persistent Android preferences-backed store. */
class AgentScopeStore(context: Context) : AgentScopeAccess {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun current(): AgentScopeSettings = synchronized(lock) { loadLocked() }

    override fun update(transform: (AgentScopeSettings) -> AgentScopeSettings): AgentScopeSettings =
        synchronized(lock) {
            val next = transform(loadLocked()).normalized()
            prefs.edit()
                .putBoolean(KEY_VIEW_ALL, next.viewAllApps)
                .putStringSet(KEY_ALLOWED, next.allowedAppIds.toSet())
                .putBoolean(KEY_CREATE, next.allowCreateApps)
                .putBoolean(KEY_MODIFY, next.allowModifyExistingApps)
                .putBoolean(KEY_RUN, next.allowRunApps)
                .putStringSet(KEY_EXEMPT, next.exemptEditableAppIds.toSet())
                .apply()
            next
        }

    private fun loadLocked(): AgentScopeSettings = AgentScopeSettings(
        viewAllApps = prefs.getBoolean(KEY_VIEW_ALL, true),
        allowedAppIds = prefs.getStringSet(KEY_ALLOWED, emptySet()).orEmpty().toSet(),
        allowCreateApps = prefs.getBoolean(KEY_CREATE, true),
        allowModifyExistingApps = prefs.getBoolean(KEY_MODIFY, true),
        allowRunApps = prefs.getBoolean(KEY_RUN, true),
        exemptEditableAppIds = prefs.getStringSet(KEY_EXEMPT, emptySet()).orEmpty().toSet(),
    ).normalized()

    private companion object {
        const val PREFS = "pg_agent_scope"
        const val KEY_VIEW_ALL = "view_all_apps"
        const val KEY_ALLOWED = "allowed_app_ids"
        const val KEY_CREATE = "allow_create_apps"
        const val KEY_MODIFY = "allow_modify_existing_apps"
        const val KEY_RUN = "allow_run_apps"
        const val KEY_EXEMPT = "exempt_editable_app_ids"
    }
}
