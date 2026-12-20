package com.aiplayground.host.probe.render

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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class RenderAudioProbeActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runner: RenderAudioProbeRunner

    val probeResult: Deferred<RenderAudioProbeResult>
        get() = runner.result

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(15, 23, 32))
        }
        val status = TextView(this).apply {
            text = "P0-03 运行中…"
            textSize = 15f
            setTextColor(Color.rgb(238, 244, 239))
            setPadding(32, 24, 32, 14)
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
        runner = RenderAudioProbeRunner(this, container, status, scope)
        runner.start()
    }

    override fun onDestroy() {
        if (::runner.isInitialized) runner.cleanup()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val STATUS_TAG = "p0_03_status"
    }
}
