package com.aiplayground.host.probe.render

import com.aiplayground.host.probe.virtualorigin.ProbeCheck

data class RenderAudioProbeResult(
    val checks: List<ProbeCheck>,
    val passed: Boolean,
) {
    val passedCount: Int
        get() = checks.count { it.passed }

    fun failureSummary(limit: Int = 3): String =
        checks.asSequence()
            .filterNot { it.passed }
            .take(limit)
            .joinToString("; ") { "${it.name}: ${it.detail}" }
}
