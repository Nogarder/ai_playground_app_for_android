package com.aiplayground.host.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun copyToClipboard(context: Context, text: String, toast: String = "已复制") {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    manager.setPrimaryClip(ClipData.newPlainText("AI Playground", text))
    Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
}

/** Shows a short Toast safely from any thread (UI coroutines normally resume on main). */
internal fun showToast(context: Context, message: String) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    } else {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun formatClock(epochMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))

internal fun formatWindowRemaining(expiresAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val seconds = ((expiresAtMs - nowMs).coerceAtLeast(0L)) / 1000L
    return "%02d:%02d".format(seconds / 60L, seconds % 60L)
}

/** Decodes PNG/JPEG app thumbnails; SVG or corrupt bytes return null and the caller shows a monogram. */
internal fun decodeAppIcon(bytes: ByteArray?): ImageBitmap? =
    bytes?.let { data ->
        runCatching { BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() }.getOrNull()
    }
