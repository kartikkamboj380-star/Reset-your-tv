package com.tvresetbridge.core.security

import com.tvresetbridge.core.crypto.BridgeCrypto
import com.tvresetbridge.core.model.PairingChallengeResponse
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.model.ResetMethodType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

sealed class PairingResult {
    data class Success(
        val sessionId: String,
        val maskedSessionSecretHex: String,
        val serverProofHex: String,
        val serverTimeMs: Long,
        val phoneName: String,
        val phoneIp: String
    ) : PairingResult()

    data class Failure(
        val httpStatus: Int,
        val errorCode: String,
        val message: String
    ) : PairingResult()
}

sealed class AuthCheckResult {
    data class Authenticated(val session: ActiveSessionSnapshot) : AuthCheckResult()
    data class Rejected(val httpStatus: Int, val errorCode: String, val message: String) : AuthCheckResult()
}

data class ActiveSessionSnapshot(
    val sessionId: String,
    val phoneName: String,
    val phoneIp: String,
    val pairedAtMs: Long,
    val lastSeenAtMs: Long
)

data class PairingCodeState(
    val code: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val failedAttempts: Int,
    val isExpired: Boolean
) {
    fun remainingMs(nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0L)
}

/**
 * Thread-safe pairing state machine, anti-replay authenticator, and destructive-action
 * token manager for the TV Companion server.
 */
class PairingSessionManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onStateChanged: (() -> Unit)? = null
) {
    private data class PendingChallenge(
        val challengeId: String,
        val serverNonce: String,
        val clientNonce: String,
        val clientName: String,
        val clientIp: String,
        val expiresAtMs: Long
    )

    private class InternalSession(
        val sessionId: String,
        val sessionSecretHex: String,
        val phoneName: String,
        val phoneIp: String,
        val pairedAtMs: Long,
        var lastSeenAtMs: Long,
        var lastSequence: Long = 0L,
        val seenNonces: LinkedHashSet<String> = LinkedHashSet()
    ) {
        fun recordNonce(nonce: String) {
            if (seenNonces.size >= ProtocolConstants.NONCE_CACHE_SIZE) {
                val it = seenNonces.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            seenNonces.add(nonce)
        }

        fun toSnapshot(): ActiveSessionSnapshot = ActiveSessionSnapshot(
            sessionId = sessionId,
            phoneName = phoneName,
            phoneIp = phoneIp,
            pairedAtMs = pairedAtMs,
            lastSeenAtMs = lastSeenAtMs
        )
    }

    private data class ResetConfirmationToken(
        val token: String,
        val sessionId: String,
        val method: ResetMethodType,
        val expiresAtMs: Long,
        var consumed: Boolean = false
    )

    private val lock = Any()

    private var currentCode: String = BridgeCrypto.generatePairingCode()
    private var codeCreatedAtMs: Long = clockMs()
    private var codeExpiresAtMs: Long = codeCreatedAtMs + ProtocolConstants.PAIRING_TTL_MS
    private var failedAttemptsOnCode: Int = 0

    private val ipLockoutUntilMs = HashMap<String, Long>()
    private val challenges = HashMap<String, PendingChallenge>()
    private var activeSession: InternalSession? = null
    private var pendingResetToken: ResetConfirmationToken? = null
    private val auditLog = ArrayDeque<String>(48)

    init {
        appendAuditLocked("Generated initial 6-digit pairing code (TTL 5m)")
    }

    fun getPairingCodeState(): PairingCodeState = synchronized(lock) {
        val now = clockMs()
        PairingCodeState(
            code = currentCode,
            createdAtMs = codeCreatedAtMs,
            expiresAtMs = codeExpiresAtMs,
            failedAttempts = failedAttemptsOnCode,
            isExpired = now >= codeExpiresAtMs
        )
    }

    fun rotatePairingCode(reason: String = "Manual code refresh"): PairingCodeState {
        val state = synchronized(lock) {
            rotateCodeLocked(reason)
        }
        onStateChanged?.invoke()
        return state
    }

    fun getActiveSession(): ActiveSessionSnapshot? = synchronized(lock) {
        val now = clockMs()
        val session = activeSession ?: return@synchronized null
        if (now - session.lastSeenAtMs > ProtocolConstants.SESSION_IDLE_TIMEOUT_MS) {
            appendAuditLocked("Session ${session.sessionId.take(8)} expired after idle timeout")
            activeSession = null
            pendingResetToken = null
            return@synchronized null
        }
        session.toSnapshot()
    }

    fun disconnectActiveSession(reason: String = "Disconnected by user") {
        val changed = synchronized(lock) {
            if (activeSession != null) {
                appendAuditLocked("Session disconnected (${activeSession?.phoneName}): $reason")
                activeSession = null
                pendingResetToken = null
                rotateCodeLocked("Post-disconnect code rotation")
                true
            } else {
                false
            }
        }
        if (changed) onStateChanged?.invoke()
    }

    fun getRecentAuditEvents(): List<String> = synchronized(lock) {
        auditLog.toList()
    }

    fun recordAuditEvent(message: String) {
        synchronized(lock) {
            appendAuditLocked(message)
        }
        onStateChanged?.invoke()
    }

    fun issueChallenge(
        clientIp: String,
        clientName: String,
        clientNonce: String
    ): Result<PairingChallengeResponse> = synchronized(lock) {
        val now = clockMs()
        pruneExpiredChallengesLocked(now)

        val lockoutUntil = ipLockoutUntilMs[clientIp] ?: 0L
        if (now < lockoutUntil) {
            val waitSec = ((lockoutUntil - now) + 999L) / 1000L
            appendAuditLocked("Blocked pairing challenge during cooldown from $clientIp (${waitSec}s left)")
            return@synchronized Result.failure(
                IllegalStateException("Too many failed attempts. Wait ${waitSec}s and check the new code on TV.")
            )
        }

        if (now >= codeExpiresAtMs) {
            appendAuditLocked("Rejected pairing challenge from $clientIp: TV pairing code expired")
            return@synchronized Result.failure(
                IllegalStateException("Pairing code on TV has expired. Press 'New Pairing Code' on the TV.")
            )
        }

        if (clientNonce.length < 16 || clientNonce.length > 128) {
            return@synchronized Result.failure(IllegalArgumentException("Invalid client nonce length"))
        }

        // Cap active challenges to prevent memory exhaustion on 512 MB TV
        if (challenges.size >= 16) {
            challenges.clear()
        }

        val challengeId = BridgeCrypto.generateRandomHex(12)
        val serverNonce = BridgeCrypto.generateRandomHex(16)
        val safeName = clientName.trim().ifEmpty { "Android Phone" }.take(48)

        challenges[challengeId] = PendingChallenge(
            challengeId = challengeId,
            serverNonce = serverNonce,
            clientNonce = clientNonce,
            clientName = safeName,
            clientIp = clientIp,
            expiresAtMs = now + ProtocolConstants.CHALLENGE_TTL_MS
        )

        Result.success(
            PairingChallengeResponse(
                challengeId = challengeId,
                serverNonce = serverNonce,
                serverTimeMs = now,
                expiresInMs = ProtocolConstants.CHALLENGE_TTL_MS
            )
        )
    }

    fun verifyPairing(
        challengeId: String,
        clientIp: String,
        clientProofHex: String,
        tlsCertFingerprintSha256: String
    ): PairingResult {
        var notify = false
        val result = synchronized(lock) {
            val now = clockMs()
            pruneExpiredChallengesLocked(now)

            val lockoutUntil = ipLockoutUntilMs[clientIp] ?: 0L
            if (now < lockoutUntil) {
                val waitSec = ((lockoutUntil - now) + 999L) / 1000L
                return@synchronized PairingResult.Failure(
                    httpStatus = 429,
                    errorCode = "PAIRING_LOCKED_OUT",
                    message = "Pairing locked out for ${waitSec}s after repeated invalid codes."
                )
            }

            val challenge = challenges.remove(challengeId)
                ?: return@synchronized PairingResult.Failure(
                    httpStatus = 400,
                    errorCode = "CHALLENGE_EXPIRED",
                    message = "Pairing challenge expired or unknown. Retry pairing."
                )

            if (challenge.clientIp != clientIp) {
                appendAuditLocked("Rejected pairing verify: IP mismatch (${challenge.clientIp} vs $clientIp)")
                return@synchronized PairingResult.Failure(
                    httpStatus = 403,
                    errorCode = "IP_MISMATCH",
                    message = "Client IP changed during pairing handshake."
                )
            }

            if (now >= codeExpiresAtMs) {
                appendAuditLocked("Rejected pairing verify from $clientIp: pairing code expired")
                return@synchronized PairingResult.Failure(
                    httpStatus = 410,
                    errorCode = "CODE_EXPIRED",
                    message = "TV pairing code has expired. Generate a fresh code on the TV."
                )
            }

            val derivedKey = BridgeCrypto.derivePairingKey(
                pairingCode = currentCode,
                challengeId = challenge.challengeId,
                serverNonce = challenge.serverNonce,
                clientNonce = challenge.clientNonce,
                tlsCertFingerprintSha256 = tlsCertFingerprintSha256
            )

            val expectedClientProof = BridgeCrypto.computeClientPairingProof(
                derivedKey = derivedKey,
                challengeId = challenge.challengeId,
                clientNonce = challenge.clientNonce,
                serverNonce = challenge.serverNonce,
                tlsCertFingerprintSha256 = tlsCertFingerprintSha256
            )

            if (!BridgeCrypto.constantTimeEquals(expectedClientProof, clientProofHex)) {
                failedAttemptsOnCode++
                notify = true
                if (failedAttemptsOnCode >= ProtocolConstants.MAX_FAILED_PAIRING_ATTEMPTS) {
                    ipLockoutUntilMs[clientIp] = now + ProtocolConstants.PAIRING_LOCKOUT_MS
                    rotateCodeLocked("Auto-rotated after ${ProtocolConstants.MAX_FAILED_PAIRING_ATTEMPTS} invalid pairing attempts")
                    appendAuditLocked("SECURITY: Burned pairing code & locked out $clientIp for 15s")
                    return@synchronized PairingResult.Failure(
                        httpStatus = 429,
                        errorCode = "INVALID_CODE_ROTATED",
                        message = "Invalid pairing code (3/3). Code rotated on TV and locked out for 15s."
                    )
                } else {
                    val attemptMsg = "Invalid pairing code ($failedAttemptsOnCode/${ProtocolConstants.MAX_FAILED_PAIRING_ATTEMPTS})"
                    appendAuditLocked("SECURITY: $attemptMsg from $clientIp")
                    return@synchronized PairingResult.Failure(
                        httpStatus = 401,
                        errorCode = "INVALID_PAIRING_CODE",
                        message = "$attemptMsg. Check the 6-digit code displayed on the TV."
                    )
                }
            }

            val sessionId = BridgeCrypto.generateRandomHex(16)
            val rawSecret = BridgeCrypto.fromHex(BridgeCrypto.generateRandomHex(32))
            val sessionSecretHex = BridgeCrypto.toHex(rawSecret)
            val maskedSecretHex = BridgeCrypto.maskSessionSecret(derivedKey, rawSecret, challenge.challengeId)
            val serverProofHex = BridgeCrypto.computeServerPairingProof(
                derivedKey = derivedKey,
                challengeId = challenge.challengeId,
                sessionId = sessionId,
                clientNonce = challenge.clientNonce,
                serverNonce = challenge.serverNonce,
                tlsCertFingerprintSha256 = tlsCertFingerprintSha256
            )

            activeSession = InternalSession(
                sessionId = sessionId,
                sessionSecretHex = sessionSecretHex,
                phoneName = challenge.clientName,
                phoneIp = clientIp,
                pairedAtMs = now,
                lastSeenAtMs = now
            )
            pendingResetToken = null
            // Single-use pairing code: immediately rotate after successful pairing
            rotateCodeLocked("Consumed by ${challenge.clientName}")
            appendAuditLocked("Paired securely with '${challenge.clientName}' ($clientIp)")
            notify = true

            PairingResult.Success(
                sessionId = sessionId,
                maskedSessionSecretHex = maskedSecretHex,
                serverProofHex = serverProofHex,
                serverTimeMs = now,
                phoneName = challenge.clientName,
                phoneIp = clientIp
            )
        }
        if (notify) onStateChanged?.invoke()
        return result
    }

    fun authenticateRequest(
        sessionId: String?,
        clientIp: String,
        method: String,
        path: String,
        timestampHeader: String?,
        sequenceHeader: String?,
        nonceHeader: String?,
        signatureHeader: String?,
        bodyBytes: ByteArray,
        tlsCertFingerprintSha256: String
    ): AuthCheckResult = synchronized(lock) {
        val now = clockMs()
        val session = activeSession
            ?: return@synchronized AuthCheckResult.Rejected(
                401,
                "NO_ACTIVE_SESSION",
                "TV has no active paired session. Pair with the 6-digit code first."
            )

        if (now - session.lastSeenAtMs > ProtocolConstants.SESSION_IDLE_TIMEOUT_MS) {
            activeSession = null
            pendingResetToken = null
            appendAuditLocked("Rejected request: session expired due to inactivity")
            return@synchronized AuthCheckResult.Rejected(
                401,
                "SESSION_EXPIRED",
                "Pairing session expired due to inactivity. Please pair again."
            )
        }

        if (sessionId.isNullOrBlank() || !BridgeCrypto.constantTimeEquals(session.sessionId, sessionId)) {
            return@synchronized AuthCheckResult.Rejected(
                401,
                "INVALID_SESSION",
                "Unknown or superseded session token."
            )
        }

        if (session.phoneIp != clientIp) {
            appendAuditLocked("SECURITY: Rejected session request from unexpected IP $clientIp (expected ${session.phoneIp})")
            return@synchronized AuthCheckResult.Rejected(
                403,
                "SESSION_IP_MISMATCH",
                "Session is bound to ${session.phoneIp}."
            )
        }

        val timestampMs = timestampHeader?.toLongOrNull()
            ?: return@synchronized AuthCheckResult.Rejected(400, "MISSING_TIMESTAMP", "Missing request timestamp.")

        if (abs(now - timestampMs) > ProtocolConstants.REPLAY_WINDOW_MS) {
            appendAuditLocked("SECURITY: Rejected out-of-window timestamp (skew=${now - timestampMs}ms)")
            return@synchronized AuthCheckResult.Rejected(
                401,
                "TIMESTAMP_OUT_OF_WINDOW",
                "Request timestamp outside ±60s replay protection window."
            )
        }

        val seq = sequenceHeader?.toLongOrNull()
            ?: return@synchronized AuthCheckResult.Rejected(400, "MISSING_SEQ", "Missing sequence header.")

        if (seq <= session.lastSequence) {
            appendAuditLocked("SECURITY: Replay blocked — sequence $seq <= ${session.lastSequence}")
            return@synchronized AuthCheckResult.Rejected(
                409,
                "REPLAY_DETECTED_SEQ",
                "Replay attack blocked: non-increasing sequence number."
            )
        }

        val nonce = nonceHeader?.trim().orEmpty()
        if (nonce.length < 16 || nonce.length > 128) {
            return@synchronized AuthCheckResult.Rejected(400, "INVALID_NONCE", "Malformed request nonce.")
        }

        if (nonce in session.seenNonces) {
            appendAuditLocked("SECURITY: Replay blocked — duplicate nonce")
            return@synchronized AuthCheckResult.Rejected(
                409,
                "REPLAY_DETECTED_NONCE",
                "Replay attack blocked: duplicate nonce."
            )
        }

        if (signatureHeader.isNullOrBlank()) {
            return@synchronized AuthCheckResult.Rejected(401, "MISSING_SIGNATURE", "Missing HMAC signature.")
        }

        val expectedSig = BridgeCrypto.computeRequestSignature(
            sessionSecretHex = session.sessionSecretHex,
            method = method,
            path = path,
            timestampMs = timestampMs,
            sequence = seq,
            nonce = nonce,
            bodyBytes = bodyBytes,
            tlsCertFingerprintSha256 = tlsCertFingerprintSha256
        )

        if (!BridgeCrypto.constantTimeEquals(expectedSig, signatureHeader)) {
            appendAuditLocked("SECURITY: Invalid HMAC signature on $method $path from $clientIp")
            return@synchronized AuthCheckResult.Rejected(
                401,
                "INVALID_SIGNATURE",
                "Request HMAC verification failed."
            )
        }

        session.lastSequence = seq
        session.lastSeenAtMs = now
        session.recordNonce(nonce)
        AuthCheckResult.Authenticated(session.toSnapshot())
    }

    fun issueResetConfirmationToken(sessionId: String, method: ResetMethodType): String = synchronized(lock) {
        val now = clockMs()
        val token = BridgeCrypto.generateRandomHex(20)
        pendingResetToken = ResetConfirmationToken(
            token = token,
            sessionId = sessionId,
            method = method,
            expiresAtMs = now + ProtocolConstants.RESET_TOKEN_TTL_MS,
            consumed = false
        )
        appendAuditLocked("Issued 60s reset confirmation token for ${method.name}")
        token
    }

    fun consumeResetConfirmationToken(
        sessionId: String,
        token: String?,
        expectedMethod: ResetMethodType
    ): Result<Unit> = synchronized(lock) {
        val now = clockMs()
        val pending = pendingResetToken
            ?: return@synchronized Result.failure(IllegalStateException("No reset preparation token active."))

        if (pending.consumed) {
            return@synchronized Result.failure(IllegalStateException("Reset confirmation token already used."))
        }
        if (now >= pending.expiresAtMs) {
            pendingResetToken = null
            return@synchronized Result.failure(IllegalStateException("Reset confirmation token expired (60s limit)."))
        }
        if (!BridgeCrypto.constantTimeEquals(pending.sessionId, sessionId) ||
            token.isNullOrBlank() ||
            !BridgeCrypto.constantTimeEquals(pending.token, token)
        ) {
            appendAuditLocked("SECURITY: Invalid reset confirmation token presented")
            return@synchronized Result.failure(IllegalStateException("Invalid reset confirmation token."))
        }
        if (pending.method != expectedMethod) {
            return@synchronized Result.failure(IllegalStateException("Reset method mismatch."))
        }

        pending.consumed = true
        pendingResetToken = null
        appendAuditLocked("CRITICAL: Verified single-use reset confirmation token for ${expectedMethod.name}")
        Result.success(Unit)
    }

    private fun rotateCodeLocked(reason: String): PairingCodeState {
        val now = clockMs()
        currentCode = BridgeCrypto.generatePairingCode()
        codeCreatedAtMs = now
        codeExpiresAtMs = now + ProtocolConstants.PAIRING_TTL_MS
        failedAttemptsOnCode = 0
        challenges.clear()
        appendAuditLocked("Pairing code rotated: $reason")
        return PairingCodeState(
            code = currentCode,
            createdAtMs = codeCreatedAtMs,
            expiresAtMs = codeExpiresAtMs,
            failedAttempts = 0,
            isExpired = false
        )
    }

    private fun pruneExpiredChallengesLocked(now: Long) {
        val it = challenges.entries.iterator()
        while (it.hasNext()) {
            if (now >= it.next().value.expiresAtMs) {
                it.remove()
            }
        }
        val lockIt = ipLockoutUntilMs.entries.iterator()
        while (lockIt.hasNext()) {
            if (now >= lockIt.next().value) {
                lockIt.remove()
            }
        }
    }

    private fun appendAuditLocked(event: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clockMs()))
        if (auditLog.size >= 40) {
            auditLog.removeFirst()
        }
        auditLog.addLast("[$stamp] $event")
    }
}
