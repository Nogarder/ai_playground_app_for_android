package com.aiplayground.host.probe.virtualorigin

private val APP_ID_PATTERN = Regex("^[a-z][a-z0-9-]{1,30}[a-z0-9]$")
private val PROFILE_NAME_PATTERN = Regex("^[A-Za-z0-9_-]{1,48}$")

object VirtualOrigin {
    const val HOST_SUFFIX = ".pg.local"
    private const val SCHEME = "https"

    fun isValidAppId(appId: String): Boolean = APP_ID_PATTERN.matches(appId)

    fun hostOf(appId: String): String = appId + HOST_SUFFIX

    fun originOf(appId: String): String = "$SCHEME://${hostOf(appId)}"

    fun defaultProfileName(appId: String): String = "pg-app-$appId"
}

/**
 * The minimal runtime identity needed by an app's virtual HTTPS origin.
 *
 * [profileName] is an implementation detail that isolates each app's WebView
 * profile so clearing one app's data cannot affect another app.
 */
data class VirtualOriginConfig(
    val appId: String,
    val networkAllowed: Boolean,
    val profileName: String = VirtualOrigin.defaultProfileName(appId),
) {
    init {
        require(VirtualOrigin.isValidAppId(appId)) { "invalid appId: $appId" }
        require(PROFILE_NAME_PATTERN.matches(profileName)) { "invalid profileName: $profileName" }
    }

    val host: String = VirtualOrigin.hostOf(appId)
    val origin: String = VirtualOrigin.originOf(appId)
}
