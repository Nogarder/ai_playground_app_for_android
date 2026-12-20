package com.aiplayground.host.runtime

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.aiplayground.host.HostApplication
import com.aiplayground.host.ui.AIPlaygroundTheme
import kotlinx.coroutines.delay

/**
 * Single foreground container for the active app WebView plus the native AI
 * overlay (bubble + drawer). The WebView and session state are owned by
 * RuntimeManager; this activity supplies the window/lifecycle, per-app
 * sensitive-capability consent UI and Android runtime-permission requests.
 */
class RuntimeActivity : ComponentActivity() {
    private lateinit var manager: RuntimeManager
    private lateinit var hostRuntime: HostRuntime
    private lateinit var container: FrameLayout
    private var overlayView: View? = null
    private var overlayHiddenForCapture = false
    private var consentDialog: AlertDialog? = null
    private var runtimePermissionCallback: ((Boolean) -> Unit)? = null
    private val touchRegion = OverlayTouchRegion()

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val callback = runtimePermissionCallback
        runtimePermissionCallback = null
        callback?.invoke(result.isNotEmpty() && result.values.any { it })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hostRuntime = (application as HostApplication).runtime
        manager = hostRuntime.runtimeManager
        container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val overlay = OverlayContainer(this, touchRegion).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.START,
            )
            addView(ComposeView(this@RuntimeActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                setContent {
                    val settings by hostRuntime.settingsState.collectAsState()
                    AIPlaygroundTheme(fontScale = settings.uiFontScale) {
                        RuntimeOverlay(
                            hostRuntime = hostRuntime,
                            manager = manager,
                            touchRegion = touchRegion,
                            onStopApp = { manager.stopFromUser() },
                            onCloseConnection = {
                                Thread({
                                    runCatching { hostRuntime.stopConnection("overlay") }
                                }, "pg-overlay-close").start()
                            },
                        )
                    }
                }
            })
        }
        overlayView = overlay
        container.addView(overlay)
        setContentView(container)
        manager.onRuntimeActivityCreated(this, container)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    manager.stopFromUser()
                }
            },
        )
    }

    override fun onResume() {
        super.onResume()
        manager.onRuntimeActivityResumed(this)
    }

    override fun onPause() {
        manager.onRuntimeActivityPaused(this)
        super.onPause()
    }

    override fun onDestroy() {
        dismissPermissionUi()
        runtimePermissionCallback = null
        manager.onRuntimeActivityDestroyed(this)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        manager.onRuntimeConfigurationChanged(this)
    }

    // ---- per-app sensitive capability consent + Android runtime permissions ----

    fun showCapabilityConsentDialog(appName: String, capability: String, onResult: (Boolean) -> Unit) {
        if (isFinishing || isDestroyed) {
            onResult(false)
            return
        }
        if (consentDialog?.isShowing == true) {
            onResult(false)
            return
        }
        val (title, message) = when (capability) {
            "camera" -> "允许「$appName」使用相机？" to
                "该应用请求使用相机。只有你允许后，页面才能获取相机画面；之后可在“应用信息”中撤销授权。"
            "microphone" -> "允许「$appName」使用麦克风？" to
                "该应用请求使用麦克风。只有你允许后，页面才能采集声音；之后可在“应用信息”中撤销授权。"
            "location" -> "允许「$appName」获取位置？" to
                "该应用请求获取本次位置。只有你允许后，页面才能读取当前位置；之后可在“应用信息”中撤销授权。"
            else -> "允许「$appName」使用 $capability？" to
                "该应用请求使用 $capability。只有你允许后，页面才能使用这项能力；之后可在“应用信息”中撤销授权。"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("允许") { _, _ ->
                consentDialog = null
                onResult(true)
            }
            .setNegativeButton("拒绝") { _, _ ->
                consentDialog = null
                onResult(false)
            }
            .show()
        consentDialog = dialog
    }

    fun showCameraConsentDialog(appName: String, onResult: (Boolean) -> Unit) =
        showCapabilityConsentDialog(appName, "camera", onResult)

    /**
     * Requests the given Android runtime permissions. The callback receives
     * true when at least one requested permission is granted (location accepts
     * approximate/coarse consent; single-permission camera/microphone callers
     * pre-check exact grants before invoking this method).
     */
    fun requestRuntimePermissions(permissions: Array<String>, callback: (Boolean) -> Unit) {
        if (permissions.any {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        ) {
            callback(true)
            return
        }
        runtimePermissionCallback?.invoke(false)
        runtimePermissionCallback = callback
        runtimePermissionLauncher.launch(permissions)
    }

    fun requestCameraRuntimePermission(callback: (Boolean) -> Unit) {
        requestRuntimePermissions(arrayOf(Manifest.permission.CAMERA), callback)
    }

    /** Dismisses the app-consent dialog; returns true only if that host dialog was showing. */
    fun dismissPermissionUi(): Boolean {
        val dialog = consentDialog
        consentDialog = null
        if (dialog != null && dialog.isShowing) {
            runCatching { dialog.dismiss() }
            return true
        }
        return false
    }

    // ---- screenshot support: hide the native AI overlay before PixelCopy ----

    fun hideOverlayForCapture(onReady: () -> Unit) {
        val overlay = overlayView
        if (overlay == null || overlay.visibility != View.VISIBLE) {
            onReady()
            return
        }
        overlayHiddenForCapture = true
        overlay.visibility = View.INVISIBLE
        Choreographer.getInstance().postFrameCallback {
            Choreographer.getInstance().postFrameCallback {
                onReady()
            }
        }
    }

    fun restoreOverlayAfterCapture() {
        val overlay = overlayView ?: return
        if (overlayHiddenForCapture) {
            overlay.visibility = View.VISIBLE
            overlayHiddenForCapture = false
        }
    }

    @Composable
    private fun RuntimeOverlay(
        hostRuntime: HostRuntime,
        manager: RuntimeManager,
        touchRegion: OverlayTouchRegion,
        onStopApp: () -> Unit,
        onCloseConnection: () -> Unit,
    ) {
        val hostState by hostRuntime.state.collectAsState()
        var expanded by remember { mutableStateOf(false) }
        var snapshot by remember { mutableStateOf(manager.snapshot()) }
        var logSummary by remember { mutableStateOf("展开时读取最近日志…") }
        var offsetX by remember { mutableStateOf<Dp?>(null) }
        var offsetY by remember { mutableStateOf<Dp?>(null) }
        val density = LocalDensity.current

        LaunchedEffect(Unit) {
            while (true) {
                snapshot = manager.snapshot()
                delay(500)
            }
        }
        LaunchedEffect(expanded, snapshot.appId, snapshot.sessionId) {
            if (!expanded) {
                touchRegion.drawer = null
                return@LaunchedEffect
            }
            while (true) {
                val appId = snapshot.appId
                if (appId == null) {
                    logSummary = "没有活动会话"
                } else {
                    val logs = runCatching { manager.logs(appId, snapshot.sessionId, 0, 100) }.getOrNull()
                    logSummary = if (logs != null) {
                        val problems = logs.events.count { it.level == "error" || it.level == "warn" }
                        "最近 ${logs.events.size} 条日志 · 异常/警告 $problems 条"
                    } else {
                        "日志暂不可用"
                    }
                }
                delay(1000)
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val bubbleSize = 46.dp
            val margin = 10.dp
            val maxX = (maxWidth - bubbleSize - margin).coerceAtLeast(0.dp)
            val maxY = (maxHeight - bubbleSize - margin).coerceAtLeast(0.dp)
            val centerY = ((maxHeight - bubbleSize) / 2).coerceIn(0.dp, maxY)
            val x = (offsetX ?: maxX).coerceIn(0.dp, maxX)
            val y = (offsetY ?: centerY).coerceIn(0.dp, maxY)

            if (expanded) {
                Card(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(margin)
                        .width(248.dp)
                        .onGloballyPositioned { touchRegion.drawer = it.boundsInRoot() }
                        .testTag("ai_drawer"),
                ) {
                    DisposableEffect(Unit) { onDispose { touchRegion.drawer = null } }
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                    ) {
                        Text("AI 会话", style = MaterialTheme.typography.titleSmall)
                        Text(
                            when {
                                hostState.client != null -> "已连接：${hostState.client?.name}"
                                hostState.active && hostState.window != null -> "等待 Agent 连接"
                                hostState.active -> "验证码已失效"
                                else -> "连接已关闭"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            "应用：${snapshot.appId ?: "无"} · ${snapshot.state.wire}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("会话：${snapshot.sessionId ?: "—"}", style = MaterialTheme.typography.bodySmall)
                        snapshot.pendingPermission?.let { permission ->
                            Text(
                                "等待用户处理权限：$permission",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            logSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Button(
                            onClick = {
                                expanded = false
                                manager.reloadFromUser()
                            },
                            modifier = Modifier.fillMaxWidth().testTag("ai_drawer_reload"),
                        ) { Text("重新加载") }
                        Button(
                            onClick = {
                                expanded = false
                                onStopApp()
                            },
                            modifier = Modifier.fillMaxWidth().testTag("ai_drawer_stop_app"),
                        ) { Text("结束应用") }
                        OutlinedButton(
                            onClick = {
                                expanded = false
                                onCloseConnection()
                            },
                            modifier = Modifier.fillMaxWidth().testTag("ai_drawer_close_connection"),
                        ) { Text("关闭连接") }
                    }
                }
            }
            SmallFloatingActionButton(
                onClick = { expanded = !expanded },
                modifier = Modifier
                    .offset(x = x, y = y)
                    .size(bubbleSize)
                    .onGloballyPositioned { touchRegion.bubble = it.boundsInRoot() }
                    .pointerInput(maxX, maxY, bubbleSize) {
                        detectDragGestures(
                            onDragStart = {
                                expanded = false
                                touchRegion.drawer = null
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val currentX = (offsetX ?: maxX).coerceIn(0.dp, maxX)
                                val currentY = (offsetY ?: centerY).coerceIn(0.dp, maxY)
                                offsetX = (currentX + with(density) { dragAmount.x.toDp() }).coerceIn(0.dp, maxX)
                                offsetY = (currentY + with(density) { dragAmount.y.toDp() }).coerceIn(0.dp, maxY)
                            },
                        )
                    }
                    .testTag("ai_bubble"),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Text("AI", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private class OverlayTouchRegion {
    @Volatile
    var bubble: Rect? = null

    @Volatile
    var drawer: Rect? = null

    fun contains(x: Float, y: Float): Boolean {
        val point = Offset(x, y)
        return bubble?.contains(point) == true || drawer?.contains(point) == true
    }
}

private class OverlayContainer(
    context: Context,
    private val touchRegion: OverlayTouchRegion,
) : FrameLayout(context) {
    private var gestureCaptured = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureCaptured = touchRegion.contains(ev.x, ev.y)
                if (!gestureCaptured) return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!gestureCaptured) return false
                val handled = super.dispatchTouchEvent(ev)
                gestureCaptured = false
                return handled
            }
            else -> {
                if (!gestureCaptured) return false
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}
