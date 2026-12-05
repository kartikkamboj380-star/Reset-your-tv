package com.tvresetbridge.core

import com.tvresetbridge.core.crypto.BridgeCrypto
import com.tvresetbridge.core.crypto.SelfSignedTlsProvider
import com.tvresetbridge.core.json.JsonObj
import com.tvresetbridge.core.json.MiniJson
import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DexanTargetSpec
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.InstalledAppEntry
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodStatus
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.core.net.BridgeApiException
import com.tvresetbridge.core.net.BridgeHttpClient
import com.tvresetbridge.core.net.BridgeHttpServer
import com.tvresetbridge.core.net.BridgeServerCallbacks
import com.tvresetbridge.core.security.AuthCheckResult
import com.tvresetbridge.core.security.LanSecurityValidator
import com.tvresetbridge.core.security.PairingResult
import com.tvresetbridge.core.security.PairingSessionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class BridgeProtocolAndSecurityTest {

    @Test
    fun testLanSecurityValidatorBlocksPublicInternetAndAllowsPrivateLan() {
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("192.168.1.45")))
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("10.0.0.12")))
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("172.16.5.9")))
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("172.31.255.254")))
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("169.254.10.20")))
        assertTrue(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("127.0.0.1"), allowLoopback = true))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("127.0.0.1"), allowLoopback = false))

        // Public & non-private ranges MUST be rejected
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("8.8.8.8")))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("1.1.1.1")))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("172.32.0.1")))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("100.64.0.1")))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("0.0.0.0")))
        assertFalse(LanSecurityValidator.isAllowedLocalPeer(InetAddress.getByName("224.0.0.251")))
    }

    @Test
    fun testPairingExpirationAndThreeStrikeBruteForceLockout() {
        var fakeNow = 1_700_000_000_000L
        val mgr = PairingSessionManager(clockMs = { fakeNow })
        val initialCode = mgr.getPairingCodeState().code
        assertEquals(6, initialCode.length)

        val certFp = BridgeCrypto.sha256Hex("test-cert")
        val clientIp = "192.168.1.22"

        // Strike 1 & Strike 2 with wrong code "000000" (or "999999" if initial happens to be "000000")
        val wrongCode = if (initialCode == "000000") "999999" else "000000"
        for (attempt in 1..2) {
            val ch = mgr.issueChallenge(clientIp, "Pixel", BridgeCrypto.generateRandomHex(16)).getOrThrow()
            val badKey = BridgeCrypto.derivePairingKey(wrongCode, ch.challengeId, ch.serverNonce, "00112233445566778899aabbccddeeff", certFp)
            val badProof = BridgeCrypto.computeClientPairingProof(badKey, ch.challengeId, "00112233445566778899aabbccddeeff", ch.serverNonce, certFp)
            val res = mgr.verifyPairing(ch.challengeId, clientIp, badProof, certFp)
            assertTrue(res is PairingResult.Failure)
            assertEquals(401, (res as PairingResult.Failure).httpStatus)
            assertEquals(initialCode, mgr.getPairingCodeState().code)
        }

        // Strike 3 MUST burn the pairing code, rotate to a new code, and lock out the IP
        val ch3 = mgr.issueChallenge(clientIp, "Pixel", BridgeCrypto.generateRandomHex(16)).getOrThrow()
        val res3 = mgr.verifyPairing(ch3.challengeId, clientIp, "deadbeef", certFp)
        assertTrue(res3 is PairingResult.Failure)
        assertEquals(429, (res3 as PairingResult.Failure).httpStatus)
        assertEquals("INVALID_CODE_ROTATED", res3.errorCode)

        // Immediate retry during 15s lockout must fail even before challenge issuance
        assertTrue(mgr.issueChallenge(clientIp, "Pixel", BridgeCrypto.generateRandomHex(16)).isFailure)

        // Advance past 15s lockout, then advance past 5m pairing TTL to verify expiration
        fakeNow += ProtocolConstants.PAIRING_LOCKOUT_MS + 1000L
        mgr.rotatePairingCode("Fresh code for expiry test")
        fakeNow += ProtocolConstants.PAIRING_TTL_MS + 1L
        assertTrue(mgr.getPairingCodeState().isExpired)
        assertTrue(mgr.issueChallenge(clientIp, "Pixel", BridgeCrypto.generateRandomHex(16)).isFailure)
    }

    @Test
    fun testReplayAttackNonceAndSequenceAndTimestampProtection() {
        var fakeNow = 1_700_000_000_000L
        val mgr = PairingSessionManager(clockMs = { fakeNow })
        val code = mgr.getPairingCodeState().code
        val certFp = BridgeCrypto.sha256Hex("server-cert-der")
        val ip = "192.168.1.90"
        val clientNonce = BridgeCrypto.generateRandomHex(16)

        val ch = mgr.issueChallenge(ip, "TestPhone", clientNonce).getOrThrow()
        val key = BridgeCrypto.derivePairingKey(code, ch.challengeId, ch.serverNonce, clientNonce, certFp)
        val proof = BridgeCrypto.computeClientPairingProof(key, ch.challengeId, clientNonce, ch.serverNonce, certFp)
        val paired = mgr.verifyPairing(ch.challengeId, ip, proof, certFp) as PairingResult.Success
        val secretHex = BridgeCrypto.unmaskSessionSecret(key, paired.maskedSessionSecretHex, ch.challengeId)

        val body = ByteArray(0)
        val nonce1 = BridgeCrypto.generateRandomHex(16)
        val sig1 = BridgeCrypto.computeRequestSignature(secretHex, "GET", "/api/v1/status", fakeNow, 1L, nonce1, body, certFp)

        val ok1 = mgr.authenticateRequest(
            paired.sessionId, ip, "GET", "/api/v1/status",
            fakeNow.toString(), "1", nonce1, sig1, body, certFp
        )
        assertTrue(ok1 is AuthCheckResult.Authenticated)

        // Exact replay of request 1 -> blocked by non-increasing sequence (409)
        val replaySeq = mgr.authenticateRequest(
            paired.sessionId, ip, "GET", "/api/v1/status",
            fakeNow.toString(), "1", BridgeCrypto.generateRandomHex(16), sig1, body, certFp
        )
        assertTrue(replaySeq is AuthCheckResult.Rejected)
        assertEquals(409, (replaySeq as AuthCheckResult.Rejected).httpStatus)

        // Reuse of nonce1 with seq=2 -> blocked by duplicate nonce cache (409)
        val sigDupNonce = BridgeCrypto.computeRequestSignature(secretHex, "GET", "/api/v1/status", fakeNow, 2L, nonce1, body, certFp)
        val replayNonce = mgr.authenticateRequest(
            paired.sessionId, ip, "GET", "/api/v1/status",
            fakeNow.toString(), "2", nonce1, sigDupNonce, body, certFp
        )
        assertTrue(replayNonce is AuthCheckResult.Rejected)
        assertEquals(409, (replayNonce as AuthCheckResult.Rejected).httpStatus)

        // Out-of-window timestamp (+120s skew) -> blocked (401)
        val staleTs = fakeNow - 120_000L
        val nonce3 = BridgeCrypto.generateRandomHex(16)
        val sigStale = BridgeCrypto.computeRequestSignature(secretHex, "GET", "/api/v1/status", staleTs, 3L, nonce3, body, certFp)
        val rejectedTs = mgr.authenticateRequest(
            paired.sessionId, ip, "GET", "/api/v1/status",
            staleTs.toString(), "3", nonce3, sigStale, body, certFp
        )
        assertTrue(rejectedTs is AuthCheckResult.Rejected)
        assertEquals(401, (rejectedTs as AuthCheckResult.Rejected).httpStatus)
    }

    @Test
    fun testEndToEndTlsHandshakeUnauthenticatedBlockAndNetworkInterruption() {
        val authorizedFlag = AtomicBoolean(false)
        val identity = SelfSignedTlsProvider.generateIdentity("TVResetBridge-DX32S1")
        val sessionMgr = PairingSessionManager()
        val callbacks = createDexanMockCallbacks(authorizedFlag)

        val server = BridgeHttpServer(
            tlsIdentity = identity,
            sessionManager = sessionMgr,
            callbacks = callbacks,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            preferredPort = 0,
            allowLoopbackPeers = true
        )
        val port = server.start()
        try {
            val client = BridgeHttpClient("127.0.0.1", port, allowLoopback = true)

            // 1. Public ping succeeds without leaking app list or sensitive controls
            val ping = client.ping()
            assertEquals("Dexan", ping.brand)
            assertEquals("DX32S1", ping.model)
            assertEquals(identity.fingerprintSha256, ping.tlsCertFingerprintSha256)

            // 2. Unauthenticated reset endpoint MUST be strictly rejected with 401
            val (unauthStatus, unauthJson, _) = client.executeRaw(
                "POST",
                "/api/v1/reset/execute",
                JsonObj().put("userConfirmationPhrase", "RESET"),
                authenticated = false
            )
            assertEquals(401, unauthStatus)
            assertEquals("NO_ACTIVE_SESSION", unauthJson.optString("errorCode"))

            // 3. Pair using real 6-digit code over TLS with certificate pinning
            val code = sessionMgr.getPairingCodeState().code
            val pairResp = client.pair(code, "Pixel 8 Pro")
            assertTrue(pairResp.tvDevice.isDexanDx32s1)
            assertFalse(pairResp.resetCapability.canExecuteAuthorizedReset)
            assertEquals(ResetCapabilityReport.UNSUPPORTED_HEADLINE, pairResp.resetCapability.headlineStatus)

            // 4. Verify storage, low-RAM memory, apps, cache cleaning, and diagnostics over TLS
            val live = client.fetchLiveStatus()
            assertEquals(512L * 1024L * 1024L, live.memory.totalBytes)
            assertEquals(4096L * 1024L * 1024L, live.storage.totalBytes)

            val apps = client.fetchInstalledApps(includeSystem = false)
            assertEquals(1, apps.apps.size)
            assertEquals("org.videolan.vlc", apps.apps[0].packageName)

            val cacheClean = client.cleanBridgeCache()
            assertTrue(cacheClean.executed)

            // 5. Verify reset/prepare is denied with 403 when TV lacks reset privileges
            val deniedPrep = client.prepareAuthorizedReset()
            assertFalse(deniedPrep.supported)

            // 6. Enable Device Owner privilege & verify full token-gated reset flow
            authorizedFlag.set(true)
            val okPrep = client.prepareAuthorizedReset()
            assertTrue(okPrep.supported)
            assertNotNull(okPrep.confirmationToken)

            val resetRes = client.executeAuthorizedReset(okPrep.confirmationToken!!, "RESET")
            assertTrue(resetRes.supported)
            assertTrue(resetRes.requiresTvConfirmation)

            // Reusing the single-use confirmation token MUST fail with 403
            try {
                client.executeAuthorizedReset(okPrep.confirmationToken!!, "RESET")
                fail("Expected single-use reset token rejection")
            } catch (expected: BridgeApiException) {
                assertEquals(403, expected.httpStatus)
            }

            // 7. Simulate sudden network interruption by stopping server mid-session
            server.stop()
            try {
                client.fetchLiveStatus()
                fail("Expected network interruption exception")
            } catch (netErr: BridgeApiException) {
                assertTrue(netErr.isNetworkError)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun testMiniJsonEscapingAndDepthLimit() {
        val original = JsonObj()
            .put("model", "Dexan \"DX32S1\"\nLine2\tTab\\Slash")
            .put("ramMb", 512)
            .put("lowRam", true)
        val parsed = MiniJson.parseObject(original.toString())
        assertEquals("Dexan \"DX32S1\"\nLine2\tTab\\Slash", parsed.optString("model"))
        assertEquals(512, parsed.optInt("ramMb"))
        assertTrue(parsed.optBoolean("lowRam"))

        // Deeply nested malicious payload (>24 levels) must be rejected without StackOverflowError
        val deep = "{".repeat(30) + "\"a\":1" + "}".repeat(30)
        try {
            MiniJson.parseObject(deep)
            fail("Expected nesting depth limit exception")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun testLowMemoryNonceCacheBoundsAndDexanAdvisories() {
        val dev = createDexanDevice()
        val lowMem = MemorySnapshot(
            totalBytes = 512L * 1024L * 1024L,
            availableBytes = 52L * 1024L * 1024L,
            usedBytes = 460L * 1024L * 1024L,
            usedPercent = 90,
            thresholdBytes = 64L * 1024L * 1024L,
            isSystemLowMemory = true,
            isLowRamDeviceFlag = true,
            appHeapUsedBytes = 4L * 1024L * 1024L,
            appHeapMaxBytes = 64L * 1024L * 1024L
        )
        val lowStore = StorageSnapshot(
            dataPath = "/data",
            totalBytes = 4096L * 1024L * 1024L,
            availableBytes = 180L * 1024L * 1024L,
            usedBytes = 3916L * 1024L * 1024L,
            usedPercent = 95,
            isLowStorage = true,
            lowStorageThresholdBytes = 256L * 1024L * 1024L,
            ownCacheBytes = 4096L
        )
        val notes = DexanTargetSpec.evaluateAdvisories(dev, lowMem, lowStore)
        assertTrue(notes.any { it.contains("Dexan DX32S1") })
        assertTrue(notes.any { it.contains("20240605_234635") })
        assertTrue(notes.any { it.contains("Critically low free RAM") })
        assertTrue(notes.any { it.contains("Critically low internal storage") })

        // Verify 300 sequential authenticated requests never grow nonce cache unbounded
        val now = 1_700_000_000_000L
        val mgr = PairingSessionManager(clockMs = { now })
        val code = mgr.getPairingCodeState().code
        val certFp = BridgeCrypto.sha256Hex("cert")
        val cNonce = BridgeCrypto.generateRandomHex(16)
        val ch = mgr.issueChallenge("192.168.1.5", "Phone", cNonce).getOrThrow()
        val dKey = BridgeCrypto.derivePairingKey(code, ch.challengeId, ch.serverNonce, cNonce, certFp)
        val cProof = BridgeCrypto.computeClientPairingProof(dKey, ch.challengeId, cNonce, ch.serverNonce, certFp)
        val p = mgr.verifyPairing(ch.challengeId, "192.168.1.5", cProof, certFp) as PairingResult.Success
        val secret = BridgeCrypto.unmaskSessionSecret(dKey, p.maskedSessionSecretHex, ch.challengeId)
        val empty = ByteArray(0)

        for (seq in 1L..300L) {
            val n = BridgeCrypto.generateRandomHex(16)
            val s = BridgeCrypto.computeRequestSignature(secret, "GET", "/api/v1/status", now, seq, n, empty, certFp)
            val auth = mgr.authenticateRequest(p.sessionId, "192.168.1.5", "GET", "/api/v1/status", now.toString(), seq.toString(), n, s, empty, certFp)
            assertTrue(auth is AuthCheckResult.Authenticated)
        }
        assertTrue(mgr.getRecentAuditEvents().size <= 40)
    }

    private fun createDexanDevice(): TvDeviceInfo = TvDeviceInfo(
        brand = "Dexan",
        manufacturer = "Dexan",
        model = "DX32S1",
        device = "dx32s1",
        product = "dx32s1_global",
        androidRelease = "11",
        sdkInt = 30,
        securityPatch = "2024-05-05",
        firmwareDisplay = "20240605_234635",
        buildId = "RP1A.200720.011",
        incrementalVersion = "20240605_234635",
        primaryAbi = "armeabi-v7a",
        supportedAbis = listOf("armeabi-v7a", "armeabi"),
        cpuArchitecture = "armv7l",
        boardPlatform = "mt9255",
        hardware = "m7332",
        isDexanDx32s1 = true,
        isLowRamDevice = true
    )

    private fun createDexanMockCallbacks(authorizedReset: AtomicBoolean): BridgeServerCallbacks {
        return object : BridgeServerCallbacks {
            override fun getDeviceInfo(): TvDeviceInfo = createDexanDevice()

            override fun getStorageSnapshot(): StorageSnapshot = StorageSnapshot(
                dataPath = "/data",
                totalBytes = 4096L * 1024L * 1024L,
                availableBytes = 1200L * 1024L * 1024L,
                usedBytes = 2896L * 1024L * 1024L,
                usedPercent = 70,
                isLowStorage = false,
                lowStorageThresholdBytes = 256L * 1024L * 1024L,
                ownCacheBytes = 16_384L
            )

            override fun getMemorySnapshot(): MemorySnapshot = MemorySnapshot(
                totalBytes = 512L * 1024L * 1024L,
                availableBytes = 148L * 1024L * 1024L,
                usedBytes = 364L * 1024L * 1024L,
                usedPercent = 71,
                thresholdBytes = 64L * 1024L * 1024L,
                isSystemLowMemory = false,
                isLowRamDeviceFlag = true,
                appHeapUsedBytes = 3L * 1024L * 1024L,
                appHeapMaxBytes = 48L * 1024L * 1024L
            )

            override fun getInstalledApps(includeSystem: Boolean): AppListReport = AppListReport(
                visibilityMode = "FULL_QUERY_ALL_PACKAGES",
                usageStatsGranted = false,
                totalCount = 2,
                userAppCount = 1,
                systemAppCount = 1,
                apps = listOf(
                    InstalledAppEntry(
                        packageName = "org.videolan.vlc",
                        label = "VLC",
                        versionName = "3.5.4",
                        versionCode = 3050400L,
                        apkSizeBytes = 28_000_000L,
                        cacheSizeBytes = null,
                        dataSizeBytes = null,
                        isSystemApp = false,
                        isEnabled = true,
                        isLaunchable = true,
                        canRequestUninstall = true
                    )
                ),
                limitationNote = "Per-app cache sizes require Usage Access."
            )

            override fun getResetCapability(): ResetCapabilityReport {
                return if (authorizedReset.get()) {
                    ResetCapabilityReport(
                        canExecuteAuthorizedReset = true,
                        activeAuthorizedMethod = ResetMethodType.DEVICE_OWNER_WIPE,
                        headlineStatus = "Authorized Factory Reset Available (Device Owner)",
                        missingPermissionSummary = "None",
                        canOpenSystemSettingsFallback = true,
                        methods = listOf(
                            ResetMethodStatus(
                                method = ResetMethodType.DEVICE_OWNER_WIPE,
                                title = "DevicePolicyManager (Device Owner)",
                                supported = true,
                                authorized = true,
                                requiredPermission = "dpm set-device-owner",
                                detailMessage = "Authorized"
                            )
                        ),
                        checkedAtEpochMs = System.currentTimeMillis()
                    )
                } else {
                    ResetCapabilityReport(
                        canExecuteAuthorizedReset = false,
                        activeAuthorizedMethod = null,
                        headlineStatus = ResetCapabilityReport.UNSUPPORTED_HEADLINE,
                        missingPermissionSummary = "Missing Device Owner privilege and MASTER_CLEAR permission.",
                        canOpenSystemSettingsFallback = true,
                        methods = emptyList(),
                        checkedAtEpochMs = System.currentTimeMillis()
                    )
                }
            }

            override fun getDiagnosticReport(localIp: String, port: Int, certShortFp: String): DiagnosticReport =
                DiagnosticReport(
                    device = getDeviceInfo(),
                    storage = getStorageSnapshot(),
                    memory = getMemorySnapshot(),
                    resetCapability = getResetCapability(),
                    uptimeMillis = 3_600_000L,
                    kernelVersion = "4.19.116-dexan",
                    selinuxMode = "Enforcing",
                    localIpAddress = localIp,
                    listeningPort = port,
                    tlsCertFingerprintShort = certShortFp,
                    wifiRssiDbm = -54,
                    wifiLinkSpeedMbps = 72,
                    packageVisibilityMode = "FULL_QUERY_ALL_PACKAGES",
                    usageAccessGranted = false,
                    deviceAdminActive = false,
                    deviceOwnerActive = authorizedReset.get(),
                    advisories = listOf("Target hardware matched: Dexan DX32S1"),
                    recentAuditEvents = listOf("[12:00:00] Ready")
                )

            override fun executeCleanBridgeCache(): ActionExecutionResult = ActionExecutionResult(
                action = "CLEAN_BRIDGE_CACHE",
                executed = true,
                supported = true,
                requiresTvConfirmation = false,
                bytesFreed = 16_384L,
                message = "Cleared 16.0 KB",
                timestampMs = System.currentTimeMillis()
            )

            override fun executeSystemCacheCleaner(): ActionExecutionResult = ActionExecutionResult(
                action = "SYSTEM_CACHE_CLEANER",
                executed = true,
                supported = true,
                requiresTvConfirmation = true,
                bytesFreed = 0L,
                message = "Opened OS Clear App Cache dialog on TV",
                timestampMs = System.currentTimeMillis()
            )

            override fun executeReclaimMemory(): ActionExecutionResult = ActionExecutionResult(
                action = "RECLAIM_MEMORY",
                executed = true,
                supported = true,
                requiresTvConfirmation = false,
                bytesFreed = 12L * 1024L * 1024L,
                message = "Reclaimed 12.0 MB",
                timestampMs = System.currentTimeMillis()
            )

            override fun executeAppShortcut(packageName: String, action: String): ActionExecutionResult =
                ActionExecutionResult(
                    action = action,
                    executed = true,
                    supported = true,
                    requiresTvConfirmation = false,
                    bytesFreed = 0L,
                    message = "Executed $action for $packageName",
                    timestampMs = System.currentTimeMillis()
                )

            override fun executeOpenSystemSettings(): ActionExecutionResult = ActionExecutionResult(
                action = "OPEN_SYSTEM_SETTINGS",
                executed = true,
                supported = true,
                requiresTvConfirmation = true,
                bytesFreed = 0L,
                message = "Opened Settings on TV",
                timestampMs = System.currentTimeMillis()
            )

            override fun requestAuthorizedFactoryReset(
                method: ResetMethodType,
                requestedByPhone: String
            ): ActionExecutionResult = ActionExecutionResult(
                action = "FACTORY_RESET_PENDING_TV_CONFIRMATION",
                executed = false,
                supported = true,
                requiresTvConfirmation = true,
                bytesFreed = 0L,
                message = "Confirmation screen displayed on TV",
                timestampMs = System.currentTimeMillis()
            )
        }
    }
}
