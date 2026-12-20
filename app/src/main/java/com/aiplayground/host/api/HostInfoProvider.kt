package com.aiplayground.host.api

import kotlinx.serialization.json.JsonObject

/**
 * Host environment data for GET /info. The Android implementation probes
 * WebView/GPU/display/runtime; JVM tests supply a fake.
 */
interface HostInfoProvider {
    fun device(): JsonObject
    fun features(): JsonObject
    fun gpu(): JsonObject
    fun display(): JsonObject
    fun runtime(): JsonObject
}
