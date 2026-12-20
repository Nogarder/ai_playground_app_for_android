package com.aiplayground.host.probe.virtualorigin

import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Manual and instrumentation entry point for the P0-02 virtual-origin probe.
 * The status line remains visible above the embedded WebView.
 */
class VirtualOriginProbeActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runner: VirtualOriginProbeRunner

    val probeResult: Deferred<VirtualOriginProbeResult>
        get() = runner.result

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(248, 250, 247))
        }
        val status = TextView(this).apply {
            text = "P0-02 运行中…"
            textSize = 16f
            setTextColor(Color.rgb(27, 31, 28))
            setPadding(36, 28, 36, 16)
            tag = STATUS_TAG
        }
        val container = FrameLayout(this)
        root.addView(
            status,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(
            container,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        runner = VirtualOriginProbeRunner(this, container, status, scope)
        runner.start()
    }

    override fun onDestroy() {
        if (::runner.isInitialized) {
            runner.cleanup()
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val STATUS_TAG = "p0_02_status"
    }
}
