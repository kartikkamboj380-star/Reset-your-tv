package com.tvresetbridge.core.net

import com.tvresetbridge.core.crypto.SelfSignedTlsProvider
import com.tvresetbridge.core.crypto.TlsIdentity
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
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.model.ResetPrepareResponse
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.core.security.AuthCheckResult
import com.tvresetbridge.core.security.LanSecurityValidator
import com.tvresetbridge.core.security.PairingResult
import com.tvresetbridge.core.security.PairingSessionManager
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

interface BridgeServerCallbacks {
    fun getDeviceInfo(): TvDeviceInfo
    fun getStorageSnapshot(): StorageSnapshot
    fun getMemorySnapshot(): MemorySnapshot
    fun getInstalledApps(includeSystem: Boolean): AppListReport
    fun getResetCapability(): ResetCapabilityReport
    fun getDiagnosticReport(localIp: String, port: Int, certShortFp: String): DiagnosticReport
    fun executeCleanBridgeCache(): ActionExecutionResult
    fun executeSystemCacheCleaner(): ActionExecutionResult
    fun executeReclaimMemory(): ActionExecutionResult
    fun executeAppShortcut(packageName: String, action: String): ActionExecutionResult
    fun executeOpenSystemSettings(): ActionExecutionResult
    fun requestAuthorizedFactoryReset(method: ResetMethodType, requestedByPhone: String): ActionExecutionResult
}

/**
 * Lightweight, low-memory HTTP/1.1-over-TLS server for TV Reset Bridge.
 * Binds strictly to private LAN/loopback interfaces and enforces mutual PBKDF2 pairing
 * plus per-request HMAC + sequence + nonce replay protection.
 */
class BridgeHttpServer(
    private val tlsIdentity: TlsIdentity,
    val sessionManager: PairingSessionManager,
    private val callbacks: BridgeServerCallbacks,
    private val bindAddress: InetAddress? = null,
    private val preferredPort: Int = ProtocolConstants.DEFAULT_PORT,
    private val allowLoopbackPeers: Boolean = true
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    val boundHost: String
        get() = serverSocket?.inetAddress?.hostAddress ?: "0.0.0.0"

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        if (!running.compareAndSet(false, true)) {
            return boundPort
        }

        val resolvedBind = bindAddress ?: LanSecurityValidator.findPrimaryLanIpv4Address()
        if (resolvedBind != null && !LanSecurityValidator.isAllowedLocalPeer(resolvedBind, allowLoopbackPeers)) {
            running.set(false)
            throw SecurityException("Refusing to bind TV server to non-LAN address ${resolvedBind.hostAddress}")
        }

        val factory = tlsIdentity.serverSslContext.serverSocketFactory
        val sock = try {
            if (resolvedBind != null) {
                factory.createServerSocket(preferredPort, 8, resolvedBind) as SSLServerSocket
            } else {
                factory.createServerSocket(preferredPort, 8) as SSLServerSocket
            }
        } catch (_: Exception) {
            // Fallback to OS-assigned ephemeral port if preferredPort is occupied
            if (resolvedBind != null) {
                factory.createServerSocket(0, 8, resolvedBind) as SSLServerSocket
            } else {
                factory.createServerSocket(0, 8) as SSLServerSocket
            }
        }

        SelfSignedTlsProvider.hardenServerSocket(sock)
        sock.reuseAddress = true
        serverSocket = sock

        val threadCounter = AtomicInteger(1)
        workerPool = Executors.newFixedThreadPool(2, ThreadFactory { r ->
            Thread(r, "tvbridge-worker-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        })

        acceptThread = Thread({ acceptLoop(sock) }, "tvbridge-accept").apply {
            isDaemon = true
            start()
        }
        return sock.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun acceptLoop(sock: SSLServerSocket) {
        while (running.get()) {
            val client = try {
                sock.accept() as SSLSocket
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }

            val peerAddr = client.inetAddress
            if (!LanSecurityValidator.isAllowedLocalPeer(peerAddr, allowLoopbackPeers)) {
                sessionManager.recordAuditEvent("BLOCKED non-LAN connection from ${peerAddr?.hostAddress}")
                try {
                    client.close()
                } catch (_: Exception) {
                }
                continue
            }

            try {
                workerPool?.execute { handleClient(client) } ?: client.close()
            } catch (_: Exception) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        socket.use { tlsSocket ->
            try {
                tlsSocket.soTimeout = ProtocolConstants.SOCKET_TIMEOUT_MS
                tlsSocket.startHandshake()

                val peerIp = tlsSocket.inetAddress?.hostAddress ?: "unknown"
                val req = readHttpRequest(tlsSocket.inputStream) ?: return
                val resp = routeRequest(req, peerIp)
                writeHttpResponse(BufferedOutputStream(tlsSocket.outputStream), resp)
            } catch (_: Exception) {
                // Connection closed or TLS handshake failed; quietly release resources
            }
        }
    }

    private data class RawHttpRequest(
        val method: String,
        val rawPath: String,
        val pathOnly: String,
        val queryParams: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private data class RawHttpResponse(
        val status: Int,
        val reason: String,
        val jsonBody: JsonObj
    )

    private fun routeRequest(req: RawHttpRequest, peerIp: String): RawHttpResponse {
        return try {
            when {
                req.method == "GET" && req.pathOnly == "/api/v1/ping" -> handlePublicPing()
                req.method == "POST" && req.pathOnly == "/api/v1/pair/challenge" -> handlePairChallenge(req, peerIp)
                req.method == "POST" && req.pathOnly == "/api/v1/pair/verify" -> handlePairVerify(req, peerIp)
                req.pathOnly.startsWith("/api/v1/") -> handleAuthenticatedRoute(req, peerIp)
                else -> errorResponse(404, "NOT_FOUND", "Unknown endpoint ${req.pathOnly}")
            }
        } catch (e: Exception) {
            errorResponse(400, "BAD_REQUEST", e.message ?: "Malformed request")
        }
    }

    private fun handlePublicPing(): RawHttpResponse {
        val device = callbacks.getDeviceInfo()
        val codeState = sessionManager.getPairingCodeState()
        val now = System.currentTimeMillis()
        val ping = PublicPingResponse(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            serviceName = "${ProtocolConstants.NSD_SERVICE_NAME_PREFIX}-${device.model}",
            brand = device.brand,
            model = device.model,
            pairingAvailable = !codeState.isExpired,
            pairingExpiresInSec = codeState.remainingMs(now) / 1000L,
            serverTimeMs = now,
            tlsCertFingerprintSha256 = tlsIdentity.fingerprintSha256
        )
        return RawHttpResponse(200, "OK", BridgeJsonCodec.encodePublicPing(ping))
    }

    private fun handlePairChallenge(req: RawHttpRequest, peerIp: String): RawHttpResponse {
        val bodyJson = parseBodyObj(req.body)
        val phoneName = bodyJson.optString("phoneName", "Android Phone")
        val clientNonce = bodyJson.optString("clientNonce")
        val res = sessionManager.issueChallenge(peerIp, phoneName, clientNonce)
        return res.fold(
            onSuccess = { challenge ->
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeChallenge(challenge))
            },
            onFailure = { err ->
                errorResponse(403, "CHALLENGE_DENIED", err.message ?: "Pairing unavailable")
            }
        )
    }

    private fun handlePairVerify(req: RawHttpRequest, peerIp: String): RawHttpResponse {
        val bodyJson = parseBodyObj(req.body)
        val challengeId = bodyJson.optString("challengeId")
        val clientProof = bodyJson.optString("clientProofHex")

        return when (
            val verify = sessionManager.verifyPairing(
                challengeId = challengeId,
                clientIp = peerIp,
                clientProofHex = clientProof,
                tlsCertFingerprintSha256 = tlsIdentity.fingerprintSha256
            )
        ) {
            is PairingResult.Success -> {
                val payload = PairingVerifyResponse(
                    sessionId = verify.sessionId,
                    sessionSecretHex = verify.maskedSessionSecretHex,
                    serverProofHex = verify.serverProofHex,
                    serverTimeMs = verify.serverTimeMs,
                    sessionIdleTimeoutMs = ProtocolConstants.SESSION_IDLE_TIMEOUT_MS,
                    tvDevice = callbacks.getDeviceInfo(),
                    resetCapability = callbacks.getResetCapability()
                )
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodePairingVerify(payload))
            }
            is PairingResult.Failure -> {
                errorResponse(verify.httpStatus, verify.errorCode, verify.message)
            }
        }
    }

    private fun handleAuthenticatedRoute(req: RawHttpRequest, peerIp: String): RawHttpResponse {
        val auth = sessionManager.authenticateRequest(
            sessionId = req.headers[ProtocolConstants.HEADER_SESSION.lowercase(Locale.US)],
            clientIp = peerIp,
            method = req.method,
            path = req.rawPath,
            timestampHeader = req.headers[ProtocolConstants.HEADER_TIMESTAMP.lowercase(Locale.US)],
            sequenceHeader = req.headers[ProtocolConstants.HEADER_SEQ.lowercase(Locale.US)],
            nonceHeader = req.headers[ProtocolConstants.HEADER_NONCE.lowercase(Locale.US)],
            signatureHeader = req.headers[ProtocolConstants.HEADER_SIGNATURE.lowercase(Locale.US)],
            bodyBytes = req.body,
            tlsCertFingerprintSha256 = tlsIdentity.fingerprintSha256
        )

        val session = when (auth) {
            is AuthCheckResult.Authenticated -> auth.session
            is AuthCheckResult.Rejected -> {
                return errorResponse(auth.httpStatus, auth.errorCode, auth.message)
            }
        }

        return when {
            req.method == "GET" && req.pathOnly == "/api/v1/status" -> {
                val json = JsonObj()
                    .put("device", BridgeJsonCodec.encodeDeviceInfo(callbacks.getDeviceInfo()))
                    .put("storage", BridgeJsonCodec.encodeStorage(callbacks.getStorageSnapshot()))
                    .put("memory", BridgeJsonCodec.encodeMemory(callbacks.getMemorySnapshot()))
                    .put("resetCapability", BridgeJsonCodec.encodeResetCapability(callbacks.getResetCapability()))
                    .put("serverTimeMs", System.currentTimeMillis())
                RawHttpResponse(200, "OK", json)
            }

            req.method == "GET" && req.pathOnly == "/api/v1/apps" -> {
                val includeSystem = req.queryParams["includeSystem"] != "false"
                val report = callbacks.getInstalledApps(includeSystem)
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeAppListReport(report))
            }

            req.method == "GET" && req.pathOnly == "/api/v1/diagnostics" -> {
                val localIp = LanSecurityValidator.findPrimaryLanIpv4Address()?.hostAddress ?: boundHost
                val diag = callbacks.getDiagnosticReport(
                    localIp = localIp,
                    port = boundPort,
                    certShortFp = tlsIdentity.shortFingerprint
                )
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeDiagnosticReport(diag))
            }

            req.method == "GET" && req.pathOnly == "/api/v1/reset/capability" -> {
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeResetCapability(callbacks.getResetCapability()))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/actions/clean-cache" -> {
                val res = callbacks.executeCleanBridgeCache()
                sessionManager.recordAuditEvent("Action clean-cache by ${session.phoneName}: ${res.message}")
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/actions/system-cache-ui" -> {
                val res = callbacks.executeSystemCacheCleaner()
                sessionManager.recordAuditEvent("Action system-cache-ui by ${session.phoneName}: ${res.message}")
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/actions/reclaim-ram" -> {
                val res = callbacks.executeReclaimMemory()
                sessionManager.recordAuditEvent("Action reclaim-ram by ${session.phoneName}: ${res.message}")
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/actions/app-shortcut" -> {
                val body = parseBodyObj(req.body)
                val pkg = body.optString("packageName")
                val action = body.optString("action")
                if (pkg.isBlank() || action.isBlank()) {
                    return errorResponse(400, "MISSING_PARAMS", "packageName and action are required")
                }
                val res = callbacks.executeAppShortcut(pkg, action)
                sessionManager.recordAuditEvent("App shortcut ($action -> $pkg) by ${session.phoneName}")
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/actions/open-settings" -> {
                val res = callbacks.executeOpenSystemSettings()
                sessionManager.recordAuditEvent("Opened TV Settings by ${session.phoneName}")
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/reset/prepare" -> {
                val capability = callbacks.getResetCapability()
                val activeMethod = capability.activeAuthorizedMethod
                if (!capability.canExecuteAuthorizedReset || activeMethod == null) {
                    sessionManager.recordAuditEvent("Denied reset/prepare: ${capability.missingPermissionSummary}")
                    val denied = ResetPrepareResponse(
                        supported = false,
                        confirmationToken = null,
                        method = null,
                        expiresInMs = 0L,
                        requiresTvScreenApproval = true,
                        message = "${ResetCapabilityReport.UNSUPPORTED_HEADLINE}: ${capability.missingPermissionSummary}"
                    )
                    return RawHttpResponse(403, "Forbidden", BridgeJsonCodec.encodeResetPrepare(denied))
                }
                val token = sessionManager.issueResetConfirmationToken(session.sessionId, activeMethod)
                val prepared = ResetPrepareResponse(
                    supported = true,
                    confirmationToken = token,
                    method = activeMethod,
                    expiresInMs = ProtocolConstants.RESET_TOKEN_TTL_MS,
                    requiresTvScreenApproval = true,
                    message = "Authorized reset method ${activeMethod.name} verified. Confirm within 60 seconds."
                )
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeResetPrepare(prepared))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/reset/execute" -> {
                val capability = callbacks.getResetCapability()
                val activeMethod = capability.activeAuthorizedMethod
                if (!capability.canExecuteAuthorizedReset || activeMethod == null) {
                    sessionManager.recordAuditEvent("BLOCKED reset/execute: ${ResetCapabilityReport.UNSUPPORTED_HEADLINE}")
                    return errorResponse(
                        403,
                        "RESET_NOT_SUPPORTED",
                        "${ResetCapabilityReport.UNSUPPORTED_HEADLINE}. ${capability.missingPermissionSummary}"
                    )
                }
                val body = parseBodyObj(req.body)
                val token = body.optString("confirmationToken")
                val typedConfirm = body.optString("userConfirmationPhrase")
                if (typedConfirm != "RESET") {
                    return errorResponse(400, "CONFIRMATION_REQUIRED", "Exact confirmation phrase 'RESET' required.")
                }
                val tokenCheck = sessionManager.consumeResetConfirmationToken(
                    sessionId = session.sessionId,
                    token = token,
                    expectedMethod = activeMethod
                )
                if (tokenCheck.isFailure) {
                    return errorResponse(
                        403,
                        "INVALID_RESET_TOKEN",
                        tokenCheck.exceptionOrNull()?.message ?: "Invalid reset token"
                    )
                }
                val result = callbacks.requestAuthorizedFactoryReset(activeMethod, session.phoneName)
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(result))
            }

            req.method == "POST" && req.pathOnly == "/api/v1/session/disconnect" -> {
                sessionManager.disconnectActiveSession("Disconnected remotely by ${session.phoneName}")
                val res = ActionExecutionResult(
                    action = "DISCONNECT",
                    executed = true,
                    supported = true,
                    requiresTvConfirmation = false,
                    bytesFreed = 0L,
                    message = "Disconnected cleanly from TV.",
                    timestampMs = System.currentTimeMillis()
                )
                RawHttpResponse(200, "OK", BridgeJsonCodec.encodeActionResult(res))
            }

            else -> errorResponse(404, "NOT_FOUND", "Unknown authenticated route ${req.pathOnly}")
        }
    }

    private fun parseBodyObj(bytes: ByteArray): JsonObj {
        if (bytes.isEmpty()) return JsonObj()
        return MiniJson.parseObject(String(bytes, StandardCharsets.UTF_8))
    }

    private fun errorResponse(status: Int, code: String, message: String): RawHttpResponse {
        val reason = when (status) {
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            410 -> "Gone"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val json = JsonObj()
            .put("error", true)
            .put("errorCode", code)
            .put("message", message)
        return RawHttpResponse(status, reason, json)
    }

    private fun readHttpRequest(input: InputStream): RawHttpRequest? {
        val requestLine = readAsciiLine(input, 1024) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IllegalArgumentException("Malformed HTTP request line")
        val method = parts[0].uppercase(Locale.US)
        val rawPath = parts[1]

        val headers = LinkedHashMap<String, String>()
        var headerBytes = requestLine.length
        while (true) {
            val line = readAsciiLine(input, 2048) ?: break
            headerBytes += line.length
            if (headerBytes > ProtocolConstants.MAX_HTTP_HEADER_BYTES) {
                throw IllegalArgumentException("HTTP headers exceed 8 KB limit")
            }
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > ProtocolConstants.MAX_HTTP_BODY_BYTES) {
            throw IllegalArgumentException("Content-Length exceeds 64 KB safety limit")
        }

        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read < 0) throw EOFException("Truncated HTTP request body")
            offset += read
        }

        val qIdx = rawPath.indexOf('?')
        val pathOnly = if (qIdx >= 0) rawPath.substring(0, qIdx) else rawPath
        val queryMap = LinkedHashMap<String, String>()
        if (qIdx >= 0 && qIdx + 1 < rawPath.length) {
            val queryStr = rawPath.substring(qIdx + 1)
            for (pair in queryStr.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    queryMap[pair.substring(0, eq)] = pair.substring(eq + 1)
                }
            }
        }

        return RawHttpRequest(
            method = method,
            rawPath = rawPath,
            pathOnly = pathOnly,
            queryParams = queryMap,
            headers = headers,
            body = body
        )
    }

    private fun readAsciiLine(input: InputStream, maxLen: Int): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buf.size() == 0) null else buf.toString("US-ASCII")
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val trimLen = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, trimLen, StandardCharsets.US_ASCII)
            }
            if (buf.size() >= maxLen) {
                throw IllegalArgumentException("HTTP line exceeds limit")
            }
            buf.write(b)
        }
    }

    private fun writeHttpResponse(out: BufferedOutputStream, resp: RawHttpResponse) {
        val bodyBytes = resp.jsonBody.toString().toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(resp.status).append(' ').append(resp.reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        out.write(header)
        out.write(bodyBytes)
        out.flush()
    }
}
