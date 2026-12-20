package com.aiplayground.host.settings

/**
 * User-configurable foreground waiting / retry guidance (contract 1.4, 1.7).
 * The server clamps persisted values into these ranges; Agent retry suggestions
 * are never enforced server-side.
 */
data class ForegroundSettings(
    val foregroundWaitMs: Int = DEFAULT_FOREGROUND_WAIT_MS,
    val foregroundRetryAfterMs: Int = DEFAULT_FOREGROUND_RETRY_AFTER_MS,
    val foregroundMaxRetries: Int = DEFAULT_FOREGROUND_MAX_RETRIES,
    val foregroundNotify: Boolean = DEFAULT_FOREGROUND_NOTIFY,
) {
    /** Effective wait for one request: the user setting is a ceiling; request can only lower it. */
    fun effectiveWaitMs(requested: Int?): Int {
        if (requested == null) return foregroundWaitMs
        return minOf(maxOf(requested, 0), foregroundWaitMs)
    }

    fun clamped(): ForegroundSettings = copy(
        foregroundWaitMs = foregroundWaitMs.coerceIn(MIN_FOREGROUND_WAIT_MS, MAX_FOREGROUND_WAIT_MS),
        foregroundRetryAfterMs = foregroundRetryAfterMs.coerceIn(
            MIN_FOREGROUND_RETRY_AFTER_MS,
            MAX_FOREGROUND_RETRY_AFTER_MS,
        ),
        foregroundMaxRetries = foregroundMaxRetries.coerceIn(0, MAX_FOREGROUND_MAX_RETRIES),
    )

    companion object {
        const val DEFAULT_FOREGROUND_WAIT_MS = 15_000
        const val DEFAULT_FOREGROUND_RETRY_AFTER_MS = 5_000
        const val DEFAULT_FOREGROUND_MAX_RETRIES = 5
        const val DEFAULT_FOREGROUND_NOTIFY = true
        const val MIN_FOREGROUND_WAIT_MS = 0
        const val MAX_FOREGROUND_WAIT_MS = 30_000
        const val MIN_FOREGROUND_RETRY_AFTER_MS = 1_000
        const val MAX_FOREGROUND_RETRY_AFTER_MS = 30_000
        const val MAX_FOREGROUND_MAX_RETRIES = 10

        val DEFAULTS = ForegroundSettings()
    }
}
