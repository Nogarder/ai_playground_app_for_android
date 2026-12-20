package com.aiplayground.host.probe.virtualorigin

data class ProbeCheck(
    val name: String,
    val passed: Boolean,
    val detail: String = "",
)

data class VirtualOriginProbeResult(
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
