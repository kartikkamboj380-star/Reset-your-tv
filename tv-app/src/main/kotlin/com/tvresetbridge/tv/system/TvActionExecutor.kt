package com.tvresetbridge.tv.system

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.RecoverySystem
import android.os.storage.StorageManager
import android.provider.Settings
import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.util.ByteFormatters
import com.tvresetbridge.tv.ui.ConfirmActionActivity
import java.io.File

object TvActionExecutor {

    fun cleanBridgeCache(context: Context): ActionExecutionResult {
        val now = System.currentTimeMillis()
        var freed = 0L
        freed += deleteChildren(context.cacheDir)
        freed += deleteChildren(context.codeCacheDir)
        try {
            freed += deleteChildren(context.externalCacheDir)
        } catch (_: Throwable) {
        }

        val msg = "Cleared TV Reset Bridge local cache (${ByteFormatters.formatBytes(freed)} freed)."
        return ActionExecutionResult(
            action = "CLEAN_BRIDGE_CACHE",
            executed = true,
            supported = true,
            requiresTvConfirmation = false,
            bytesFreed = freed,
            message = msg,
            timestampMs = now
        )
    }

    fun launchSystemCacheCleaner(context: Context): ActionExecutionResult {
        val now = System.currentTimeMillis()
        val pm = context.packageManager

        val candidateActions = ArrayList<Pair<String, String>>(4)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidateActions.add(
                StorageManager.ACTION_CLEAR_APP_CACHE to
                    "Opened Android OS Clear App Cache dialog on TV screen. Confirm with TV remote."
            )
            candidateActions.add(
                StorageManager.ACTION_MANAGE_STORAGE to
                    "Opened Android Storage Manager on TV screen (OS cache prompt not present on this ROM)."
            )
        }
        candidateActions.add(
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS to
                "Opened TV Internal Storage Settings so you can clear per-app caches."
        )
        candidateActions.add(
            Settings.ACTION_SETTINGS to
                "Opened TV Settings (dedicated storage cleaner UI omitted by TV firmware)."
        )

        for ((action, successMsg) in candidateActions) {
            try {
                val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pm.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return ActionExecutionResult(
                        action = "SYSTEM_CACHE_CLEANER",
                        executed = true,
                        supported = true,
                        requiresTvConfirmation = true,
                        bytesFreed = 0L,
                        message = successMsg,
                        timestampMs = now
                    )
                }
            } catch (_: Throwable) {
            }
        }

        return ActionExecutionResult(
            action = "SYSTEM_CACHE_CLEANER",
            executed = false,
            supported = false,
            requiresTvConfirmation = false,
            bytesFreed = 0L,
            message = "System cache-cleaning UI is not available on this TV firmware.",
            timestampMs = now
        )
    }

    fun reclaimBackgroundMemory(context: Context): ActionExecutionResult {
        val now = System.currentTimeMillis()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ActionExecutionResult(
                action = "RECLAIM_MEMORY",
                executed = false,
                supported = false,
                requiresTvConfirmation = false,
                bytesFreed = 0L,
                message = "ActivityManager unavailable.",
                timestampMs = now
            )

        val beforeMem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
        val pm = context.packageManager
        var trimmedPackages = 0

        try {
            @Suppress("DEPRECATION")
            val installed = pm.getInstalledApplications(0)
            for (app in installed) {
                val isSys = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!isSys && app.packageName != context.packageName) {
                    try {
                        am.killBackgroundProcesses(app.packageName)
                        trimmedPackages++
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }

        Runtime.getRuntime().gc()
        val afterMem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
        val delta = (afterMem - beforeMem).coerceAtLeast(0L)

        val msg = if (delta > 0L) {
            "Requested background trim across $trimmedPackages user app(s); available RAM increased by ${ByteFormatters.formatBytes(delta)}."
        } else {
            "Requested background trim across $trimmedPackages user app(s); available RAM steady at ${ByteFormatters.formatBytes(afterMem)}."
        }

        return ActionExecutionResult(
            action = "RECLAIM_MEMORY",
            executed = true,
            supported = true,
            requiresTvConfirmation = false,
            bytesFreed = delta,
            message = msg,
            timestampMs = now
        )
    }

    fun executeAppShortcut(context: Context, packageName: String, action: String): ActionExecutionResult {
        val now = System.currentTimeMillis()
        val pm = context.packageManager
        val cleanPkg = packageName.trim()

        val appInfo = try {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(cleanPkg, 0)
        } catch (_: Throwable) {
            return ActionExecutionResult(
                action = action,
                executed = false,
                supported = false,
                requiresTvConfirmation = false,
                bytesFreed = 0L,
                message = "Package '$cleanPkg' is not visible or not installed on TV.",
                timestampMs = now
            )
        }

        return when (action.uppercase()) {
            "OPEN_APP_INFO" -> {
                return try {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", cleanPkg, null)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pm.resolveActivity(intent, 0) == null) {
                        ActionExecutionResult(
                            action = action,
                            executed = false,
                            supported = false,
                            requiresTvConfirmation = false,
                            bytesFreed = 0L,
                            message = "TV firmware does not expose App Info settings screen.",
                            timestampMs = now
                        )
                    } else {
                        context.startActivity(intent)
                        ActionExecutionResult(
                            action = action,
                            executed = true,
                            supported = true,
                            requiresTvConfirmation = false,
                            bytesFreed = 0L,
                            message = "Opened App Info for '$cleanPkg' on TV screen (Clear Cache / Force Stop available).",
                            timestampMs = now
                        )
                    }
                } catch (e: Throwable) {
                    ActionExecutionResult(
                        action = action,
                        executed = false,
                        supported = false,
                        requiresTvConfirmation = false,
                        bytesFreed = 0L,
                        message = "Could not open App Info: ${e.message}",
                        timestampMs = now
                    )
                }
            }

            "LAUNCH_APP" -> {
                val launchIntent = pm.getLeanbackLaunchIntentForPackage(cleanPkg)
                    ?: pm.getLaunchIntentForPackage(cleanPkg)
                if (launchIntent == null) {
                    ActionExecutionResult(
                        action = action,
                        executed = false,
                        supported = false,
                        requiresTvConfirmation = false,
                        bytesFreed = 0L,
                        message = "Package '$cleanPkg' has no TV or mobile launch activity.",
                        timestampMs = now
                    )
                } else {
                    return try {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launchIntent)
                        ActionExecutionResult(
                            action = action,
                            executed = true,
                            supported = true,
                            requiresTvConfirmation = false,
                            bytesFreed = 0L,
                            message = "Launched '$cleanPkg' on TV.",
                            timestampMs = now
                        )
                    } catch (e: Throwable) {
                        ActionExecutionResult(
                            action = action,
                            executed = false,
                            supported = false,
                            requiresTvConfirmation = false,
                            bytesFreed = 0L,
                            message = "Launch failed: ${e.message}",
                            timestampMs = now
                        )
                    }
                }
            }

            "REQUEST_UNINSTALL" -> {
                val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSys = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                if (isSys && !isUpdatedSys) {
                    return ActionExecutionResult(
                        action = action,
                        executed = false,
                        supported = false,
                        requiresTvConfirmation = false,
                        bytesFreed = 0L,
                        message = "System package '$cleanPkg' sits on read-only partition and cannot be uninstalled.",
                        timestampMs = now
                    )
                }
                if (cleanPkg == context.packageName) {
                    return ActionExecutionResult(
                        action = action,
                        executed = false,
                        supported = false,
                        requiresTvConfirmation = false,
                        bytesFreed = 0L,
                        message = "Refusing to uninstall active TV Reset Bridge companion.",
                        timestampMs = now
                    )
                }
                return try {
                    @Suppress("DEPRECATION")
                    val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", cleanPkg, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    ActionExecutionResult(
                        action = action,
                        executed = true,
                        supported = true,
                        requiresTvConfirmation = true,
                        bytesFreed = 0L,
                        message = "Displayed Android uninstall confirmation for '$cleanPkg' on TV screen.",
                        timestampMs = now
                    )
                } catch (e: Throwable) {
                    ActionExecutionResult(
                        action = action,
                        executed = false,
                        supported = false,
                        requiresTvConfirmation = false,
                        bytesFreed = 0L,
                        message = "Uninstall prompt unavailable: ${e.message}",
                        timestampMs = now
                    )
                }
            }

            else -> ActionExecutionResult(
                action = action,
                executed = false,
                supported = false,
                requiresTvConfirmation = false,
                bytesFreed = 0L,
                message = "Unsupported app shortcut action '$action'.",
                timestampMs = now
            )
        }
    }

    fun openSystemSettings(context: Context): ActionExecutionResult {
        val now = System.currentTimeMillis()
        val pm = context.packageManager
        val candidates = listOf(
            Settings.ACTION_PRIVACY_SETTINGS,
            Settings.ACTION_DEVICE_INFO_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        for (act in candidates) {
            try {
                val intent = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pm.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return ActionExecutionResult(
                        action = "OPEN_SYSTEM_SETTINGS",
                        executed = true,
                        supported = true,
                        requiresTvConfirmation = true,
                        bytesFreed = 0L,
                        message = "Opened Android System Settings on TV screen (manual navigation only — not an automated reset).",
                        timestampMs = now
                    )
                }
            } catch (_: Throwable) {
            }
        }
        return ActionExecutionResult(
            action = "OPEN_SYSTEM_SETTINGS",
            executed = false,
            supported = false,
            requiresTvConfirmation = false,
            bytesFreed = 0L,
            message = "Could not resolve Android System Settings activity on this TV.",
            timestampMs = now
        )
    }

    /**
     * Triggered after remote Phone pairing + token verification. Always surfaces the
     * mandatory TV confirmation screen before invoking any destructive wipe API.
     */
    fun requestAuthorizedResetWithTvScreenConfirmation(
        context: Context,
        method: ResetMethodType,
        requestedByPhone: String
    ): ActionExecutionResult {
        val now = System.currentTimeMillis()
        val cap = ResetCapabilityInspector.inspect(context)
        val verifiedMethod = cap.methods.firstOrNull { it.method == method && it.supported && it.authorized }
        if (!cap.canExecuteAuthorizedReset || verifiedMethod == null) {
            return ActionExecutionResult(
                action = "FACTORY_RESET",
                executed = false,
                supported = false,
                requiresTvConfirmation = true,
                bytesFreed = 0L,
                message = "${ResetCapabilityReport.UNSUPPORTED_HEADLINE}: ${cap.missingPermissionSummary}",
                timestampMs = now
            )
        }

        ConfirmActionActivity.launchForFactoryReset(
            context = context,
            method = verifiedMethod.method,
            requestedBy = "Paired Phone ($requestedByPhone)"
        )

        return ActionExecutionResult(
            action = "FACTORY_RESET_PENDING_TV_CONFIRMATION",
            executed = false,
            supported = true,
            requiresTvConfirmation = true,
            bytesFreed = 0L,
            message = "Authorized reset verified (${verifiedMethod.method.name}). Final confirmation screen is now displayed on the TV — approve on TV within 30s to erase.",
            timestampMs = now
        )
    }

    /**
     * Performs the actual authorized factory reset ONLY after explicit confirmation on
     * the TV's ConfirmActionActivity and real-time re-verification of OS privileges.
     */
    fun executeAuthorizedResetNow(context: Context, method: ResetMethodType): Result<String> {
        val cap = ResetCapabilityInspector.inspect(context)
        val methodStatus = cap.methods.firstOrNull { it.method == method }
        if (!cap.canExecuteAuthorizedReset || methodStatus == null || !methodStatus.authorized) {
            return Result.failure(
                SecurityException("${ResetCapabilityReport.UNSUPPORTED_HEADLINE}: ${cap.missingPermissionSummary}")
            )
        }

        return try {
            when (method) {
                ResetMethodType.DEVICE_OWNER_WIPE,
                ResetMethodType.DEVICE_ADMIN_POLICY -> {
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                        ?: return Result.failure(IllegalStateException("DevicePolicyManager unavailable"))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        dpm.isDeviceOwnerApp(context.packageName)
                    ) {
                        dpm.wipeDevice(0)
                    } else {
                        @Suppress("DEPRECATION")
                        dpm.wipeData(0)
                    }
                    Result.success("Invoked authorized DevicePolicyManager factory wipe.")
                }

                ResetMethodType.MASTER_CLEAR_PRIVILEGED -> {
                    val intent = Intent("android.intent.action.FACTORY_RESET").apply {
                        setPackage("android")
                        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        putExtra("android.intent.extra.REASON", "TVResetBridgeAuthorized")
                        putExtra("android.intent.extra.WIPE_EXTERNAL_STORAGE", false)
                    }
                    context.sendBroadcast(intent)
                    Result.success("Dispatched privileged ACTION_FACTORY_RESET broadcast to Android system.")
                }

                ResetMethodType.RECOVERY_SYSTEM_PRIVILEGED -> {
                    Thread({
                        try {
                            RecoverySystem.rebootWipeUserData(context)
                        } catch (_: Throwable) {
                        }
                    }, "tvbridge-recovery-wipe").start()
                    Result.success("Initiated RecoverySystem.rebootWipeUserData.")
                }

                ResetMethodType.MANUFACTURER_VENDOR_API -> {
                    return Result.failure(
                        UnsupportedOperationException("Vendor reset API requires explicit OEM service binding.")
                    )
                }
            }
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun deleteChildren(dir: File?): Long {
        if (dir == null || !dir.exists() || !dir.isDirectory) return 0L
        val files = dir.listFiles() ?: return 0L
        var freed = 0L
        for (f in files) {
            if (f.isDirectory) {
                freed += deleteChildren(f)
                val len = f.length()
                if (f.delete()) freed += len
            } else {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        return freed
    }
}
