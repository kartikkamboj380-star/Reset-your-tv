package com.tvresetbridge.core.model

object ProtocolConstants {
    const val PROTOCOL_VERSION: Int = 1
    const val NSD_SERVICE_TYPE: String = "_tvresetbridge._tcp."
    const val NSD_SERVICE_NAME_PREFIX: String = "TVResetBridge"
    const val DEFAULT_PORT: Int = 9443

    const val PAIRING_CODE_DIGITS: Int = 6
    const val PAIRING_TTL_MS: Long = 5 * 60 * 1000L
    const val CHALLENGE_TTL_MS: Long = 30 * 1000L
    const val MAX_FAILED_PAIRING_ATTEMPTS: Int = 3
    const val PAIRING_LOCKOUT_MS: Long = 15 * 1000L

    const val SESSION_IDLE_TIMEOUT_MS: Long = 30 * 60 * 1000L
    const val REPLAY_WINDOW_MS: Long = 60 * 1000L
    const val NONCE_CACHE_SIZE: Int = 256
    const val RESET_TOKEN_TTL_MS: Long = 60 * 1000L

    const val MAX_HTTP_HEADER_BYTES: Int = 8_192
    const val MAX_HTTP_BODY_BYTES: Int = 65_536
    const val SOCKET_TIMEOUT_MS: Int = 10_000

    const val HEADER_SESSION: String = "X-Bridge-Session"
    const val HEADER_TIMESTAMP: String = "X-Bridge-Timestamp"
    const val HEADER_SEQ: String = "X-Bridge-Seq"
    const val HEADER_NONCE: String = "X-Bridge-Nonce"
    const val HEADER_SIGNATURE: String = "X-Bridge-Signature"
}

/**
 * Primary target hardware profile: Dexan DX32S1 Android 11 Low-RAM TV.
 */
object DexanTargetSpec {
    const val BRAND: String = "Dexan"
    const val MODEL: String = "DX32S1"
    const val ANDROID_VERSION: String = "11"
    const val SDK_INT: Int = 30
    const val TARGET_RAM_BYTES: Long = 512L * 1024L * 1024L
    const val TARGET_STORAGE_BYTES: Long = 4096L * 1024L * 1024L
    const val TARGET_FIRMWARE: String = "20240605_234635"
    const val CRITICAL_STORAGE_THRESHOLD_BYTES: Long = 256L * 1024L * 1024L
    const val CRITICAL_RAM_THRESHOLD_BYTES: Long = 80L * 1024L * 1024L

    fun matchesTargetModel(brand: String, manufacturer: String, model: String): Boolean {
        val normModel = model.trim()
        val normBrand = brand.trim()
        val normMfg = manufacturer.trim()
        return normModel.equals(MODEL, ignoreCase = true) ||
            (normModel.contains("DX32S1", ignoreCase = true) &&
                (normBrand.contains(BRAND, ignoreCase = true) || normMfg.contains(BRAND, ignoreCase = true)))
    }

    fun evaluateAdvisories(
        device: TvDeviceInfo,
        memory: MemorySnapshot,
        storage: StorageSnapshot
    ): List<String> {
        val notes = ArrayList<String>(6)
        if (device.isDexanDx32s1) {
            notes.add("Target hardware matched: Dexan DX32S1 low-footprint mode active.")
            if (device.firmwareDisplay.contains(TARGET_FIRMWARE, ignoreCase = true) ||
                device.incrementalVersion.contains(TARGET_FIRMWARE, ignoreCase = true)
            ) {
                notes.add("Verified target firmware build: $TARGET_FIRMWARE.")
            } else {
                notes.add("Running firmware '${device.firmwareDisplay}' (reference target: $TARGET_FIRMWARE).")
            }
        } else {
            notes.add("Generic Android TV profile (${device.brand} ${device.model}); Dexan DX32S1 low-RAM optimizations remain enabled.")
        }

        if (memory.totalBytes <= 640L * 1024L * 1024L || memory.isLowRamDeviceFlag) {
            notes.add("512 MB / Low-RAM class detected: bitmap decoding disabled and network buffers capped at 64 KB.")
        }
        if (memory.isSystemLowMemory || memory.availableBytes < CRITICAL_RAM_THRESHOLD_BYTES) {
            notes.add("WARNING: Critically low free RAM (${memory.availableBytes / (1024 * 1024)} MB). Consider reclaiming background processes.")
        }
        if (storage.isLowStorage || storage.availableBytes < CRITICAL_STORAGE_THRESHOLD_BYTES) {
            notes.add("WARNING: Critically low internal storage (${storage.availableBytes / (1024 * 1024)} MB free). Clear app caches or uninstall unused apps.")
        }
        return notes
    }
}

data class TvDeviceInfo(
    val brand: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val product: String,
    val androidRelease: String,
    val sdkInt: Int,
    val securityPatch: String,
    val firmwareDisplay: String,
    val buildId: String,
    val incrementalVersion: String,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val cpuArchitecture: String,
    val boardPlatform: String,
    val hardware: String,
    val isDexanDx32s1: Boolean,
    val isLowRamDevice: Boolean
)

data class StorageSnapshot(
    val dataPath: String,
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long,
    val usedPercent: Int,
    val isLowStorage: Boolean,
    val lowStorageThresholdBytes: Long,
    val ownCacheBytes: Long
)

data class MemorySnapshot(
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long,
    val usedPercent: Int,
    val thresholdBytes: Long,
    val isSystemLowMemory: Boolean,
    val isLowRamDeviceFlag: Boolean,
    val appHeapUsedBytes: Long,
    val appHeapMaxBytes: Long
)

data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val apkSizeBytes: Long,
    val cacheSizeBytes: Long?,
    val dataSizeBytes: Long?,
    val isSystemApp: Boolean,
    val isEnabled: Boolean,
    val isLaunchable: Boolean,
    val canRequestUninstall: Boolean
)

data class AppListReport(
    val visibilityMode: String,
    val usageStatsGranted: Boolean,
    val totalCount: Int,
    val userAppCount: Int,
    val systemAppCount: Int,
    val apps: List<InstalledAppEntry>,
    val limitationNote: String?
)

enum class ResetMethodType {
    DEVICE_OWNER_WIPE,
    DEVICE_ADMIN_POLICY,
    MASTER_CLEAR_PRIVILEGED,
    RECOVERY_SYSTEM_PRIVILEGED,
    MANUFACTURER_VENDOR_API
}

data class ResetMethodStatus(
    val method: ResetMethodType,
    val title: String,
    val supported: Boolean,
    val authorized: Boolean,
    val requiredPermission: String,
    val detailMessage: String
)

data class ResetCapabilityReport(
    val canExecuteAuthorizedReset: Boolean,
    val activeAuthorizedMethod: ResetMethodType?,
    val headlineStatus: String,
    val missingPermissionSummary: String,
    val canOpenSystemSettingsFallback: Boolean,
    val methods: List<ResetMethodStatus>,
    val checkedAtEpochMs: Long
) {
    companion object {
        const val UNSUPPORTED_HEADLINE: String = "Factory Reset Not Supported"
    }
}

data class DiagnosticReport(
    val device: TvDeviceInfo,
    val storage: StorageSnapshot,
    val memory: MemorySnapshot,
    val resetCapability: ResetCapabilityReport,
    val uptimeMillis: Long,
    val kernelVersion: String,
    val selinuxMode: String,
    val localIpAddress: String,
    val listeningPort: Int,
    val tlsCertFingerprintShort: String,
    val wifiRssiDbm: Int?,
    val wifiLinkSpeedMbps: Int?,
    val packageVisibilityMode: String,
    val usageAccessGranted: Boolean,
    val deviceAdminActive: Boolean,
    val deviceOwnerActive: Boolean,
    val advisories: List<String>,
    val recentAuditEvents: List<String>
)

data class ActionExecutionResult(
    val action: String,
    val executed: Boolean,
    val supported: Boolean,
    val requiresTvConfirmation: Boolean,
    val bytesFreed: Long,
    val message: String,
    val timestampMs: Long
)

data class DiscoveredTvEndpoint(
    val serviceName: String,
    val host: String,
    val port: Int,
    val modelHint: String = "",
    val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION
)

data class PublicPingResponse(
    val protocolVersion: Int,
    val serviceName: String,
    val brand: String,
    val model: String,
    val pairingAvailable: Boolean,
    val pairingExpiresInSec: Long,
    val serverTimeMs: Long,
    val tlsCertFingerprintSha256: String
)

data class PairingChallengeResponse(
    val challengeId: String,
    val serverNonce: String,
    val serverTimeMs: Long,
    val expiresInMs: Long
)

data class PairingVerifyResponse(
    val sessionId: String,
    val sessionSecretHex: String,
    val serverProofHex: String,
    val serverTimeMs: Long,
    val sessionIdleTimeoutMs: Long,
    val tvDevice: TvDeviceInfo,
    val resetCapability: ResetCapabilityReport
)

data class ResetPrepareResponse(
    val supported: Boolean,
    val confirmationToken: String?,
    val method: ResetMethodType?,
    val expiresInMs: Long,
    val requiresTvScreenApproval: Boolean,
    val message: String
)
