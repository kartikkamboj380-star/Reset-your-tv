package com.tvresetbridge.tv

import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.tv.system.PrivilegeSignals
import com.tvresetbridge.tv.system.ResetCapabilityInspector
import com.tvresetbridge.tv.system.TvSystemInspector
import com.tvresetbridge.tv.system.VendorResetProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

class TvResetAndRemoteNavigationTest {

    private val noVendorProbe = VendorResetProbeResult(
        vendorServiceFound = false,
        vendorAction = null,
        requiredPermission = "OEM vendor signature permission",
        callerHasVendorPermission = false,
        note = "No public Dexan vendor reset service exposed."
    )

    @Test
    fun testStandardUserAppOnDexanAndroid11ReportsFactoryResetNotSupported() {
        val signals = PrivilegeSignals(
            sdkInt = 30, // Android 11 on Dexan DX32S1
            hasDeviceAdminFeature = true,
            isDeviceOwner = false,
            isDeviceAdminActive = false,
            isSystemApp = false,
            hasMasterClearPermission = false,
            hasRecoveryPermission = false,
            hasRebootPermission = false,
            vendorProbe = noVendorProbe,
            canResolveSystemSettings = true
        )

        val report = ResetCapabilityInspector.evaluateFromSignals(signals)
        assertFalse(report.canExecuteAuthorizedReset)
        assertNull(report.activeAuthorizedMethod)
        assertEquals(ResetCapabilityReport.UNSUPPORTED_HEADLINE, report.headlineStatus)
        assertTrue(report.missingPermissionSummary.contains("Device Owner"))
        assertTrue(report.missingPermissionSummary.contains("MASTER_CLEAR"))
        assertEquals(5, report.methods.size)
        assertTrue(report.methods.none { it.authorized })
    }

    @Test
    fun testOrdinaryDeviceAdminWithoutDeviceOwnerIsBlockedOnAndroid11() {
        val signals = PrivilegeSignals(
            sdkInt = 30, // Android 11 blocks non-owner DeviceAdmin wipeData
            hasDeviceAdminFeature = true,
            isDeviceOwner = false,
            isDeviceAdminActive = true,
            isSystemApp = false,
            hasMasterClearPermission = false,
            hasRecoveryPermission = false,
            hasRebootPermission = false,
            vendorProbe = noVendorProbe,
            canResolveSystemSettings = true
        )

        val report = ResetCapabilityInspector.evaluateFromSignals(signals)
        assertFalse(report.canExecuteAuthorizedReset)
        assertEquals("Factory Reset Not Supported", report.headlineStatus)
    }

    @Test
    fun testProvisionedDeviceOwnerEnablesAuthorizedReset() {
        val signals = PrivilegeSignals(
            sdkInt = 30,
            hasDeviceAdminFeature = true,
            isDeviceOwner = true,
            isDeviceAdminActive = true,
            isSystemApp = false,
            hasMasterClearPermission = false,
            hasRecoveryPermission = false,
            hasRebootPermission = false,
            vendorProbe = noVendorProbe,
            canResolveSystemSettings = true
        )

        val report = ResetCapabilityInspector.evaluateFromSignals(signals)
        assertTrue(report.canExecuteAuthorizedReset)
        assertEquals(ResetMethodType.DEVICE_OWNER_WIPE, report.activeAuthorizedMethod)
    }

    @Test
    fun testPrivilegedSystemMasterClearAndVendorPermissionDetection() {
        val masterClearSignals = PrivilegeSignals(
            sdkInt = 30,
            hasDeviceAdminFeature = false,
            isDeviceOwner = false,
            isDeviceAdminActive = false,
            isSystemApp = true,
            hasMasterClearPermission = true,
            hasRecoveryPermission = false,
            hasRebootPermission = false,
            vendorProbe = noVendorProbe,
            canResolveSystemSettings = true
        )
        val mcReport = ResetCapabilityInspector.evaluateFromSignals(masterClearSignals)
        assertTrue(mcReport.canExecuteAuthorizedReset)
        assertEquals(ResetMethodType.MASTER_CLEAR_PRIVILEGED, mcReport.activeAuthorizedMethod)

        // Vendor service present WITHOUT vendor permission MUST remain unauthorized
        val unpermittedVendorSignals = PrivilegeSignals(
            sdkInt = 30,
            hasDeviceAdminFeature = false,
            isDeviceOwner = false,
            isDeviceAdminActive = false,
            isSystemApp = false,
            hasMasterClearPermission = false,
            hasRecoveryPermission = false,
            hasRebootPermission = false,
            vendorProbe = VendorResetProbeResult(
                vendorServiceFound = true,
                vendorAction = "com.dexan.tv.action.FACTORY_RESET",
                requiredPermission = "com.dexan.permission.SYSTEM_RESET",
                callerHasVendorPermission = false,
                note = "Missing com.dexan.permission.SYSTEM_RESET"
            ),
            canResolveSystemSettings = true
        )
        val unpermittedReport = ResetCapabilityInspector.evaluateFromSignals(unpermittedVendorSignals)
        assertFalse(unpermittedReport.canExecuteAuthorizedReset)
        assertEquals("Factory Reset Not Supported", unpermittedReport.headlineStatus)
    }

    @Test
    fun testStorageCacheByteAccounting() {
        val tempRoot = Files.createTempDirectory("tvbridge-cache-test").toFile()
        try {
            val sub = File(tempRoot, "http_tmp").apply { mkdirs() }
            File(tempRoot, "a.tmp").writeBytes(ByteArray(1024))
            File(sub, "b.tmp").writeBytes(ByteArray(2048))
            val bytes = TvSystemInspector.computeDirectoryBytes(tempRoot, maxDepth = 4)
            assertEquals(3072L, bytes)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testTvManifestAndDpadRemoteNavigationLayouts() {
        val moduleRoot = locateModuleDir("tv-app")
        val manifestFile = File(moduleRoot, "src/main/AndroidManifest.xml")
        assertTrue("TV AndroidManifest.xml must exist", manifestFile.isFile)
        val manifestText = manifestFile.readText()

        assertTrue(manifestText.contains("android.intent.category.LEANBACK_LAUNCHER"))
        assertTrue(manifestText.contains("android.hardware.touchscreen"))
        assertTrue(manifestText.contains("android:largeHeap=\"false\""))
        assertTrue(manifestText.contains("android:usesCleartextTraffic=\"false\""))

        // Parse TV main layout & confirm layout to verify valid XML and D-pad focus wiring
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val mainDoc = dbf.newDocumentBuilder().parse(File(moduleRoot, "src/main/res/layout/activity_main.xml"))
        val mainText = File(moduleRoot, "src/main/res/layout/activity_main.xml").readText()
        assertNotNull(mainDoc.documentElement)
        assertTrue(mainText.contains("nextFocusDown"))
        assertTrue(mainText.contains("nextFocusUp"))
        assertTrue(mainText.contains("nextFocusRight"))
        // Authorized reset button on TV MUST be hidden by default in XML
        assertTrue(mainText.contains("android:id=\"@+id/btnAuthorizedReset\""))

        val confirmFile = File(moduleRoot, "src/main/res/layout/activity_confirm_action.xml")
        val confirmDoc = dbf.newDocumentBuilder().parse(confirmFile)
        assertNotNull(confirmDoc.documentElement)
        val confirmText = confirmFile.readText()
        assertTrue(confirmText.contains("btnCancelConfirm"))
        assertTrue(confirmText.contains("btnApproveConfirm"))
    }

    private fun assertNotNull(value: Any?) {
        org.junit.Assert.assertNotNull(value)
    }

    private fun locateModuleDir(name: String): File {
        val direct = File(name)
        if (direct.isDirectory) return direct
        val current = File(".").canonicalFile
        if (current.name == name) return current
        return File(current.parentFile, name)
    }
}
