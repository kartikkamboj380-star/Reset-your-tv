package com.tvresetbridge.core.crypto

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for pairing key derivation, mutual authentication,
 * session signing, and anti-replay HMAC verification.
 *
 * Uses RFC 8018 PBKDF2-HMAC-SHA256 over standard JCA HmacSHA256 so behavior is
 * bit-for-bit identical across Android 7.0 (API 24) through Android 15 and JVM.
 */
object BridgeCrypto {
    private const val HMAC_ALG = "HmacSHA256"
    private const val PBKDF2_ITERATIONS = 20_000
    private const val DERIVED_KEY_BYTES = 32

    private val secureRandom = SecureRandom()

    fun generatePairingCode(): String {
        val value = secureRandom.nextInt(1_000_000)
        return String.format(Locale.US, "%06d", value)
    }

    fun generateRandomHex(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return toHex(bytes)
    }

    fun sha256Hex(data: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return toHex(md.digest(data))
    }

    fun sha256Hex(text: String): String =
        sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    /**
     * Derives a 256-bit pairing key bound to the 6-digit code, challenge ID,
     * client/server nonces, and the server's TLS certificate SHA-256 fingerprint
     * to prevent active MITM substitution on untrusted local Wi-Fi.
     */
    fun derivePairingKey(
        pairingCode: String,
        challengeId: String,
        serverNonce: String,
        clientNonce: String,
        tlsCertFingerprintSha256: String
    ): ByteArray {
        val normalizedCode = pairingCode.filter { it.isDigit() }
        val normalizedCert = tlsCertFingerprintSha256.lowercase(Locale.US)
        val saltString = "TVResetBridge-v1|$challengeId|$serverNonce|$clientNonce|$normalizedCert"
        return pbkdf2HmacSha256(
            password = normalizedCode.toByteArray(StandardCharsets.UTF_8),
            salt = saltString.toByteArray(StandardCharsets.UTF_8),
            iterations = PBKDF2_ITERATIONS,
            dkLen = DERIVED_KEY_BYTES
        )
    }

    fun computeClientPairingProof(
        derivedKey: ByteArray,
        challengeId: String,
        clientNonce: String,
        serverNonce: String,
        tlsCertFingerprintSha256: String
    ): String {
        val msg = "CLIENT_PROOF|$challengeId|$clientNonce|$serverNonce|${tlsCertFingerprintSha256.lowercase(Locale.US)}"
        return hmacSha256Hex(derivedKey, msg)
    }

    fun computeServerPairingProof(
        derivedKey: ByteArray,
        challengeId: String,
        sessionId: String,
        clientNonce: String,
        serverNonce: String,
        tlsCertFingerprintSha256: String
    ): String {
        val msg = "SERVER_PROOF|$challengeId|$sessionId|$clientNonce|$serverNonce|${tlsCertFingerprintSha256.lowercase(Locale.US)}"
        return hmacSha256Hex(derivedKey, msg)
    }

    /**
     * Encrypts (XORs with domain-separated HMAC stream) the 32-byte session secret
     * using the pairing-derived key so even inside TLS, knowledge of the 6-digit
     * pairing code is required to recover the session secret.
     */
    fun maskSessionSecret(derivedKey: ByteArray, rawSecret: ByteArray, challengeId: String): String {
        require(rawSecret.size == 32) { "Session secret must be 32 bytes" }
        val mask = hmacSha256Bytes(derivedKey, "SESSION_MASK|$challengeId")
        val out = ByteArray(32)
        for (i in 0 until 32) {
            out[i] = (rawSecret[i].toInt() xor mask[i].toInt()).toByte()
        }
        return toHex(out)
    }

    fun unmaskSessionSecret(derivedKey: ByteArray, maskedSecretHex: String, challengeId: String): String {
        val masked = fromHex(maskedSecretHex)
        require(masked.size == 32) { "Invalid masked session secret length" }
        val mask = hmacSha256Bytes(derivedKey, "SESSION_MASK|$challengeId")
        val out = ByteArray(32)
        for (i in 0 until 32) {
            out[i] = (masked[i].toInt() xor mask[i].toInt()).toByte()
        }
        return toHex(out)
    }

    fun computeRequestSignature(
        sessionSecretHex: String,
        method: String,
        path: String,
        timestampMs: Long,
        sequence: Long,
        nonce: String,
        bodyBytes: ByteArray,
        tlsCertFingerprintSha256: String
    ): String {
        val keyBytes = fromHex(sessionSecretHex)
        val bodyHash = sha256Hex(bodyBytes)
        val canonical = "${method.uppercase(Locale.US)}|$path|$timestampMs|$sequence|$nonce|$bodyHash|${tlsCertFingerprintSha256.lowercase(Locale.US)}"
        return hmacSha256Hex(keyBytes, canonical)
    }

    fun hmacSha256Hex(key: ByteArray, message: String): String =
        toHex(hmacSha256Bytes(key, message))

    private fun hmacSha256Bytes(key: ByteArray, message: String): ByteArray {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(key, HMAC_ALG))
        return mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8)
        val bBytes = b.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(aBytes, bBytes)
    }

    /**
     * Pure RFC 8018 §5.2 PBKDF2-HMAC-SHA256 implementation.
     */
    internal fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int
    ): ByteArray {
        require(iterations >= 1) { "Iterations must be >= 1" }
        val mac = Mac.getInstance(HMAC_ALG)
        val keySpec = SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, HMAC_ALG)
        mac.init(keySpec)

        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val result = ByteArray(dkLen)
        val saltPlusBlock = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, saltPlusBlock, 0, salt.size)

        var offset = 0
        for (blockIndex in 1..blocks) {
            saltPlusBlock[salt.size] = ((blockIndex ushr 24) and 0xFF).toByte()
            saltPlusBlock[salt.size + 1] = ((blockIndex ushr 16) and 0xFF).toByte()
            saltPlusBlock[salt.size + 2] = ((blockIndex ushr 8) and 0xFF).toByte()
            saltPlusBlock[salt.size + 3] = (blockIndex and 0xFF).toByte()

            var u = mac.doFinal(saltPlusBlock)
            val t = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (k in 0 until hLen) {
                    t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
                }
            }
            val copyLen = minOf(hLen, dkLen - offset)
            System.arraycopy(t, 0, result, offset, copyLen)
            offset += copyLen
        }
        return result
    }

    fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }

    fun fromHex(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd-length hex string" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex digit at index ${i * 2}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
