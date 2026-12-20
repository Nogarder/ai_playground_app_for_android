package com.aiplayground.host.settings

/** Supplies the current foreground waiting/retry settings to info/tool-spec/errors. */
fun interface ForegroundSettingsProvider {
    fun current(): ForegroundSettings
}
