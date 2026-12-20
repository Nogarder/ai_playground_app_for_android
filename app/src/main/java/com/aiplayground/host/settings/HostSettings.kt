package com.aiplayground.host.settings

import com.aiplayground.host.core.ApiContract
import kotlin.math.roundToInt

/**
 * Connection modes. Remote-only modes require remoteAccessEnabled; when remote
 * access is off they normalize back to AUTO (which is local-only then).
 */
enum class ConnectionMode(val label: String) {
    AUTO("自动"),
    LOCAL_ONLY("仅本地（WLAN）"),
    RELAY_ONLY("仅中转"),
    TUNNEL_ONLY("仅公网隧道"),
    ;

    val usesLan: Boolean get() = this == AUTO || this == LOCAL_ONLY
    val usesRelay: Boolean get() = this == AUTO || this == RELAY_ONLY
    val usesTunnel: Boolean get() = this == AUTO || this == TUNNEL_ONLY
    val isRemoteOnly: Boolean get() = this == RELAY_ONLY || this == TUNNEL_ONLY
}

/** Free-only public tunnel providers offered in Phase 2 (localhost.run remains deferred). */
enum class TunnelProviderChoice(val id: String, val label: String) {
    TUNNL("tunnl", "tunnl.gg（推荐）"),
    PINGGY("pinggy", "Pinggy（备选）"),
    ;

    companion object {
        fun fromId(id: String?): TunnelProviderChoice =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: TUNNL
    }
}

/**
 * User-visible host settings (P1-05/P1-24). Port/deviceName/connectionMode may
 * only be changed while the connection is closed; foreground waiting settings
 * may change at any time and are read live by /info, /agent-tools and errors.
 * Phase 2 remote configuration (remote switch, tunnel provider, PGR1 ticket,
 * custom public HTTPS 443 entry, optional relay base override) and the
 * handshake prompt are also changeable only while disconnected.
 */
data class HostSettings(
    val deviceName: String = DEFAULT_DEVICE_NAME,
    val port: Int = ApiContract.DEFAULT_PORT,
    val connectionMode: ConnectionMode = ConnectionMode.AUTO,
    val remoteAccessEnabled: Boolean = false,
    val tunnelProvider: TunnelProviderChoice = TunnelProviderChoice.TUNNL,
    val relayTicket: String = "",
    val relayBaseOverride: String = "",
    val customDirectUrl: String = "",
    val autoPromptEnabled: Boolean = false,
    val autoPromptText: String = "",
    val idleCloseEnabled: Boolean = false,
    val idleCloseMinutes: Int = DEFAULT_IDLE_CLOSE_MINUTES,
    val keepScreenOn: Boolean = true,
    /** Scale for typography in the host app UI (not WebView content); 1.0 is the enlarged default. */
    val uiFontScale: Float = DEFAULT_UI_FONT_SCALE,
    val foreground: ForegroundSettings = ForegroundSettings.DEFAULTS,
) {
    fun normalized(): HostSettings = copy(
        deviceName = deviceName.trim().filterNot { Character.isISOControl(it) }
            .take(MAX_DEVICE_NAME_LENGTH).ifEmpty { DEFAULT_DEVICE_NAME },
        port = if (port in MIN_PORT..MAX_PORT) port else ApiContract.DEFAULT_PORT,
        connectionMode = if (!remoteAccessEnabled && connectionMode.isRemoteOnly) ConnectionMode.AUTO else connectionMode,
        relayTicket = relayTicket.trim(),
        relayBaseOverride = relayBaseOverride.trim(),
        customDirectUrl = customDirectUrl.trim(),
        autoPromptText = autoPromptText.replace("\r\n", "\n").replace('\r', '\n').take(MAX_AUTO_PROMPT_LENGTH),
        idleCloseMinutes = idleCloseMinutes.coerceIn(MIN_IDLE_CLOSE_MINUTES, MAX_IDLE_CLOSE_MINUTES),
        uiFontScale = normalizeUiFontScale(uiFontScale),
        foreground = foreground.clamped(),
    )

    fun connectionCriticalEquals(other: HostSettings): Boolean =
        port == other.port && deviceName == other.deviceName && connectionMode == other.connectionMode &&
            remoteAccessEnabled == other.remoteAccessEnabled && tunnelProvider == other.tunnelProvider &&
            relayTicket == other.relayTicket && relayBaseOverride == other.relayBaseOverride &&
            customDirectUrl == other.customDirectUrl && autoPromptEnabled == other.autoPromptEnabled &&
            autoPromptText == other.autoPromptText

    /** Prompt delivered once in a successful handshake response; null when disabled/blank. */
    fun handshakePrompt(): String? =
        if (autoPromptEnabled) autoPromptText.trim().takeIf { it.isNotEmpty() } else null

    companion object {
        const val DEFAULT_DEVICE_NAME = "我的手机"
        const val DEFAULT_IDLE_CLOSE_MINUTES = 30
        const val MIN_IDLE_CLOSE_MINUTES = 30
        const val MAX_IDLE_CLOSE_MINUTES = 24 * 60
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val MAX_DEVICE_NAME_LENGTH = 64
        const val MAX_RELAY_TICKET_LENGTH = 8192
        const val MAX_RELAY_BASE_OVERRIDE_LENGTH = 2048
        const val MAX_AUTO_PROMPT_LENGTH = ApiContract.MAX_CREATION_PROMPT_CHARS
        const val MAX_CUSTOM_DIRECT_URL_LENGTH = 2048
        const val DEFAULT_UI_FONT_SCALE = 1.0f
        const val MIN_UI_FONT_SCALE = 0.85f
        const val MAX_UI_FONT_SCALE = 1.40f
        const val UI_FONT_SCALE_STEP = 0.05f

        /** Clamps and snaps the host-app font scale to the supported 5% steps. */
        fun normalizeUiFontScale(value: Float): Float {
            if (!value.isFinite()) return DEFAULT_UI_FONT_SCALE
            val clamped = value.coerceIn(MIN_UI_FONT_SCALE, MAX_UI_FONT_SCALE)
            val steps = ((clamped - MIN_UI_FONT_SCALE) / UI_FONT_SCALE_STEP).roundToInt()
            val minPercent = (MIN_UI_FONT_SCALE * 100).roundToInt()
            val maxPercent = (MAX_UI_FONT_SCALE * 100).roundToInt()
            val percent = (minPercent + steps * 5).coerceIn(minPercent, maxPercent)
            return percent / 100f
        }
    }
}
