package com.aiplayground.host.settings

import android.content.Context
import android.os.Build
import com.aiplayground.host.core.ApiContract

/** Persistent user settings (SharedPreferences). Values are normalized on load/save. */
class HostSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val defaultDeviceName: String = Build.MODEL?.trim().orEmpty()
        .ifEmpty { HostSettings.DEFAULT_DEVICE_NAME }
        .take(HostSettings.MAX_DEVICE_NAME_LENGTH)

    fun load(): HostSettings {
        val defaults = HostSettings(deviceName = defaultDeviceName)
        val foreground = ForegroundSettings(
            foregroundWaitMs = prefs.getInt(KEY_WAIT, defaults.foreground.foregroundWaitMs),
            foregroundRetryAfterMs = prefs.getInt(KEY_RETRY, defaults.foreground.foregroundRetryAfterMs),
            foregroundMaxRetries = prefs.getInt(KEY_RETRIES, defaults.foreground.foregroundMaxRetries),
            foregroundNotify = prefs.getBoolean(KEY_NOTIFY, defaults.foreground.foregroundNotify),
        )
        val mode = try {
            ConnectionMode.valueOf(prefs.getString(KEY_MODE, ConnectionMode.AUTO.name) ?: ConnectionMode.AUTO.name)
        } catch (_: IllegalArgumentException) {
            ConnectionMode.AUTO
        }
        return HostSettings(
            deviceName = prefs.getString(KEY_DEVICE_NAME, defaults.deviceName) ?: defaults.deviceName,
            port = prefs.getInt(KEY_PORT, ApiContract.DEFAULT_PORT),
            connectionMode = mode,
            remoteAccessEnabled = prefs.getBoolean(KEY_REMOTE_ENABLED, defaults.remoteAccessEnabled),
            tunnelProvider = TunnelProviderChoice.fromId(prefs.getString(KEY_TUNNEL_PROVIDER, null)),
            relayTicket = prefs.getString(KEY_RELAY_TICKET, defaults.relayTicket) ?: defaults.relayTicket,
            relayBaseOverride = prefs.getString(KEY_RELAY_BASE_OVERRIDE, defaults.relayBaseOverride) ?: defaults.relayBaseOverride,
            customDirectUrl = prefs.getString(KEY_CUSTOM_DIRECT_URL, defaults.customDirectUrl) ?: defaults.customDirectUrl,
            autoPromptEnabled = prefs.getBoolean(KEY_AUTO_PROMPT_ENABLED, defaults.autoPromptEnabled),
            autoPromptText = prefs.getString(KEY_AUTO_PROMPT_TEXT, defaults.autoPromptText) ?: defaults.autoPromptText,
            idleCloseEnabled = prefs.getBoolean(KEY_IDLE_ENABLED, defaults.idleCloseEnabled),
            idleCloseMinutes = prefs.getInt(KEY_IDLE_MINUTES, defaults.idleCloseMinutes),
            keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, defaults.keepScreenOn),
            uiFontScale = prefs.getFloat(KEY_UI_FONT_SCALE, defaults.uiFontScale),
            foreground = foreground,
        ).normalized()
    }

    fun save(settings: HostSettings) {
        val normalized = settings.normalized()
        prefs.edit()
            .putString(KEY_DEVICE_NAME, normalized.deviceName)
            .putInt(KEY_PORT, normalized.port)
            .putString(KEY_MODE, normalized.connectionMode.name)
            .putBoolean(KEY_REMOTE_ENABLED, normalized.remoteAccessEnabled)
            .putString(KEY_TUNNEL_PROVIDER, normalized.tunnelProvider.id)
            .putString(KEY_RELAY_TICKET, normalized.relayTicket)
            .putString(KEY_RELAY_BASE_OVERRIDE, normalized.relayBaseOverride)
            .putString(KEY_CUSTOM_DIRECT_URL, normalized.customDirectUrl)
            .putBoolean(KEY_AUTO_PROMPT_ENABLED, normalized.autoPromptEnabled)
            .putString(KEY_AUTO_PROMPT_TEXT, normalized.autoPromptText)
            .putBoolean(KEY_IDLE_ENABLED, normalized.idleCloseEnabled)
            .putInt(KEY_IDLE_MINUTES, normalized.idleCloseMinutes)
            .putBoolean(KEY_KEEP_SCREEN_ON, normalized.keepScreenOn)
            .putFloat(KEY_UI_FONT_SCALE, normalized.uiFontScale)
            .putInt(KEY_WAIT, normalized.foreground.foregroundWaitMs)
            .putInt(KEY_RETRY, normalized.foreground.foregroundRetryAfterMs)
            .putInt(KEY_RETRIES, normalized.foreground.foregroundMaxRetries)
            .putBoolean(KEY_NOTIFY, normalized.foreground.foregroundNotify)
            // Settings contain routing/remote configuration and are written only
            // on explicit user changes or connection setup. Commit synchronously
            // so a process kill immediately after start/stop cannot resurrect an
            // older remote mode or relay ticket, which is also relied on by the
            // on-device restore/cleanup tests.
            .commit()
    }

    fun saveForeground(foreground: ForegroundSettings) {
        save(load().copy(foreground = foreground))
    }

    private companion object {
        const val PREFS = "pg_host_settings"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_PORT = "port"
        const val KEY_MODE = "connection_mode"
        const val KEY_REMOTE_ENABLED = "remote_access_enabled"
        const val KEY_TUNNEL_PROVIDER = "tunnel_provider"
        const val KEY_RELAY_TICKET = "relay_ticket"
        const val KEY_RELAY_BASE_OVERRIDE = "relay_base_override"
        const val KEY_CUSTOM_DIRECT_URL = "custom_direct_url"
        const val KEY_AUTO_PROMPT_ENABLED = "auto_prompt_enabled"
        const val KEY_AUTO_PROMPT_TEXT = "auto_prompt_text"
        const val KEY_IDLE_ENABLED = "idle_close_enabled"
        const val KEY_IDLE_MINUTES = "idle_close_minutes"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_UI_FONT_SCALE = "ui_font_scale"
        const val KEY_WAIT = "foreground_wait_ms"
        const val KEY_RETRY = "foreground_retry_after_ms"
        const val KEY_RETRIES = "foreground_max_retries"
        const val KEY_NOTIFY = "foreground_notify"
    }
}
