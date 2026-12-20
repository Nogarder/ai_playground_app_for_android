package com.aiplayground.host.session

import com.aiplayground.host.api.ApiErrors
import com.aiplayground.host.api.ApiException
import com.aiplayground.host.api.ErrorCode
import com.aiplayground.host.core.ApiContract
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class HandshakeClientInfo(
    val name: String,
    val platform: String? = null,
    val appVersion: String? = null,
)

data class HandshakeOutcome(
    val token: String,
    val clientId: String,
    val clientName: String,
)

data class ClientSnapshot(
    val clientId: String,
    val name: String,
    val platform: String?,
    val appVersion: String?,
    val createdAtMs: Long,
    val lastActivityMs: Long,
)

data class WindowSnapshot(
    val code: String,
    val expiresAtMs: Long,
    val remainingFailures: Int,
)

/**
 * In-memory connection/session authority (P1-12/P1-13):
 * - rotating 6-digit verification code derived from a 160-bit seed and 60s step,
 *   accepting the current and previous step;
 * - 10-minute window, 5 failure limit, success closes window, single client;
 * - 256-bit pgk_ long key stored only as a SHA-256 digest; token plaintext is
 *   returned once by handshake and never persisted or logged;
 * - closing/resetting clears client and digest immediately;
 * - handshake attempts are rate-limited per sliding window.
 *
 * All state is in memory and disappears with the process, as required.
 */
class ConnectionSession(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val randomBytes: (Int) -> ByteArray = { size ->
        ByteArray(size).also { SecureRandom().nextBytes(it) }
    },
    private val windowTtlMs: Long = DEFAULT_WINDOW_TTL_MS,
    private val codeStepMs: Long = DEFAULT_CODE_STEP_MS,
    private val maxFailures: Int = DEFAULT_MAX_FAILURES,
    private val maxHandshakeAttempts: Int = DEFAULT_MAX_HANDSHAKE_ATTEMPTS,
    private val handshakeRateWindowMs: Long = DEFAULT_HANDSHAKE_RATE_WINDOW_MS,
) {
    private data class ClientRecord(
        val clientId: String,
        val name: String,
        val platform: String?,
        val appVersion: String?,
        val createdAtMs: Long,
        val lastActivityMs: Long,
    )

    private val lock = Any()
    private var seed: ByteArray? = null
    private var windowOpenedAtMs: Long = 0L
    private var windowExpiresAtMs: Long = 0L
    private var failures: Int = 0
    private var client: ClientRecord? = null
    private var tokenDigest: ByteArray? = null
    private val handshakeAttempts = ArrayDeque<Long>()

    fun openWindow(nowMs: Long = clock()): WindowSnapshot = synchronized(lock) {
        if (client != null) throw clientLimitReached()
        openWindowLocked(nowMs)
        snapshotLocked(nowMs)
    }

    fun regenerateWindow(nowMs: Long = clock()): WindowSnapshot = synchronized(lock) {
        if (client != null) throw clientLimitReached()
        openWindowLocked(nowMs)
        snapshotLocked(nowMs)
    }

    /** Manual "close code window" from the host UI. Never closes an established client. */
    fun closeHandshakeWindow() = synchronized(lock) {
        clearWindowLocked()
    }

    /** UI "close connection": immediately revokes the long key and any pending window. */
    fun closeConnection() = synchronized(lock) {
        client = null
        tokenDigest = null
        clearWindowLocked()
    }

    /**
     * UI "reset connection": revoke existing client/key, then open a fresh
     * window if the connection itself remains active.
     */
    fun resetConnection(nowMs: Long = clock()): WindowSnapshot = synchronized(lock) {
        client = null
        tokenDigest = null
        openWindowLocked(nowMs)
        snapshotLocked(nowMs)
    }

    fun isClientConnected(): Boolean = synchronized(lock) { client != null }

    fun clientSnapshot(): ClientSnapshot? = synchronized(lock) {
        client?.let {
            ClientSnapshot(it.clientId, it.name, it.platform, it.appVersion, it.createdAtMs, it.lastActivityMs)
        }
    }

    fun windowSnapshot(nowMs: Long = clock()): WindowSnapshot? = synchronized(lock) {
        if (client != null || seed == null) return null
        if (nowMs >= windowExpiresAtMs) {
            clearWindowLocked()
            return null
        }
        snapshotLocked(nowMs)
    }

    /** Current code for host UI display; null if no open window or already expired. */
    fun currentCode(nowMs: Long = clock()): String? = windowSnapshot(nowMs)?.code

    /** Validates a handshake request and atomically establishes the single client. */
    fun handshake(
        protocolVersion: Int,
        code: String,
        clientName: String,
        platform: String? = null,
        appVersion: String? = null,
        nowMs: Long = clock(),
    ): HandshakeOutcome {
        if (protocolVersion != 1) {
            throw ApiException(
                status = 400,
                code = ErrorCode.UNSUPPORTED_PROTOCOL,
                message = "Unsupported handshake protocolVersion $protocolVersion.",
                hint = "Update the host app or use the connection guide for the supported protocol version.",
                details = buildJsonObject { putJsonArray("supported") { add(1) } },
            )
        }
        if (!codeRegex.matches(code)) {
            throw ApiErrors.badRequest(
                message = "code must be exactly 6 ASCII digits.",
                field = "code",
                reason = "invalid_format",
                hint = "Ask the user for the current 6-digit code shown on the phone; this format error does not consume an attempt.",
            )
        }
        val normalizedName = clientName.trim().filterNot { Character.isISOControl(it) }
        if (normalizedName.isEmpty() || normalizedName.length > MAX_CLIENT_NAME_LENGTH) {
            throw ApiErrors.badRequest(
                message = "client.name must be 1–$MAX_CLIENT_NAME_LENGTH characters after trimming/removing control characters.",
                field = "client.name",
                reason = "invalid_value",
                hint = "Set client.name to a short readable Agent name such as 'DSH on <host>'.",
            )
        }
        val normalizedPlatform = platform?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CLIENT_METADATA_LENGTH)
        val normalizedVersion = appVersion?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CLIENT_METADATA_LENGTH)

        synchronized(lock) {
            enforceRateLimitLocked(nowMs)
            if (client != null) throw clientLimitReached()
            val activeSeed = seed
            if (activeSeed == null) throw handshakeClosed()
            if (nowMs >= windowExpiresAtMs) {
                clearWindowLocked()
                throw handshakeClosed()
            }
            val currentStep = codeStepLocked(nowMs)
            val currentCandidate = codeForStep(activeSeed, currentStep)
            val previousCandidate = codeForStep(activeSeed, currentStep - 1)
            val supplied = code.toByteArray(Charsets.US_ASCII)
            val currentMatch = MessageDigest.isEqual(supplied, currentCandidate.toByteArray(Charsets.US_ASCII))
            val previousMatch = MessageDigest.isEqual(supplied, previousCandidate.toByteArray(Charsets.US_ASCII))
            if (!currentMatch && !previousMatch) {
                failures += 1
                if (failures >= maxFailures) {
                    clearWindowLocked()
                }
                throw codeInvalid()
            }

            val token = newTokenLocked()
            val clientId = newClientIdLocked()
            tokenDigest = sha256(token.toByteArray(Charsets.UTF_8))
            client = ClientRecord(
                clientId = clientId,
                name = normalizedName,
                platform = normalizedPlatform,
                appVersion = normalizedVersion,
                createdAtMs = nowMs,
                lastActivityMs = nowMs,
            )
            clearWindowLocked()
            return HandshakeOutcome(token = token, clientId = clientId, clientName = normalizedName)
        }
    }

    /**
     * Constant-time digest comparison against the single current client.
     * Updates lastActivityAt on success. Missing/revoked client always fails.
     */
    fun authorize(token: String?, nowMs: Long = clock()): Boolean = synchronized(lock) {
        val record = client ?: return false
        val expected = tokenDigest ?: return false
        if (token == null) return false
        val candidate = sha256(token.toByteArray(Charsets.UTF_8))
        val ok = MessageDigest.isEqual(candidate, expected)
        if (ok) {
            client = record.copy(lastActivityMs = nowMs)
        }
        ok
    }

    /** Close an idle connection; returns true if a client/window was active and was revoked. */
    fun closeIfIdle(nowMs: Long = clock(), idleTimeoutMs: Long): Boolean = synchronized(lock) {
        val record = client ?: return false
        if (nowMs - record.lastActivityMs < idleTimeoutMs) return false
        client = null
        tokenDigest = null
        clearWindowLocked()
        true
    }

    private fun openWindowLocked(nowMs: Long) {
        val freshSeed = randomBytes(SEED_BYTES)
        require(freshSeed.size == SEED_BYTES) { "seed generator must return $SEED_BYTES bytes" }
        seed = freshSeed
        windowOpenedAtMs = nowMs
        windowExpiresAtMs = nowMs + windowTtlMs
        failures = 0
    }

    private fun clearWindowLocked() {
        seed?.fill(0)
        seed = null
        windowOpenedAtMs = 0L
        windowExpiresAtMs = 0L
        failures = 0
    }

    /** Code time step is relative to window open, so a copied code stays valid for the whole window. */
    private fun codeStepLocked(nowMs: Long): Long =
        ((nowMs - windowOpenedAtMs).coerceAtLeast(0L)) / codeStepMs

    private fun snapshotLocked(nowMs: Long): WindowSnapshot {
        val activeSeed = seed ?: error("no active window")
        return WindowSnapshot(
            code = codeForStep(activeSeed, codeStepLocked(nowMs)),
            expiresAtMs = windowExpiresAtMs,
            remainingFailures = maxFailures - failures,
        )
    }

    private fun enforceRateLimitLocked(nowMs: Long) {
        while (handshakeAttempts.isNotEmpty() && handshakeAttempts.first() <= nowMs - handshakeRateWindowMs) {
            handshakeAttempts.removeFirst()
        }
        if (handshakeAttempts.size >= maxHandshakeAttempts) {
            val retryAfterMs = (handshakeAttempts.first() + handshakeRateWindowMs - nowMs).coerceAtLeast(1L)
            val retryAfterSeconds = ((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
            throw ApiException(
                status = 429,
                code = ErrorCode.TOO_MANY_REQUESTS,
                message = "Too many handshake attempts.",
                hint = "Wait ${retryAfterSeconds}s before trying again; ask the user for the latest code only once.",
                details = buildJsonObject { put("retryAfterSeconds", retryAfterSeconds) },
                headers = mapOf("Retry-After" to retryAfterSeconds.toString()),
            )
        }
        handshakeAttempts.addLast(nowMs)
    }

    private fun codeForStep(activeSeed: ByteArray, step: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(activeSeed, "HmacSHA256"))
        mac.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array())
        val digest = mac.doFinal()
        val value = ((digest[0].toLong() and 0xFF) shl 24) or
            ((digest[1].toLong() and 0xFF) shl 16) or
            ((digest[2].toLong() and 0xFF) shl 8) or
            (digest[3].toLong() and 0xFF)
        return (value % 1_000_000L).toString().padStart(6, '0')
    }

    private fun newTokenLocked(): String {
        val raw = randomBytes(TOKEN_BYTES)
        require(raw.size == TOKEN_BYTES) { "token generator must return $TOKEN_BYTES bytes" }
        return ApiContract.TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    private fun newClientIdLocked(): String {
        val raw = randomBytes(16)
        require(raw.size == 16) { "client id generator must return 16 bytes" }
        return "cli_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun codeInvalid(): ApiException = ApiException(
        status = 401,
        code = ErrorCode.CODE_INVALID,
        message = "The verification code is incorrect or expired.",
        hint = "Ask the user for the latest 6-digit code shown on the phone; do not guess and do not reuse old codes.",
    )

    private fun handshakeClosed(): ApiException = ApiException(
        status = 409,
        code = ErrorCode.HANDSHAKE_CLOSED,
        message = "The handshake window is not open.",
        hint = "Ask the user to tap 'Start connection' or 'Regenerate code' on the phone and copy a new connection prompt.",
    )

    private fun clientLimitReached(): ApiException = ApiException(
        status = 409,
        code = ErrorCode.CLIENT_LIMIT_REACHED,
        message = "A client is already connected; only one client is allowed at a time.",
        hint = "Ask the user to reset or close the connection on the phone, then copy a new prompt and handshake with a new code.",
    )

    companion object {
        const val DEFAULT_WINDOW_TTL_MS = 10 * 60 * 1000L
        const val DEFAULT_CODE_STEP_MS = 10 * 60 * 1000L
        const val DEFAULT_MAX_FAILURES = 5
        const val DEFAULT_MAX_HANDSHAKE_ATTEMPTS = 20
        const val DEFAULT_HANDSHAKE_RATE_WINDOW_MS = 10 * 1000L
        const val SEED_BYTES = 20
        const val TOKEN_BYTES = 32
        const val MAX_CLIENT_NAME_LENGTH = 64
        const val MAX_CLIENT_METADATA_LENGTH = 200
        private val codeRegex = Regex("^[0-9]{6}$")
    }
}
