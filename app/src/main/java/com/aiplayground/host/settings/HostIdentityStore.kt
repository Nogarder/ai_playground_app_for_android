package com.aiplayground.host.settings

import android.content.Context
import java.security.SecureRandom
import java.util.Base64

/**
 * Install-stable random phoneId (ph_ + 16 random bytes Base64URL) stored in
 * app-private SharedPreferences. It is not a credential and never changes when
 * connections are closed or reset.
 */
class HostIdentityStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    @Synchronized
    fun phoneId(): String {
        val existing = prefs.getString(KEY_PHONE_ID, null)
        if (!existing.isNullOrBlank() && existing.startsWith("ph_")) return existing
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val generated = "ph_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        prefs.edit().putString(KEY_PHONE_ID, generated).commit()
        return generated
    }

    private companion object {
        const val PREFS = "pg_host_identity"
        const val KEY_PHONE_ID = "phone_id"
    }
}
