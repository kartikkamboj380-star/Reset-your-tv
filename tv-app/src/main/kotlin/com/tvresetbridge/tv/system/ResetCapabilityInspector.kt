package com.tvresetbridge.tv.system

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodStatus
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.tv.admin.TvDeviceAdminReceiver

data class VendorResetProbeResult(
    val vendorServiceFound: Boolean,
    val vendorAction: String?,
    val requiredPermission: String?,
    val callerHasVendorPermission: Boolean,
    val note: String
)

data class PrivilegeSignals(
    val sdkInt: Int,
    val hasDeviceAdminFeature: Boolean,
    val isDeviceOwner: Boolean,
    val isDeviceAdminActive: Boolean,
    val isSystemApp: Boolean,
    val hasMasterClearPermission: Boolean,
    val hasRecoveryPermission: Boolean,
    val hasRebootPermission: Boolean,
    val vendorProbe: VendorResetProbeResult,
    val canResolveSystemSettings: Boolean,
    val checkedAtEpochMs: Long = System.currentTimeMillis()
)

/**
 * Inspects real Android OS privileges, DevicePolicyManager state, signature|privileged
 * permissions, and manufacturer-specific reset APIs without ever faking or bypassing
 * Android security restrictions.
 */
object ResetCapabilityInspector {

    private val KNOWN_VENDOR_RESET_ACTIONS = listOf(
        "com.dexan.tv.action.FACTORY_RESET",
        "com.mstar.android.intent.action.FACTORY_RESET",
        "com.droidlogic.tv.action.FACTORY_RESET",
        "com.realtek.tv.action.FACTORY_RESET",
        "com.softwinner.action.FACTORY_RESET"
    )

    fun inspect(context: Context): ResetCapabilityReport {
        val pm = context.packageManager
        val pkg = context.packageName
        val appInfo = context.applicationInfo
        val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

        val hasAdminFeature = pm.hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val adminComponent = TvDeviceAdminReceiver.componentName(context)

        val isDeviceOwner = try {
            dpm?.isDeviceOwnerApp(pkg) == true
        } catch (_: Throwable) {
            false
        }

        val isAdminActive = try {
            dpm?.isAdminActive(adminComponent) == true
        } catch (_: Throwable) {
            false
        }

        val hasMasterClear = context.checkSelfPermission("android.permission.MASTER_CLEAR") ==
            PackageManager.PERMISSION_GRANTED
        val hasRecovery = context.checkSelfPermission("android.permission.RECOVERY") ==
            PackageManager.PERMISSION_GRANTED
        val hasReboot = context.checkSelfPermission("android.permission.REBOOT") ==
            PackageManager.PERMISSION_GRANTED

        val vendorProbe = probeVendorResetApis(context, pm, isSystem)
        val settingsResolvable = canOpenAnySettings(pm)

        val signals = PrivilegeSignals(
            sdkInt = Build.VERSION.SDK_INT,
            hasDeviceAdminFeature = hasAdminFeature,
            isDeviceOwner = isDeviceOwner,
            isDeviceAdminActive = isAdminActive,
            isSystemApp = isSystem,
            hasMasterClearPermission = hasMasterClear,
            hasRecoveryPermission = hasRecovery,
            hasRebootPermission = hasReboot,
            vendorProbe = vendorProbe,
            canResolveSystemSettings = settingsResolvable
        )
        return evaluateFromSignals(signals)
    }

    fun evaluateFromSignals(signals: PrivilegeSignals): ResetCapabilityReport {
        val methods = ArrayList<ResetMethodStatus>(5)

        // 1. Android DevicePolicyManager (Device Owner)
        val doSupported = signals.hasDeviceAdminFeature && signals.isDeviceOwner
        methods.add(
            ResetMethodStatus(
                method = ResetMethodType.DEVICE_OWNER_WIPE,
                title = "DevicePolicyManager (Device Owner)",
                supported = signals.hasDeviceAdminFeature,
                authorized = doSupported,
                requiredPermission = "Device Owner provisioning (dpm set-device-owner)",
                detailMessage = when {
                    !signals.hasDeviceAdminFeature ->
                        "Device firmware omits android.software.device_admin feature."
                    signals.isDeviceOwner ->
                        "Authorized: App is provisioned as Device Owner and may invoke wipeData/wipeDevice."
                    else ->
                        "Not provisioned as Device Owner. Requires 'adb shell dpm set-device-owner com.tvresetbridge.tv/.admin.TvDeviceAdminReceiver' on an account-free TV."
                }
            )
        )

        // 2. Legacy Device Admin wipe policy (blocked for non-Device Owners on Android 10+/API 29+)
        val legacyAdminAuthorized = signals.sdkInt < 29 &&
            signals.hasDeviceAdminFeature &&
            signals.isDeviceAdminActive
        methods.add(
            ResetMethodStatus(
                method = ResetMethodType.DEVICE_ADMIN_POLICY,
                title = "Device Admin Wipe Policy",
                supported = signals.sdkInt < 29 && signals.hasDeviceAdminFeature,
                authorized = legacyAdminAuthorized,
                requiredPermission = "BIND_DEVICE_ADMIN + pre-Android 10 wipe-data policy",
                detailMessage = when {
                    signals.sdkInt >= 29 ->
                        "Deprecated & blocked on Android 10+ (API ${signals.sdkInt}): ordinary Device Admins cannot factory reset consumer/TV devices without Device Owner status."
                    !signals.hasDeviceAdminFeature ->
                        "Device firmware does not support android.software.device_admin."
                    signals.isDeviceAdminActive ->
                        "Authorized on legacy Android (API ${signals.sdkInt}) via active Device Admin policy."
                    else ->
                        "Device Admin receiver is not enabled by the user."
                }
            )
        )

        // 3. Privileged MASTER_CLEAR / ACTION_FACTORY_RESET system broadcast
        val masterClearAuth = signals.hasMasterClearPermission && signals.isSystemApp
        methods.add(
            ResetMethodStatus(
                method = ResetMethodType.MASTER_CLEAR_PRIVILEGED,
                title = "System Factory Reset Broadcast (MASTER_CLEAR)",
                supported = masterClearAuth,
                authorized = masterClearAuth,
                requiredPermission = "android.permission.MASTER_CLEAR (signature|privileged)",
                detailMessage = if (masterClearAuth) {
                    "Authorized: App holds signature|privileged MASTER_CLEAR permission."
                } else {
                    "Missing signature|privileged permission android.permission.MASTER_CLEAR (only granted to OEM platform-signed /system/priv-app packages)."
                }
            )
        )

        // 4. Android RecoverySystem integration
        val recoveryAuth = signals.hasRecoveryPermission && signals.hasRebootPermission && signals.isSystemApp
        methods.add(
            ResetMethodStatus(
                method = ResetMethodType.RECOVERY_SYSTEM_PRIVILEGED,
                title = "Android RecoverySystem (rebootWipeUserData)",
                supported = recoveryAuth,
                authorized = recoveryAuth,
                requiredPermission = "android.permission.RECOVERY + android.permission.REBOOT (signature|privileged)",
                detailMessage = if (recoveryAuth) {
                    "Authorized: App holds RECOVERY and REBOOT privileged permissions."
                } else {
                    "Missing signature|privileged permissions android.permission.RECOVERY and android.permission.REBOOT (BCB /cache/recovery/command is restricted by SELinux)."
                }
            )
        )

        // 5. Manufacturer-specific / SoC reset service (Dexan / MStar / Amlogic / Realtek / Allwinner)
        val vp = signals.vendorProbe
        val vendorAuth = vp.vendorServiceFound && vp.callerHasVendorPermission
        methods.add(
            ResetMethodStatus(
                method = ResetMethodType.MANUFACTURER_VENDOR_API,
                title = "Manufacturer / TV SoC Reset API",
                supported = vp.vendorServiceFound,
                authorized = vendorAuth,
                requiredPermission = vp.requiredPermission ?: "OEM vendor signature permission",
                detailMessage = vp.note
            )
        )

        val activeAuthorized = methods.firstOrNull { it.supported && it.authorized }
        return if (activeAuthorized != null) {
            ResetCapabilityReport(
                canExecuteAuthorizedReset = true,
                activeAuthorizedMethod = activeAuthorized.method,
                headlineStatus = "Authorized Factory Reset Available (${activeAuthorized.title})",
                missingPermissionSummary = "None — ${activeAuthorized.title} is authorized on this TV.",
                canOpenSystemSettingsFallback = signals.canResolveSystemSettings,
                methods = methods,
                checkedAtEpochMs = signals.checkedAtEpochMs
            )
        } else {
            val missingSummary = buildString {
                append("Standard user-installed Android apps cannot trigger factory resets. ")
                append("Missing Device Owner privilege (DevicePolicyManager) and OEM signature|privileged ")
                append("permissions (android.permission.MASTER_CLEAR / android.permission.RECOVERY).")
            }
            ResetCapabilityReport(
                canExecuteAuthorizedReset = false,
                activeAuthorizedMethod = null,
                headlineStatus = ResetCapabilityReport.UNSUPPORTED_HEADLINE,
                missingPermissionSummary = missingSummary,
                canOpenSystemSettingsFallback = signals.canResolveSystemSettings,
                methods = methods,
                checkedAtEpochMs = signals.checkedAtEpochMs
            )
        }
    }

    private fun probeVendorResetApis(
        context: Context,
        pm: PackageManager,
        isSystemCaller: Boolean
    ): VendorResetProbeResult {
        for (action in KNOWN_VENDOR_RESET_ACTIONS) {
            try {
                val intent = Intent(action)
                val services = pm.queryIntentServices(intent, 0)
                if (!services.isNullOrEmpty()) {
                    val svc = services[0].serviceInfo
                    val reqPerm = svc.permission
                    // Never trust an unguarded component unless our caller is also system-signed
                    // or holds an explicit vendor permission.
                    val permitted = if (!reqPerm.isNullOrBlank()) {
                        context.checkSelfPermission(reqPerm) == PackageManager.PERMISSION_GRANTED
                    } else {
                        isSystemCaller && (svc.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    }
                    return VendorResetProbeResult(
                        vendorServiceFound = true,
                        vendorAction = action,
                        requiredPermission = reqPerm ?: "OEM system UID / signature",
                        callerHasVendorPermission = permitted,
                        note = if (permitted) {
                            "Authorized vendor reset service '$action' verified."
                        } else {
                            "Vendor reset service '$action' detected, but missing required OEM permission '${reqPerm ?: "system signature"}'."
                        }
                    )
                }
            } catch (_: Throwable) {
                // Ignore restricted queries
            }
        }
        return VendorResetProbeResult(
            vendorServiceFound = false,
            vendorAction = null,
            requiredPermission = "OEM vendor signature permission",
            callerHasVendorPermission = false,
            note = "No authorized public Dexan/SoC vendor reset API exposed to third-party apps on this firmware."
        )
    }

    private fun canOpenAnySettings(pm: PackageManager): Boolean {
        val candidates = listOf(
            Settings.ACTION_PRIVACY_SETTINGS,
            Settings.ACTION_DEVICE_INFO_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        return candidates.any { action ->
            try {
                pm.resolveActivity(Intent(action), 0) != null
            } catch (_: Throwable) {
                false
            }
        }
    }
}
