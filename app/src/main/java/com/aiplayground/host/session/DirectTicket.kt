package com.aiplayground.host.session

import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * PGT1 direct ticket builder (DESIGN 8.4). Tickets contain only reachable direct
 * routes (lan HTTP, direct HTTPS:443), never verification codes, long keys, relay
 * data or manuals. Base64URL is an encoding, not encryption.
 */
object DirectTicket {
    const val PREFIX = "PGT1."

    fun build(
        phoneId: String,
        name: String,
        lanUrls: List<String>,
        directUrls: List<String>,
        issuedAtMs: Long,
    ): String? {
        val lan = lanUrls.filter { isValidLanUrl(it) }.distinct()
        val direct = directUrls.filter { isValidDirectUrl(it) }.distinct()
        if (lan.isEmpty() && direct.isEmpty()) return null
        val issuedAt = Instant.ofEpochMilli(issuedAtMs).truncatedTo(ChronoUnit.SECONDS).toString()
        val payload = buildJsonObject {
            put("v", 1)
            put("kind", "pg-ticket")
            put("phoneId", phoneId)
            put("name", name)
            if (lan.isNotEmpty()) {
                putJsonArray("lan") { lan.forEach { add(it) } }
            }
            if (direct.isNotEmpty()) {
                putJsonArray("direct") { direct.forEach { add(it) } }
            }
            put("issuedAt", issuedAt)
        }
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
        return PREFIX + encoded
    }

    /** LAN route: http://host:port with no path (or "/" tolerated), query, fragment or userInfo. */
    fun isValidLanUrl(url: String): Boolean {
        val uri = parse(url) ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            return false
        }
        if (uri.port !in 1..65535) return false
        val path = uri.rawPath
        return path.isNullOrEmpty() || path == "/"
    }

    /** Direct public route: HTTPS on port 443 (or default port), optional path; no userInfo/query/fragment. */
    fun isValidDirectUrl(url: String): Boolean {
        val uri = parse(url) ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            return false
        }
        return uri.port == 443 || uri.port == -1
    }

    private fun parse(url: String): URI? = try {
        URI(url)
    } catch (_: Exception) {
        null
    }
}
