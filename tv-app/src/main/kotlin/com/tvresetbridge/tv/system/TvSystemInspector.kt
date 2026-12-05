package com.tvresetbridge.tv.system

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DexanTargetSpec
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.InstalledAppEntry
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.tv.admin.TvDeviceAdminReceiver
import java.io.File

object TvSystemInspector {

    fun collectDeviceInfo(context: Context): TvDeviceInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lowRamFlag = am?.isLowRamDevice == true ||
            SystemPropertyReader.getProp("ro.config.low_ram", "false").equals("true", ignoreCase = true)

        val brand = Build.BRAND.orEmpty().ifBlank { "Unknown" }
        val manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Unknown" }
        val model = Build.MODEL.orEmpty().ifBlank { "Unknown" }

        val abis = Build.SUPPORTED_ABIS?.toList()?.filter { it.isNotBlank() }.orEmpty()
        val primaryAbi = abis.firstOrNull() ?: System.getProperty("os.arch").orEmpty().ifBlank { "unknown" }
        val cpuArch = System.getProperty("os.arch").orEmpty().ifBlank { primaryAbi }
        val boardPlatform = SystemPropertyReader.getProp("ro.board.platform", Build.BOARD.orEmpty())

        val displayFw = SystemPropertyReader.getProp(
            "ro.vendor.build.version.incremental",
            SystemPropertyReader.getProp("ro.build.display.id", Build.DISPLAY.orEmpty())
        ).ifBlank { Build.ID.orEmpty() }

        return TvDeviceInfo(
            brand = brand,
            manufacturer = manufacturer,
            model = model,
            device = Build.DEVICE.orEmpty(),
            product = Build.PRODUCT.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
            firmwareDisplay = displayFw,
            buildId = Build.ID.orEmpty(),
            incrementalVersion = Build.VERSION.INCREMENTAL.orEmpty(),
            primaryAbi = primaryAbi,
            supportedAbis = abis,
            cpuArchitecture = cpuArch,
            boardPlatform = boardPlatform,
            hardware = Build.HARDWARE.orEmpty(),
            isDexanDx32s1 = DexanTargetSpec.matchesTargetModel(brand, manufacturer, model),
            isLowRamDevice = lowRamFlag
        )
    }

    fun collectStorageSnapshot(context: Context): StorageSnapshot {
        val dataDir = Environment.getDataDirectory()
        val stat = StatFs(dataDir.path)
        val total = stat.totalBytes
        val avail = stat.availableBytes
        val used = (total - avail).coerceAtLeast(0L)
        val pct = if (total > 0L) ((used * 100L) / total).toInt().coerceIn(0, 100) else 0

        // Android's DeviceStorageMonitorService defaults to min(10% of /data, 500 MB);
        // on 4 GB TVs we enforce at least 256 MB warning threshold.
        val tenPercent = (total / 10L).coerceAtMost(500L * 1024L * 1024L)
        val lowThreshold = maxOf(tenPercent, DexanTargetSpec.CRITICAL_STORAGE_THRESHOLD_BYTES).coerceAtMost(total / 2L)

        val ownCache = computeDirectoryBytes(context.cacheDir, maxDepth = 4) +
            computeDirectoryBytes(context.codeCacheDir, maxDepth = 4)

        return StorageSnapshot(
            dataPath = dataDir.absolutePath,
            totalBytes = total,
            availableBytes = avail,
            usedBytes = used,
            usedPercent = pct,
            isLowStorage = avail <= lowThreshold,
            lowStorageThresholdBytes = lowThreshold,
            ownCacheBytes = ownCache
        )
    }

    fun collectMemorySnapshot(context: Context): MemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val total = memInfo.totalMem.coerceAtLeast(1L)
        val avail = memInfo.availMem.coerceAtLeast(0L)
        val used = (total - avail).coerceAtLeast(0L)
        val pct = ((used * 100L) / total).toInt().coerceIn(0, 100)

        val runtime = Runtime.getRuntime()
        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val heapMax = runtime.maxMemory()

        return MemorySnapshot(
            totalBytes = memInfo.totalMem,
            availableBytes = avail,
            usedBytes = used,
            usedPercent = pct,
            thresholdBytes = memInfo.threshold,
            isSystemLowMemory = memInfo.lowMemory,
            isLowRamDeviceFlag = am?.isLowRamDevice == true,
            appHeapUsedBytes = heapUsed,
            appHeapMaxBytes = heapMax
        )
    }

    fun collectInstalledApps(context: Context, includeSystem: Boolean): AppListReport {
        val pm = context.packageManager
        val usageAccess = hasUsageStatsPermission(context)

        val visibilityMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val granted = context.checkSelfPermission("android.permission.QUERY_ALL_PACKAGES") ==
                PackageManager.PERMISSION_GRANTED
            if (granted) "FULL_QUERY_ALL_PACKAGES" else "FILTERED_LAUNCHER_QUERIES"
        } else {
            "FULL_PRE_ANDROID_11"
        }

        val packages: List<PackageInfo> = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        } catch (_: Throwable) {
            emptyList()
        }

        val ssm = if (usageAccess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
        } else {
            null
        }

        val entries = ArrayList<InstalledAppEntry>(packages.size.coerceAtMost(250))
        var userCount = 0
        var systemCount = 0

        for (pkgInfo in packages) {
            val appInfo = pkgInfo.applicationInfo ?: continue
            val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSys = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (isSys) systemCount++ else userCount++
            if (!includeSystem && isSys && !isUpdatedSys) continue

            val label = try {
                pm.getApplicationLabel(appInfo).toString().trim()
            } catch (_: Throwable) {
                ""
            }.ifEmpty { pkgInfo.packageName }

            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }

            val apkSize = try {
                val src = appInfo.sourceDir
                if (!src.isNullOrBlank()) File(src).length() else 0L
            } catch (_: Throwable) {
                0L
            }

            var cacheBytes: Long? = null
            var dataBytes: Long? = null
            if (ssm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val stats = ssm.queryStatsForPackage(
                        StorageManager.UUID_DEFAULT,
                        pkgInfo.packageName,
                        Process.myUserHandle()
                    )
                    cacheBytes = stats.cacheBytes
                    dataBytes = stats.dataBytes
                } catch (_: Throwable) {
                    // Package may be in another user/storage volume
                }
            }

            val launchable = pm.getLeanbackLaunchIntentForPackage(pkgInfo.packageName) != null ||
                pm.getLaunchIntentForPackage(pkgInfo.packageName) != null

            val canUninstall = (!isSys || isUpdatedSys) && pkgInfo.packageName != context.packageName

            entries.add(
                InstalledAppEntry(
                    packageName = pkgInfo.packageName,
                    label = label,
                    versionName = pkgInfo.versionName ?: "N/A",
                    versionCode = versionCode,
                    apkSizeBytes = apkSize,
                    cacheSizeBytes = cacheBytes,
                    dataSizeBytes = dataBytes,
                    isSystemApp = isSys,
                    isEnabled = appInfo.enabled,
                    isLaunchable = launchable,
                    canRequestUninstall = canUninstall
                )
            )
        }

        entries.sortWith(
            compareBy<InstalledAppEntry> { it.isSystemApp }
                .thenBy { it.label.lowercase() }
        )

        val limitation = buildString {
            if (visibilityMode == "FILTERED_LAUNCHER_QUERIES") {
                append("Android 11+ restricted full package visibility; showing launchable TV/system packages. ")
            }
            if (!usageAccess) {
                append("Per-app cache sizes require Usage Access (Settings > Security > Usage Access); APK sizes are shown.")
            }
        }.trim().ifEmpty { null }

        return AppListReport(
            visibilityMode = visibilityMode,
            usageStatsGranted = usageAccess,
            totalCount = userCount + systemCount,
            userAppCount = userCount,
            systemAppCount = systemCount,
            apps = entries,
            limitationNote = limitation
        )
    }

    fun collectDiagnosticReport(
        context: Context,
        localIp: String,
        listeningPort: Int,
        tlsCertShortFp: String,
        recentAuditEvents: List<String>
    ): DiagnosticReport {
        val device = collectDeviceInfo(context)
        val storage = collectStorageSnapshot(context)
        val memory = collectMemorySnapshot(context)
        val resetCap = ResetCapabilityInspector.inspect(context)
        val usageAccess = hasUsageStatsPermission(context)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val adminActive = try {
            dpm?.isAdminActive(TvDeviceAdminReceiver.componentName(context)) == true
        } catch (_: Throwable) {
            false
        }
        val ownerActive = try {
            dpm?.isDeviceOwnerApp(context.packageName) == true
        } catch (_: Throwable) {
            false
        }

        var rssi: Int? = null
        var linkSpeed: Int? = null
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val info = wm?.connectionInfo
            if (info != null && info.networkId != -1) {
                rssi = info.rssi
                linkSpeed = info.linkSpeed
            }
        } catch (_: Throwable) {
        }

        val visibilityMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (context.checkSelfPermission("android.permission.QUERY_ALL_PACKAGES") == PackageManager.PERMISSION_GRANTED) {
                "FULL_QUERY_ALL_PACKAGES"
            } else {
                "FILTERED_LAUNCHER_QUERIES"
            }
        } else {
            "FULL_PRE_ANDROID_11"
        }

        val advisories = DexanTargetSpec.evaluateAdvisories(device, memory, storage)

        return DiagnosticReport(
            device = device,
            storage = storage,
            memory = memory,
            resetCapability = resetCap,
            uptimeMillis = SystemClock.elapsedRealtime(),
            kernelVersion = SystemPropertyReader.readKernelVersion(),
            selinuxMode = SystemPropertyReader.readSelinuxStatus(),
            localIpAddress = localIp,
            listeningPort = listeningPort,
            tlsCertFingerprintShort = tlsCertShortFp,
            wifiRssiDbm = rssi,
            wifiLinkSpeedMbps = linkSpeed,
            packageVisibilityMode = visibilityMode,
            usageAccessGranted = usageAccess,
            deviceAdminActive = adminActive,
            deviceOwnerActive = ownerActive,
            advisories = advisories,
            recentAuditEvents = recentAuditEvents
        )
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return false
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    internal fun computeDirectoryBytes(dir: File?, maxDepth: Int): Long {
        if (dir == null || !dir.exists() || maxDepth < 0) return 0L
        if (dir.isFile) return dir.length()
        val children = dir.listFiles() ?: return 0L
        var sum = 0L
        for (child in children) {
            sum += if (child.isDirectory) {
                computeDirectoryBytes(child, maxDepth - 1)
            } else {
                child.length()
            }
        }
        return sum
    }
}
