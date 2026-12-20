package com.aiplayground.host.runtime

import android.content.Context

enum class CapabilityConsent {
    UNKNOWN,
    GRANTED,
    DENIED,
}

/**
 * Per-app user consent for sensitive capabilities (currently camera). This is
 * separate from the manifest declaration and from Android runtime permissions.
 * Values persist across connections but never hold keys or secrets.
 */
class AppPermissionsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(appId: String, capability: String): CapabilityConsent {
        val raw = prefs.getString(key(appId, capability), null) ?: return CapabilityConsent.UNKNOWN
        return runCatching { CapabilityConsent.valueOf(raw) }.getOrDefault(CapabilityConsent.UNKNOWN)
    }

    fun set(appId: String, capability: String, consent: CapabilityConsent) {
        prefs.edit().putString(key(appId, capability), consent.name).apply()
    }

    fun reset(appId: String, capability: String) {
        prefs.edit().remove(key(appId, capability)).apply()
    }

    private fun key(appId: String, capability: String): String = "$appId:$capability"

    private companion object {
        const val PREFS = "pg_app_permissions"
    }
}
