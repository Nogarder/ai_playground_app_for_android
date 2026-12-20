package com.aiplayground.host.probe.protocol

import android.Manifest
import android.app.AlertDialog
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.aiplayground.host.probe.relay.PhoneRelayClient
import com.aiplayground.host.probe.relay.PhoneRelayTicketParser
import com.aiplayground.host.probe.tunnel.PublicTunnelClient
import com.aiplayground.host.probe.tunnel.PublicTunnelProvider
import com.aiplayground.host.probe.tunnel.TunnelUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native probe UI for P0-06. The verification code is shown only here and is
 * never logged or exposed through an API. In debug builds the manifest overlay
 * exports this probe Activity so the host QA client can launch it via adb.
 */
class LocalProtocolProbeActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var service: ProtocolProbeService
    private lateinit var statusView: TextView
    private lateinit var codeView: TextView
    private lateinit var regenerateButton: Button
    private lateinit var resetButton: Button
    private lateinit var settingsButton: Button
    private lateinit var relayStatusView: TextView
    private lateinit var tunnelButton: Button
    private lateinit var tunnelStatusView: TextView
    private lateinit var tunnelUrlView: TextView
    private var port: Int = ProtocolProbeService.DEFAULT_PORT
    private var serverReady = false
    private var startError: String? = null
    private var relayTicketRaw: String? = null
    private var relayClient: PhoneRelayClient? = null
    private var autoTunnelProviderId: String? = null
    private var tunnelClient: PublicTunnelClient? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        port = intent.getIntExtra(EXTRA_PORT, ProtocolProbeService.DEFAULT_PORT)
        relayTicketRaw = intent.getStringExtra(EXTRA_RELAY_TICKET)
        autoTunnelProviderId = intent.getStringExtra(EXTRA_TUNNEL_PROVIDER)
        service = ProtocolProbeService(this, port)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.rgb(10, 17, 15))
            setPadding(dp(24), dp(28), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = "AI Playground · P0-06 本地协议探针"
            textSize = 19f
            setTextColor(Color.rgb(238, 244, 239))
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "仅用于 Phase 0 本地 HTTP / Bootstrap / 握手验证"
            textSize = 13f
            setTextColor(Color.rgb(150, 174, 160))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(22))
        }
        statusView = TextView(this).apply {
            text = "服务启动中（端口 $port）…"
            textSize = 15f
            setTextColor(Color.rgb(214, 240, 220))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(18))
        }
        codeView = TextView(this).apply {
            text = "------"
            textSize = 46f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(255, 255, 255))
            gravity = Gravity.CENTER
            contentDescription = CODE_CONTENT_DESCRIPTION
            setPadding(0, dp(8), 0, dp(8))
        }
        val codeLabel = TextView(this).apply {
            text = "手机连接验证码（每 60 秒轮换）"
            textSize = 13f
            setTextColor(Color.rgb(150, 174, 160))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        regenerateButton = Button(this).apply {
            text = "重新生成验证码"
            setOnClickListener {
                service.regenerateWindow()
                refreshUi()
            }
        }
        resetButton = Button(this).apply {
            text = "重置连接"
            setOnClickListener {
                service.resetConnectionAndOpenWindow()
                refreshUi()
            }
        }
        buttonRow.addView(
            regenerateButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        buttonRow.addView(
            resetButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        settingsButton = Button(this).apply {
            text = "前台等待设置…"
            setOnClickListener { showSettingsDialog() }
        }
        val note = TextView(this).apply {
            text = "验证码和长 key 不会写入日志或磁盘。\n" +
                "测试调用方式：adb forward tcp:$port tcp:$port\n" +
                "POST /api/v1/handshake → GET /api/v1/info"
            textSize = 12f
            setTextColor(Color.rgb(140, 162, 149))
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        relayStatusView = TextView(this).apply {
            text = if (relayTicketRaw == null) "中转：未启用（未提供 PGR1）" else "中转：启动中…"
            textSize = 12f
            setTextColor(Color.rgb(160, 190, 170))
            gravity = Gravity.CENTER
            contentDescription = "relay-status"
            setPadding(0, dp(14), 0, 0)
        }
        tunnelButton = Button(this).apply {
            text = "公网隧道探针…"
            setOnClickListener {
                if (tunnelClient != null) stopTunnel() else showTunnelProviderDialog()
            }
        }
        tunnelStatusView = TextView(this).apply {
            text = "隧道：未启用（Phase 0 P0-09 探针）"
            textSize = 12f
            setTextColor(Color.rgb(160, 190, 170))
            gravity = Gravity.CENTER
            contentDescription = "tunnel-status"
            setPadding(0, dp(12), 0, 0)
        }
        tunnelUrlView = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.rgb(210, 235, 220))
            gravity = Gravity.CENTER
            contentDescription = "tunnel-url"
            setTextIsSelectable(true)
            setPadding(0, dp(6), 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(statusView)
        root.addView(codeView)
        root.addView(codeLabel)
        root.addView(
            buttonRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(
            settingsButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(note)
        root.addView(relayStatusView)
        root.addView(
            tunnelButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(tunnelStatusView)
        root.addView(tunnelUrlView)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left + dp(24), bars.top + dp(28), bars.right + dp(24), bars.bottom + dp(24))
            insets
        }

        scope.launch {
            while (isActive) {
                if (!serverReady) {
                    refreshUi()
                    delay(400)
                    continue
                }
                val current = service.snapshot()
                if (current.phase == ProtocolPhase.WAITING) {
                    val waitSeconds = minOf(
                        current.secondsToRollover,
                        current.secondsToWindowEnd,
                    ).coerceAtLeast(1)
                    delay(waitSeconds * 1000L + 120L)
                    refreshUi()
                } else {
                    // Connected/closed changes are pushed by onStateChanged;
                    // sleep without touching the view hierarchy so UI tests can idle.
                    delay(1_500)
                }
            }
        }
        service.onStateChanged = {
            runOnUiThread { refreshUi() }
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { service.start() }
                serverReady = true
                startRelayIfConfigured()
                startAutoTunnelIfConfigured()
            } catch (error: Throwable) {
                startError = error.message ?: error.toString()
            }
            refreshUi()
        }
    }

    private fun refreshUi() {
        if (!serverReady) {
            updateText(codeView, "------")
            updateText(statusView, startError?.let { "服务启动失败：$it" } ?: "服务启动中（端口 $port）…")
            regenerateButton.isEnabled = false
            resetButton.isEnabled = false
            return
        }
        val snapshot = service.snapshot()
        when (snapshot.phase) {
            ProtocolPhase.WAITING -> {
                val code = snapshot.code
                updateText(codeView, if (code != null && code.length == 6) {
                    "${code.substring(0, 3)} ${code.substring(3)}"
                } else {
                    "------"
                })
                updateText(statusView, "等待握手 · 验证码每 ${snapshot.secondsToRollover} 秒更新 · " +
                    "窗口剩余 ${formatDuration(snapshot.secondsToWindowEnd)} · " +
                    "失败 ${snapshot.failedAttempts}/5")
                regenerateButton.isEnabled = true
                resetButton.isEnabled = true
            }
            ProtocolPhase.CONNECTED -> {
                updateText(codeView, "已连接")
                updateText(statusView, "已连接：${snapshot.clientName ?: "unknown"}（唯一客户端）\n长 key 仅本次连接有效")
                regenerateButton.isEnabled = false
                resetButton.isEnabled = true
            }
            ProtocolPhase.CLOSED -> {
                updateText(codeView, "------")
                updateText(statusView, "握手窗口已关闭（失败次数用尽或超时）\n请点击“重新生成验证码”")
                regenerateButton.isEnabled = true
                resetButton.isEnabled = true
            }
        }
    }

    private fun updateText(view: TextView, value: String) {
        if (view.text.toString() != value) view.text = value
    }

    private fun formatDuration(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return String.format(java.util.Locale.ROOT, "%02d:%02d", safe / 60, safe % 60)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (::service.isInitialized) service.setHostForeground(true)
    }

    override fun onPause() {
        if (::service.isInitialized) service.setHostForeground(false)
        super.onPause()
    }

    private fun startRelayIfConfigured() {
        val raw = relayTicketRaw ?: return
        if (relayClient != null) return
        try {
            val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val ticket = PhoneRelayTicketParser.parse(raw, allowLocalCleartext = debuggable)
            val client = PhoneRelayClient(port, ticket) { status ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) updateText(relayStatusView, "中转：$status")
                }
            }
            relayClient = client
            updateText(relayStatusView, "中转：启动中…")
            client.start()
        } catch (error: Throwable) {
            updateText(relayStatusView, "中转：票据无效（${error.message ?: "invalid"}）")
        }
    }

    private fun startAutoTunnelIfConfigured() {
        val providerId = autoTunnelProviderId ?: return
        val provider = PublicTunnelProvider.fromId(providerId)
        if (provider == null) {
            updateText(tunnelStatusView, "隧道：未知提供商（$providerId）")
            return
        }
        startTunnel(provider)
    }

    private fun showTunnelProviderDialog() {
        val providers = PublicTunnelProvider.entries
        val labels = providers.map { provider ->
            when (provider) {
                PublicTunnelProvider.TUNNL -> "tunnl.gg（SSH 22，首选）"
                PublicTunnelProvider.LOCALHOST_RUN -> "localhost.run（SSH 22，备选）"
                PublicTunnelProvider.PINGGY -> "Pinggy（SSH 443，备选）"
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择公网隧道提供商（P0-09 探针）")
            .setItems(labels) { _, which -> startTunnel(providers[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startTunnel(provider: PublicTunnelProvider) {
        if (tunnelClient != null) return
        lateinit var clientRef: PublicTunnelClient
        val client = PublicTunnelClient(port) { update ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && tunnelClient === clientRef) {
                    applyTunnelUpdate(update)
                }
            }
        }
        clientRef = client
        tunnelClient = client
        updateText(tunnelStatusView, "隧道：${provider.label} 连接中…")
        updateText(tunnelUrlView, "")
        tunnelButton.text = "停止公网隧道"
        client.start(provider)
    }

    private fun stopTunnel() {
        val client = tunnelClient
        tunnelClient = null
        client?.stop()
        updateText(tunnelStatusView, "隧道：已停止（公开地址已失效）")
        updateText(tunnelUrlView, "")
        tunnelButton.text = "公网隧道探针…"
    }

    private fun applyTunnelUpdate(update: TunnelUpdate) {
        updateText(tunnelStatusView, "隧道：${update.statusText}")
        updateText(tunnelUrlView, update.url ?: "")
    }

    private fun showSettingsDialog() {
        val current = service.interactionSettings()
        val settingsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun addSliderRow(
            initialValue: Int,
            maxValue: Int,
            format: (Int) -> String,
        ): SeekBar {
            val label = TextView(this).apply {
                text = format(initialValue)
                textSize = 14f
                setTextColor(Color.rgb(35, 45, 40))
                setPadding(0, dp(10), 0, 0)
            }
            val seekBar = SeekBar(this).apply {
                max = maxValue
                progress = initialValue
            }
            seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    label.text = format(progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
            settingsView.addView(label)
            settingsView.addView(seekBar)
            return seekBar
        }

        val waitBar = addSliderRow(
            initialValue = (current.foregroundWaitMs / 1000).coerceIn(0, 30),
            maxValue = 30,
        ) { progress -> "前台等待上限：${progress * 1000} ms（foregroundWaitMs）" }
        val retryBar = addSliderRow(
            initialValue = ((current.foregroundRetryAfterMs - 1000) / 1000).coerceIn(0, 29),
            maxValue = 29,
        ) { progress -> "重试间隔：${1000 + progress * 1000} ms（foregroundRetryAfterMs）" }
        val retriesBar = addSliderRow(
            initialValue = current.foregroundMaxRetries.coerceIn(0, 10),
            maxValue = 10,
        ) { progress -> "最大建议重试次数：$progress（foregroundMaxRetries）" }
        val notifySwitch = Switch(this).apply {
            text = "等待期间发送普通通知（foregroundNotify）"
            isChecked = current.foregroundNotify
            setPadding(0, dp(14), 0, 0)
        }
        settingsView.addView(notifySwitch)

        AlertDialog.Builder(this)
            .setTitle("前台等待设置（P0-08 探针）")
            .setView(settingsView)
            .setPositiveButton("保存") { _, _ ->
                val updated = ForegroundInteractionSettings(
                    foregroundWaitMs = waitBar.progress * 1000,
                    foregroundRetryAfterMs = 1000 + retryBar.progress * 1000,
                    foregroundMaxRetries = retriesBar.progress,
                    foregroundNotify = notifySwitch.isChecked,
                )
                service.updateInteractionSettings(updated)
                if (updated.foregroundNotify && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroy() {
        scope.cancel()
        tunnelClient?.stop()
        tunnelClient = null
        relayClient?.stop()
        relayClient = null
        if (::service.isInitialized) service.onStateChanged = null
        if (::service.isInitialized) service.stop()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PORT = "port"
        const val EXTRA_RELAY_TICKET = "relay_ticket"
        const val EXTRA_TUNNEL_PROVIDER = "tunnel_provider"
        const val CODE_CONTENT_DESCRIPTION = "handshake-code"
    }
}
