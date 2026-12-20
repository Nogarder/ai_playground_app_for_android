package com.aiplayground.host.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.aiplayground.host.HostApplication
import com.aiplayground.host.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the local connection alive while the user is
 * away from the host UI. The notification shows only coarse status (never the
 * verification code, ticket or long key) and offers a "close connection" action.
 * Task removal closes/revokes the connection; process death clears all in-memory
 * keys by construction.
 */
class HostConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runtime: HostRuntime
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        runtime = (application as HostApplication).runtime
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannel()
        startForegroundCompat(buildNotification(runtime.state.value))
        scope.launch {
            runtime.state.collect { snapshot ->
                if (snapshot.active || snapshot.starting) {
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(snapshot))
                } else {
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                runtime.stopConnection("notification")
                stopSelf()
            }
            ACTION_OPEN -> {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    ),
                )
            }
            else -> notificationManager.notify(NOTIFICATION_ID, buildNotification(runtime.state.value))
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runtime.stopConnection("task_removed")
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AI Playground 连接",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "本地连接服务运行状态"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(snapshot: HostConnectionSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, HostConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val status = when {
            snapshot.starting -> "正在启动本地连接…"
            !snapshot.active -> "连接已关闭"
            snapshot.client != null -> "已连接：${snapshot.client!!.name}"
            snapshot.window != null -> "等待 Agent 连接"
            else -> "验证码已失效，请在应用中重新生成"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("AI Playground")
            .setContentText(status)
            .setContentIntent(openIntent)
            .setOngoing(snapshot.active || snapshot.starting)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭连接", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.aiplayground.host.action.STOP_CONNECTION"
        const val ACTION_OPEN = "com.aiplayground.host.action.OPEN_HOST"
        private const val CHANNEL_ID = "pg_host_connection"
        const val NOTIFICATION_ID = 8765
    }
}
