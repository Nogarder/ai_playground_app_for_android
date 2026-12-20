package com.aiplayground.host

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.aiplayground.host.ui.AIPlaygroundTheme
import com.aiplayground.host.ui.HostApp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val incomingImportUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            incomingImportUri.value = extractImportUri(intent)
        }
        val runtime = (application as HostApplication).runtime
        lifecycleScope.launch {
            runtime.state.collect { state ->
                val keepOn = state.active && runtime.currentSettings().keepScreenOn
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        setContent {
            val settings by runtime.settingsState.collectAsState()
            AIPlaygroundTheme(fontScale = settings.uiFontScale) {
                HostApp(
                    runtime = runtime,
                    incomingImportUri = incomingImportUri.value,
                    onIncomingImportHandled = { incomingImportUri.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingImportUri.value = extractImportUri(intent)
    }
}

internal fun extractImportUri(intent: Intent?): Uri? {
    if (intent == null) return null
    fun isZipMime(mime: String?): Boolean =
        mime == "application/zip" || mime == "application/x-zip-compressed" || mime == "application/x-zip"

    return when (intent.action) {
        Intent.ACTION_SEND -> {
            val mime = intent.type ?: intent.clipData?.description?.getMimeType(0)
            if (!isZipMime(mime)) return null
            @Suppress("DEPRECATION")
            val stream: Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)
            stream ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        }
        Intent.ACTION_VIEW -> {
            val data = intent.data ?: return null
            val looksLikeZip = data.lastPathSegment?.lowercase()?.endsWith(".zip") == true
            if (isZipMime(intent.type) || looksLikeZip) data else null
        }
        else -> null
    }
}
