package com.tvresetbridge.core.net

import com.tvresetbridge.core.crypto.BridgeCrypto
import com.tvresetbridge.core.crypto.SelfSignedTlsProvider
import com.tvresetbridge.core.json.BridgeJsonCodec
import com.tvresetbridge.core.json.JsonObj
import com.tvresetbridge.core.json.MiniJson
import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.PairingVerifyResponse
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.model.PublicPingResponse
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetPrepareResponse
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.core.security.LanSecurityValidator
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

class BridgeApiException(
    val httpStatus: Int,
    val errorCode: String,
    override val message: String,
    val isNetworkError: Boolean = false
) : Exception(message)

data class TvLiveStatus(
    val device: TvDeviceInfo,
    val storage: StorageSnapshot,
    val memory: MemorySnapshot,
    val resetCapability: ResetCapabilityReport,
    val roundTripMs: Long
)

/**
 * Certificate-pinned TLS client for the Phone Controller App.
 */
class BridgeHttpClient(
    val host: String,
    val port: Int,
    private val allowLoopback: Boolean = true
) {
    companion object {
        private const val MAX_RESPONSE_BODY_BYTES = 524_288 // 512 KB
    }

    private val clientTls = SelfSignedTlsProvider.PinnedClientTls(null)
    private val sequenceCounter = AtomicLong(0L)

    @Volatile
    var sessionId: String? = null
        private set

    @Volatile
    private var sessionSecretHex: String? = null

    @Volatile
    var pinnedCertFingerprintSha256: String? = null
        private set

    @Volatile
    private var clockOffsetMs: Long = 0L

    val isPaired: Boolean
        get() = !sessionId.isNullOrBlank() && !sessionSecretHex.isNullOrBlank()

    fun ping(): PublicPingResponse {
        val (status, json, _) = executeRaw("GET", "/api/v1/ping", null, authenticated = false)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodePublicPing(json)
    }

    /**
     * Performs mutual PBKDF2-HMAC-SHA256 pairing bound to the TV's X.509 certificate
     * SHA-256 fingerprint, then pins that certificate for all subsequent requests.
     */
    fun pair(pairingCode: String, phoneDisplayName: String): PairingVerifyResponse {
        val cleanCode = pairingCode.filter { it.isDigit() }
        if (cleanCode.length != ProtocolConstants.PAIRING_CODE_DIGITS) {
            throw BridgeApiException(400, "MALFORMED_CODE", "Enter all 6 digits displayed on the TV.")
        }

        // Reset any stale pin before new handshake
        clientTls.expectedFingerprint = null
        val clientNonce = BridgeCrypto.generateRandomHex(16)
        val challengeReq = JsonObj()
            .put("phoneName", phoneDisplayName.trim().ifEmpty { "Android Phone" })
            .put("clientNonce", clientNonce)

        val (chStatus, chJson, observedCertFp) = executeRaw(
            method = "POST",
            path = "/api/v1/pair/challenge",
            body = challengeReq,
            authenticated = false
        )
        if (chStatus != 200) {
            throw toApiException(chStatus, chJson)
        }
        val certFp = observedCertFp
            ?: throw BridgeApiException(0, "TLS_NO_CERT", "Could not read TV TLS certificate.", isNetworkError = true)

        // Pin the certificate observed during challenge before sending verification proof
        clientTls.expectedFingerprint = certFp
        val challenge = BridgeJsonCodec.decodeChallenge(chJson)

        val derivedKey = BridgeCrypto.derivePairingKey(
            pairingCode = cleanCode,
            challengeId = challenge.challengeId,
            serverNonce = challenge.serverNonce,
            clientNonce = clientNonce,
            tlsCertFingerprintSha256 = certFp
        )

        val clientProof = BridgeCrypto.computeClientPairingProof(
            derivedKey = derivedKey,
            challengeId = challenge.challengeId,
            clientNonce = clientNonce,
            serverNonce = challenge.serverNonce,
            tlsCertFingerprintSha256 = certFp
        )

        val verifyReq = JsonObj()
            .put("challengeId", challenge.challengeId)
            .put("clientProofHex", clientProof)

        val (vStatus, vJson, _) = executeRaw(
            method = "POST",
            path = "/api/v1/pair/verify",
            body = verifyReq,
            authenticated = false
        )
        if (vStatus != 200) {
            clientTls.expectedFingerprint = null
            throw toApiException(vStatus, vJson)
        }

        val verifyResp = BridgeJsonCodec.decodePairingVerify(vJson)

        // Mutual auth: verify the TV actually possesses the same 6-digit pairing code
        val expectedServerProof = BridgeCrypto.computeServerPairingProof(
            derivedKey = derivedKey,
            challengeId = challenge.challengeId,
            sessionId = verifyResp.sessionId,
            clientNonce = clientNonce,
            serverNonce = challenge.serverNonce,
            tlsCertFingerprintSha256 = certFp
        )
        if (!BridgeCrypto.constantTimeEquals(expectedServerProof, verifyResp.serverProofHex)) {
            clientTls.expectedFingerprint = null
            throw BridgeApiException(
                httpStatus = 401,
                errorCode = "MUTUAL_AUTH_FAILED",
                message = "TV failed mutual pairing proof verification (possible spoofing)."
            )
        }

        val unmaskedSecretHex = BridgeCrypto.unmaskSessionSecret(
            derivedKey = derivedKey,
            maskedSecretHex = verifyResp.sessionSecretHex,
            challengeId = challenge.challengeId
        )

        this.sessionId = verifyResp.sessionId
        this.sessionSecretHex = unmaskedSecretHex
        this.pinnedCertFingerprintSha256 = certFp
        this.clockOffsetMs = verifyResp.serverTimeMs - System.currentTimeMillis()
        this.sequenceCounter.set(0L)

        return verifyResp.copy(sessionSecretHex = "")
    }

    fun fetchLiveStatus(): TvLiveStatus {
        val startNs = System.nanoTime()
        val (status, json, _) = executeRaw("GET", "/api/v1/status", null, authenticated = true)
        val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        if (status != 200) throw toApiException(status, json)
        return TvLiveStatus(
            device = BridgeJsonCodec.decodeDeviceInfo(json.getObj("device")),
            storage = BridgeJsonCodec.decodeStorage(json.getObj("storage")),
            memory = BridgeJsonCodec.decodeMemory(json.getObj("memory")),
            resetCapability = BridgeJsonCodec.decodeResetCapability(json.getObj("resetCapability")),
            roundTripMs = rttMs
        )
    }

    fun fetchInstalledApps(includeSystem: Boolean): AppListReport {
        val path = "/api/v1/apps?includeSystem=$includeSystem"
        val (status, json, _) = executeRaw("GET", path, null, authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeAppListReport(json)
    }

    fun fetchDiagnostics(): DiagnosticReport {
        val (status, json, _) = executeRaw("GET", "/api/v1/diagnostics", null, authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeDiagnosticReport(json)
    }

    fun fetchResetCapability(): ResetCapabilityReport {
        val (status, json, _) = executeRaw("GET", "/api/v1/reset/capability", null, authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeResetCapability(json)
    }

    fun cleanBridgeCache(): ActionExecutionResult {
        val (status, json, _) = executeRaw("POST", "/api/v1/actions/clean-cache", JsonObj(), authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun triggerSystemCacheCleaner(): ActionExecutionResult {
        val (status, json, _) = executeRaw("POST", "/api/v1/actions/system-cache-ui", JsonObj(), authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun reclaimTvMemory(): ActionExecutionResult {
        val (status, json, _) = executeRaw("POST", "/api/v1/actions/reclaim-ram", JsonObj(), authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun executeAppShortcut(packageName: String, action: String): ActionExecutionResult {
        val body = JsonObj()
            .put("packageName", packageName)
            .put("action", action)
        val (status, json, _) = executeRaw("POST", "/api/v1/actions/app-shortcut", body, authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun openTvSystemSettings(): ActionExecutionResult {
        val (status, json, _) = executeRaw("POST", "/api/v1/actions/open-settings", JsonObj(), authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun prepareAuthorizedReset(): ResetPrepareResponse {
        val (status, json, _) = executeRaw("POST", "/api/v1/reset/prepare", JsonObj(), authenticated = true)
        if (status != 200 && status != 403) throw toApiException(status, json)
        if (json.optBoolean("error")) throw toApiException(status, json)
        return BridgeJsonCodec.decodeResetPrepare(json)
    }

    fun executeAuthorizedReset(confirmationToken: String, confirmationPhrase: String): ActionExecutionResult {
        val body = JsonObj()
            .put("confirmationToken", confirmationToken)
            .put("userConfirmationPhrase", confirmationPhrase)
        val (status, json, _) = executeRaw("POST", "/api/v1/reset/execute", body, authenticated = true)
        if (status != 200) throw toApiException(status, json)
        return BridgeJsonCodec.decodeActionResult(json)
    }

    fun disconnect() {
        try {
            if (isPaired) {
                executeRaw("POST", "/api/v1/session/disconnect", JsonObj(), authenticated = true)
            }
        } catch (_: Exception) {
            // Best-effort remote disconnect
        } finally {
            clearLocalSession()
        }
    }

    fun clearLocalSession() {
        sessionId = null
        sessionSecretHex = null
        pinnedCertFingerprintSha256 = null
        clientTls.expectedFingerprint = null
        sequenceCounter.set(0L)
    }

    internal fun executeRaw(
        method: String,
        path: String,
        body: JsonObj?,
        authenticated: Boolean
    ): Triple<Int, JsonObj, String?> {
        if (!LanSecurityValidator.isAllowedTargetHost(host, allowLoopback)) {
            throw BridgeApiException(
                httpStatus = 0,
                errorCode = "PUBLIC_HOST_FORBIDDEN",
                message = "Refusing connection to non-local address '$host'. Only local Wi-Fi/LAN TVs are permitted."
            )
        }

        val bodyBytes = body?.toString()?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
        val headers = LinkedHashMap<String, String>()
        headers["Host"] = "$host:$port"
        headers["Accept"] = "application/json"
        if (bodyBytes.isNotEmpty() || method == "POST") {
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["Content-Length"] = bodyBytes.size.toString()
        }

        if (authenticated) {
            val sid = sessionId
            val secret = sessionSecretHex
            val certFp = pinnedCertFingerprintSha256
            if (sid.isNullOrBlank() || secret.isNullOrBlank() || certFp.isNullOrBlank()) {
                throw BridgeApiException(401, "NOT_PAIRED", "Not paired with TV.")
            }
            val calibratedTs = System.currentTimeMillis() + clockOffsetMs
            val seq = sequenceCounter.incrementAndGet()
            val nonce = BridgeCrypto.generateRandomHex(16)
            val sig = BridgeCrypto.computeRequestSignature(
                sessionSecretHex = secret,
                method = method,
                path = path,
                timestampMs = calibratedTs,
                sequence = seq,
                nonce = nonce,
                bodyBytes = bodyBytes,
                tlsCertFingerprintSha256 = certFp
            )
            headers[ProtocolConstants.HEADER_SESSION] = sid
            headers[ProtocolConstants.HEADER_TIMESTAMP] = calibratedTs.toString()
            headers[ProtocolConstants.HEADER_SEQ] = seq.toString()
            headers[ProtocolConstants.HEADER_NONCE] = nonce
            headers[ProtocolConstants.HEADER_SIGNATURE] = sig
        }

        return try {
            val socket = clientTls.sslContext.socketFactory.createSocket() as SSLSocket
            socket.use { tls ->
                tls.soTimeout = ProtocolConstants.SOCKET_TIMEOUT_MS
                tls.connect(InetSocketAddress(host, port), ProtocolConstants.SOCKET_TIMEOUT_MS)
                SelfSignedTlsProvider.hardenClientSocket(tls)
                tls.startHandshake()

                val out = BufferedOutputStream(tls.outputStream)
                val reqHeader = buildString {
                    append(method.uppercase(Locale.US)).append(' ').append(path).append(" HTTP/1.1\r\n")
                    for ((k, v) in headers) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }.toByteArray(StandardCharsets.US_ASCII)

                out.write(reqHeader)
                if (bodyBytes.isNotEmpty()) {
                    out.write(bodyBytes)
                }
                out.flush()

                val (status, respObj) = readHttpResponse(tls.inputStream)
                Triple(status, respObj, clientTls.lastObservedFingerprint)
            }
        } catch (e: SSLException) {
            throw BridgeApiException(
                httpStatus = 0,
                errorCode = "TLS_ERROR",
                message = "TLS security error: ${e.message ?: "Certificate verification or handshake failed"}",
                isNetworkError = true
            )
        } catch (e: IOException) {
            throw BridgeApiException(
                httpStatus = 0,
                errorCode = "NETWORK_INTERRUPTED",
                message = "Network connection to TV interrupted (${e.message ?: "unreachable"}).",
                isNetworkError = true
            )
        }
    }

    private fun readHttpResponse(input: InputStream): Pair<Int, JsonObj> {
        val statusLine = readAsciiLine(input, 1024)
            ?: throw EOFException("Empty response from TV")
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2) throw IOException("Malformed HTTP status line: $statusLine")
        val status = parts[1].toIntOrNull() ?: throw IOException("Invalid HTTP status code")

        var contentLength = -1
        while (true) {
            val line = readAsciiLine(input, 2048) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase(Locale.US)
                val v = line.substring(colon + 1).trim()
                if (k == "content-length") {
                    contentLength = v.toIntOrNull() ?: -1
                }
            }
        }

        val bodyBytes = if (contentLength >= 0) {
            if (contentLength > MAX_RESPONSE_BODY_BYTES) {
                throw IOException("Response exceeds 512 KB cap")
            }
            val buf = ByteArray(contentLength)
            var off = 0
            while (off < contentLength) {
                val r = input.read(buf, off, contentLength - off)
                if (r < 0) throw EOFException("Truncated response body")
                off += r
            }
            buf
        } else {
            val baos = ByteArrayOutputStream(1024)
            val chunk = ByteArray(2048)
            while (true) {
                val r = input.read(chunk)
                if (r < 0) break
                if (baos.size() + r > MAX_RESPONSE_BODY_BYTES) {
                    throw IOException("Unbounded response exceeds 512 KB cap")
                }
                baos.write(chunk, 0, r)
            }
            baos.toByteArray()
        }

        val json = if (bodyBytes.isEmpty()) {
            JsonObj()
        } else {
            MiniJson.parseObject(String(bodyBytes, StandardCharsets.UTF_8))
        }
        return Pair(status, json)
    }

    private fun readAsciiLine(input: InputStream, maxLen: Int): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("US-ASCII")
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val trimLen = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, trimLen, StandardCharsets.US_ASCII)
            }
            if (buf.size() >= maxLen) throw IOException("Response header line too long")
            buf.write(b)
        }
    }

    private fun toApiException(status: Int, json: JsonObj): BridgeApiException {
        val code = json.optString("errorCode", "HTTP_$status")
        val msg = json.optString("message", "TV returned HTTP $status")
        if (status == 401 && (code == "NO_ACTIVE_SESSION" || code == "SESSION_EXPIRED" || code == "INVALID_SESSION")) {
            clearLocalSession()
        }
        return BridgeApiException(status, code, msg, isNetworkError = false)
    }
}
