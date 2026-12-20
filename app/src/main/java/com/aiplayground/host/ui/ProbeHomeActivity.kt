package com.aiplayground.host.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.aiplayground.host.probe.EnvironmentProbe

/** Developer-only probe launcher, reachable from debug Settings; kept for Phase 0 regression checks. */
class ProbeHomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val snapshot = EnvironmentProbe.collect(applicationContext)
        setContent {
            AIPlaygroundTheme {
                ProbeHomeScreen(snapshot = snapshot)
            }
        }
    }
}
