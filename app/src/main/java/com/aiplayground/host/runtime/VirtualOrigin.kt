package com.aiplayground.host.runtime

import android.net.Uri
import com.aiplayground.host.core.ApiContract

/** Production app virtual HTTPS origin (https://<appId>.pg.local). */
object VirtualOrigin {
    const val HOST_SUFFIX = ".pg.local"
    private const val SCHEME = "https"

    fun isValidAppId(appId: String): Boolean = ApiContract.APP_ID_REGEX.matches(appId)

    fun hostOf(appId: String): String = appId + HOST_SUFFIX

    fun originOf(appId: String): String = "$SCHEME://${hostOf(appId)}"

    fun profileName(appId: String): String = "pg-app-$appId"

    fun isOwnOrigin(uri: Uri, appId: String): Boolean {
        return uri.scheme.equals(SCHEME, ignoreCase = true) &&
            uri.host.equals(hostOf(appId), ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443)
    }
}
