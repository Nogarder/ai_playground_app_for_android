package com.aiplayground.host.probe

import android.content.Context
import android.os.Build
import androidx.webkit.WebViewCompat
import com.aiplayground.host.BuildConfig

data class EnvironmentSnapshot(
    val appPackage: String,
    val appVersionName: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val webViewPackage: String,
    val webViewVersionName: String,
    val webViewVersionCode: Long,
)

object EnvironmentProbe {
    fun collect(context: Context): EnvironmentSnapshot {
        val webViewPackage = WebViewCompat.getCurrentWebViewPackage(context)
        return EnvironmentSnapshot(
            appPackage = context.packageName,
            appVersionName = BuildConfig.VERSION_NAME,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            webViewPackage = webViewPackage?.packageName ?: "unavailable",
            webViewVersionName = webViewPackage?.versionName ?: "unavailable",
            webViewVersionCode = webViewPackage?.longVersionCode ?: 0L,
        )
    }
}
