package com.aiplayground.host.probe.protocol

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred

data class ForegroundInteractionSettings(
    val foregroundWaitMs: Int = 15000,
    val foregroundRetryAfterMs: Int = 5000,
    val foregroundMaxRetries: Int = 5,
    val foregroundNotify: Boolean = true,
)

class ProtocolProbeSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ForegroundInteractionSettings {
        return sanitize(
            ForegroundInteractionSettings(
                foregroundWaitMs = prefs.getInt(KEY_WAIT, 15000),
                foregroundRetryAfterMs = prefs.getInt(KEY_RETRY, 5000),
                foregroundMaxRetries = prefs.getInt(KEY_MAX_RETRIES, 5),
                foregroundNotify = prefs.getBoolean(KEY_NOTIFY, true),
            ),
        )
    }

    fun save(settings: ForegroundInteractionSettings): ForegroundInteractionSettings {
        val sanitized = sanitize(settings)
        prefs.edit()
            .putInt(KEY_WAIT, sanitized.foregroundWaitMs)
            .putInt(KEY_RETRY, sanitized.foregroundRetryAfterMs)
            .putInt(KEY_MAX_RETRIES, sanitized.foregroundMaxRetries)
            .putBoolean(KEY_NOTIFY, sanitized.foregroundNotify)
            .apply()
        return sanitized
    }

    companion object {
        const val MIN_WAIT_MS = 0
        const val MAX_WAIT_MS = 30000
        const val MIN_RETRY_AFTER_MS = 1000
        const val MAX_RETRY_AFTER_MS = 30000
        const val MIN_MAX_RETRIES = 0
        const val MAX_MAX_RETRIES = 10
        private const val PREFS_NAME = "pg_p0_foreground_settings"
        private const val KEY_WAIT = "foregroundWaitMs"
        private const val KEY_RETRY = "foregroundRetryAfterMs"
        private const val KEY_MAX_RETRIES = "foregroundMaxRetries"
        private const val KEY_NOTIFY = "foregroundNotify"

        fun sanitize(settings: ForegroundInteractionSettings): ForegroundInteractionSettings =
            settings.copy(
                foregroundWaitMs = settings.foregroundWaitMs.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS),
                foregroundRetryAfterMs = settings.foregroundRetryAfterMs.coerceIn(
                    MIN_RETRY_AFTER_MS,
                    MAX_RETRY_AFTER_MS,
                ),
                foregroundMaxRetries = settings.foregroundMaxRetries.coerceIn(
                    MIN_MAX_RETRIES,
                    MAX_MAX_RETRIES,
                ),
            )
    }
}

/**
 * Process-local visibility gate for the foreground-wait probe. The Activity
 * updates it from onResume/onPause; pending requests await a foreground edge
 * or their effective timeout.
 */
class ForegroundGate {
    private val lock = Any()
    private var foreground = false
    private val waiters = mutableListOf<CompletableDeferred<Unit>>()

    fun setForeground(value: Boolean) {
        val toWake = synchronized(lock) {
            foreground = value
            if (value) {
                waiters.toList().also { waiters.clear() }
            } else {
                emptyList()
            }
        }
        toWake.forEach { it.complete(Unit) }
    }

    fun isForeground(): Boolean = synchronized(lock) { foreground }

    suspend fun awaitForeground() {
        val waiter = synchronized(lock) {
            if (foreground) return
            CompletableDeferred<Unit>().also { waiters += it }
        }
        try {
            waiter.await()
        } finally {
            synchronized(lock) { waiters.remove(waiter) }
        }
    }
}

class ForegroundNotificationHelper(context: Context) {
    private val appContext = context.applicationContext
    private val notificationManager: NotificationManager =
        appContext.getSystemService(NotificationManager::class.java)

    init {
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "AI Playground 前台提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "P0-08 foreground wait probe reminders"
            },
        )
    }

    fun canPost(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun postWaiting(): Boolean {
        if (!canPost()) return false
        return try {
            val launchIntent = Intent(appContext, LocalProtocolProbeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                REQUEST_CODE,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = "AI 想打开应用，点按切回前台（P0-08 探针）"
            val notification = Notification.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("AI Playground")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setWhen(System.currentTimeMillis())
                .build()
            notificationManager.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun cancelWaiting() {
        runCatching { notificationManager.cancel(NOTIFICATION_ID) }
    }

    companion object {
        const val CHANNEL_ID = "pg_p0_foreground_probe"
        const val NOTIFICATION_ID = 8068
        private const val REQUEST_CODE = 8069
    }
}
