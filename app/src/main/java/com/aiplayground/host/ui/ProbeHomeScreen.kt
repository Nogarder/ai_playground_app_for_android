package com.aiplayground.host.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aiplayground.host.probe.EnvironmentSnapshot
import com.aiplayground.host.probe.camera.CameraProbeActivity
import com.aiplayground.host.probe.protocol.LocalProtocolProbeActivity
import com.aiplayground.host.probe.render.RenderAudioProbeActivity
import com.aiplayground.host.probe.screenshot.ScreenshotProbeActivity
import com.aiplayground.host.probe.virtualorigin.VirtualOriginProbeActivity

const val PROBE_ROOT_TAG = "probe_root"
const val PROBE_PACKAGE_TAG = "probe_package"
const val PROBE_WEBVIEW_TAG = "probe_webview"

@Composable
fun ProbeHomeScreen(snapshot: EnvironmentSnapshot) {
    val context = LocalContext.current
    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag(PROBE_ROOT_TAG),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "AI Playground",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Phase 0 探针",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.secondary,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "当前阶段只验证安装和运行环境，尚未开启连接服务。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = {
                    context.startActivity(Intent(context, VirtualOriginProbeActivity::class.java))
                },
                modifier = Modifier.testTag("open_v4_probe"),
            ) {
                Text("打开 P0-02 虚拟源探针")
            }
            Button(
                onClick = {
                    context.startActivity(Intent(context, RenderAudioProbeActivity::class.java))
                },
                modifier = Modifier.testTag("open_p0_03_probe"),
            ) {
                Text("打开 P0-03 渲染/音频探针")
            }
            Button(
                onClick = {
                    context.startActivity(Intent(context, CameraProbeActivity::class.java))
                },
                modifier = Modifier.testTag("open_p0_04_probe"),
            ) {
                Text("打开 P0-04 相机探针")
            }
            Button(
                onClick = {
                    context.startActivity(Intent(context, ScreenshotProbeActivity::class.java))
                },
                modifier = Modifier.testTag("open_p0_05_probe"),
            ) {
                Text("打开 P0-05 截图探针")
            }
            Button(
                onClick = {
                    context.startActivity(Intent(context, LocalProtocolProbeActivity::class.java))
                },
                modifier = Modifier.testTag("open_p0_06_probe"),
            ) {
                Text("打开 P0-06 本地协议探针")
            }
            Spacer(modifier = Modifier.height(12.dp))
            ProbeRow(
                label = "应用包名",
                value = snapshot.appPackage,
                modifier = Modifier.testTag(PROBE_PACKAGE_TAG),
            )
            ProbeRow(label = "构建版本", value = snapshot.appVersionName)
            ProbeRow(label = "设备", value = "${snapshot.manufacturer} ${snapshot.model}")
            ProbeRow(label = "Android", value = "${snapshot.androidRelease} (SDK ${snapshot.sdkInt})")
            ProbeRow(
                label = "WebView 提供方",
                value = snapshot.webViewPackage,
                modifier = Modifier.testTag(PROBE_WEBVIEW_TAG),
            )
            ProbeRow(label = "WebView 版本", value = snapshot.webViewVersionName)
            ProbeRow(label = "WebView versionCode", value = snapshot.webViewVersionCode.toString())
        }
    }
}

@Composable
private fun ProbeRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}
