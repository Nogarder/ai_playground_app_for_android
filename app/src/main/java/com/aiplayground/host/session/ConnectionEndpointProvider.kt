package com.aiplayground.host.session

/**
 * Direct connection endpoints shown in handshake responses and PGT1 tickets.
 * Phase 1 normally has LAN addresses only; direct URLs are HTTPS 443 only.
 */
interface ConnectionEndpointProvider {
    val phoneId: String
    fun phoneName(): String
    fun lanBaseUrls(): List<String>
    fun directBaseUrls(): List<String> = emptyList()
}
