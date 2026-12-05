package com.tvresetbridge.phone

import com.tvresetbridge.core.crypto.SelfSignedTlsProvider
import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.core.net.BridgeApiException
import com.tvresetbridge.core.net.BridgeHttpClient
import com.tvresetbridge.core.net.BridgeHttpServer
import com.tvresetbridge.core.net.BridgeServerCallbacks
import com.tvresetbridge.core.security.PairingSessionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress

class PhoneControllerIntegrationTest {

    @Test
    fun testPhoneRejectsPublicInternetIpTargets() {
        val client = BridgeHttpClient("8.8.8.8", 9443, allowLoopback = false)
        try {
            client.ping()
            fail("Expected public IP rejection")
        } catch (e: BridgeApiException) {
            assertEquals("PUBLIC_HOST_FORBIDDEN", e.errorCode)
        }
    }

    @Test
    fun testOfflineTvRtcClockSkewCalibrationAndDisconnectLifecycle() {
        // Simulate an offline Dexan DX32S1 TV whose RTC is stuck at 2024-06-05
        var tvClockMs = 1_717_631_195_000L
        val identity = SelfSignedTlsProvider.generateIdentity("TVResetBridge-DX32S1")
        val sessionMgr = PairingSessionManager(clockMs = { tvClockMs })

        val server = BridgeHttpServer(
            tlsIdentity = identity,
            sessionManager = sessionMgr,
            callbacks = createMinimalCallbacks(),
            bindAddress = InetAddress.getByName("127.0.0.1"),
            preferredPort = 0,
            allowLoopbackPeers = true
        )
        val port = server.start()
        try {
            val client = BridgeHttpClient("127.0.0.1", port, allowLoopback = true)
            val code = sessionMgr.getPairingCodeState().code
            client.pair(code, "Samsung S24")
            assertTrue(client.isPaired)

            // Even with >2 years of wall-clock skew between Phone and offline TV,
            // calibrated signed status & diagnostic calls succeed!
            val status = client.fetchLiveStatus()
            assertEquals("DX32S1", status.device.model)

            val diag = client.fetchDiagnostics()
            assertEquals("20240605_234635", diag.device.firmwareDisplay)

            // Disconnect cleanly revokes session on both Phone and TV
            client.disconnect()
            assertFalse(client.isPaired)
            assertEquals(null, sessionMgr.getActiveSession())
        } finally {
            server.stop()
        }
    }

    @Test
    fun testPhoneLayoutHidesMasterResetByDefaultAndDisablesCleartext() {
        val moduleRoot = locateModuleDir("phone-app")
        val manifest = File(moduleRoot, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))

        val layoutFile = File(moduleRoot, "src/main/res/layout/activity_phone_main.xml")
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(layoutFile)
        val buttons = doc.getElementsByTagName("Button")
        var foundMasterBtn = false
        var masterVisibility = ""
        for (i in 0 until buttons.length) {
            val el = buttons.item(i) as org.w3c.dom.Element
            if (el.getAttribute("android:id") == "@+id/btnMasterReset") {
                foundMasterBtn = true
                masterVisibility = el.getAttribute("android:visibility")
            }
        }
        assertTrue("btnMasterReset must exist in layout", foundMasterBtn)
        assertEquals("gone", masterVisibility)
    }

    private fun locateModuleDir(name: String): File {
        val direct = File(name)
        if (direct.isDirectory) return direct
        val current = File(".").canonicalFile
        if (current.name == name) return current
        return File(current.parentFile, name)
    }

    private fun createMinimalCallbacks(): BridgeServerCallbacks = object : BridgeServerCallbacks {
        override fun getDeviceInfo() = TvDeviceInfo(
            brand = "Dexan", manufacturer = "Dexan", model = "DX32S1",
            device = "dx32s1", product = "dx32s1", androidRelease = "11", sdkInt = 30,
            securityPatch = "2024-05-05", firmwareDisplay = "20240605_234635",
            buildId = "RP1A.200720.011", incrementalVersion = "20240605_234635",
            primaryAbi = "armeabi-v7a", supportedAbis = listOf("armeabi-v7a"),
            cpuArchitecture = "armv7l", boardPlatform = "mt9255", hardware = "mt9255",
            isDexanDx32s1 = true, isLowRamDevice = true
        )

        override fun getStorageSnapshot() = StorageSnapshot(
            "/data", 4_294_967_296L, 1_073_741_824L, 3_221_225_472L, 75, false, 268_435_456L, 0L
        )

        override fun getMemorySnapshot() = MemorySnapshot(
            536_870_912L, 134_217_728L, 402_653_184L, 75, 67_108_864L, false, true, 4_194_304L, 67_108_864L
        )

        override fun getInstalledApps(includeSystem: Boolean) = AppListReport(
            "FULL_QUERY_ALL_PACKAGES", false, 0, 0, 0, emptyList(), null
        )

        override fun getResetCapability() = ResetCapabilityReport(
            false, null, ResetCapabilityReport.UNSUPPORTED_HEADLINE,
            "Missing Device Owner privilege", true, emptyList(), 0L
        )

        override fun getDiagnosticReport(localIp: String, port: Int, certShortFp: String) = DiagnosticReport(
            getDeviceInfo(), getStorageSnapshot(), getMemorySnapshot(), getResetCapability(),
            10_000L, "4.19", "Enforcing", localIp, port, certShortFp, -50, 72,
            "FULL", false, false, false, emptyList(), emptyList()
        )

        override fun executeCleanBridgeCache() = ActionExecutionResult("CLEAN", true, true, false, 0L, "OK", 0L)
        override fun executeSystemCacheCleaner() = ActionExecutionResult("SYS", true, true, true, 0L, "OK", 0L)
        override fun executeReclaimMemory() = ActionExecutionResult("RAM", true, true, false, 0L, "OK", 0L)
        override fun executeAppShortcut(packageName: String, action: String) =
            ActionExecutionResult(action, true, true, false, 0L, "OK", 0L)
        override fun executeOpenSystemSettings() = ActionExecutionResult("SETTINGS", true, true, true, 0L, "OK", 0L)
        override fun requestAuthorizedFactoryReset(method: ResetMethodType, requestedByPhone: String) =
            ActionExecutionResult("RESET", false, false, true, 0L, "Unsupported", 0L)
    }
}
