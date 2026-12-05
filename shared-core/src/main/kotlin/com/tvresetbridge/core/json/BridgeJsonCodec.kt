package com.tvresetbridge.core.json

import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.InstalledAppEntry
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.PairingChallengeResponse
import com.tvresetbridge.core.model.PairingVerifyResponse
import com.tvresetbridge.core.model.PublicPingResponse
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodStatus
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.model.ResetPrepareResponse
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo

object BridgeJsonCodec {

    fun encodeDeviceInfo(d: TvDeviceInfo): JsonObj = JsonObj()
        .put("brand", d.brand)
        .put("manufacturer", d.manufacturer)
        .put("model", d.model)
        .put("device", d.device)
        .put("product", d.product)
        .put("androidRelease", d.androidRelease)
        .put("sdkInt", d.sdkInt)
        .put("securityPatch", d.securityPatch)
        .put("firmwareDisplay", d.firmwareDisplay)
        .put("buildId", d.buildId)
        .put("incrementalVersion", d.incrementalVersion)
        .put("primaryAbi", d.primaryAbi)
        .put("supportedAbis", d.supportedAbis)
        .put("cpuArchitecture", d.cpuArchitecture)
        .put("boardPlatform", d.boardPlatform)
        .put("hardware", d.hardware)
        .put("isDexanDx32s1", d.isDexanDx32s1)
        .put("isLowRamDevice", d.isLowRamDevice)

    fun decodeDeviceInfo(o: JsonObj): TvDeviceInfo = TvDeviceInfo(
        brand = o.optString("brand"),
        manufacturer = o.optString("manufacturer"),
        model = o.optString("model"),
        device = o.optString("device"),
        product = o.optString("product"),
        androidRelease = o.optString("androidRelease"),
        sdkInt = o.optInt("sdkInt"),
        securityPatch = o.optString("securityPatch"),
        firmwareDisplay = o.optString("firmwareDisplay"),
        buildId = o.optString("buildId"),
        incrementalVersion = o.optString("incrementalVersion"),
        primaryAbi = o.optString("primaryAbi"),
        supportedAbis = o.optArr("supportedAbis").toStringList(),
        cpuArchitecture = o.optString("cpuArchitecture"),
        boardPlatform = o.optString("boardPlatform"),
        hardware = o.optString("hardware"),
        isDexanDx32s1 = o.optBoolean("isDexanDx32s1"),
        isLowRamDevice = o.optBoolean("isLowRamDevice")
    )

    fun encodeStorage(s: StorageSnapshot): JsonObj = JsonObj()
        .put("dataPath", s.dataPath)
        .put("totalBytes", s.totalBytes)
        .put("availableBytes", s.availableBytes)
        .put("usedBytes", s.usedBytes)
        .put("usedPercent", s.usedPercent)
        .put("isLowStorage", s.isLowStorage)
        .put("lowStorageThresholdBytes", s.lowStorageThresholdBytes)
        .put("ownCacheBytes", s.ownCacheBytes)

    fun decodeStorage(o: JsonObj): StorageSnapshot = StorageSnapshot(
        dataPath = o.optString("dataPath", "/data"),
        totalBytes = o.optLong("totalBytes"),
        availableBytes = o.optLong("availableBytes"),
        usedBytes = o.optLong("usedBytes"),
        usedPercent = o.optInt("usedPercent"),
        isLowStorage = o.optBoolean("isLowStorage"),
        lowStorageThresholdBytes = o.optLong("lowStorageThresholdBytes"),
        ownCacheBytes = o.optLong("ownCacheBytes")
    )

    fun encodeMemory(m: MemorySnapshot): JsonObj = JsonObj()
        .put("totalBytes", m.totalBytes)
        .put("availableBytes", m.availableBytes)
        .put("usedBytes", m.usedBytes)
        .put("usedPercent", m.usedPercent)
        .put("thresholdBytes", m.thresholdBytes)
        .put("isSystemLowMemory", m.isSystemLowMemory)
        .put("isLowRamDeviceFlag", m.isLowRamDeviceFlag)
        .put("appHeapUsedBytes", m.appHeapUsedBytes)
        .put("appHeapMaxBytes", m.appHeapMaxBytes)

    fun decodeMemory(o: JsonObj): MemorySnapshot = MemorySnapshot(
        totalBytes = o.optLong("totalBytes"),
        availableBytes = o.optLong("availableBytes"),
        usedBytes = o.optLong("usedBytes"),
        usedPercent = o.optInt("usedPercent"),
        thresholdBytes = o.optLong("thresholdBytes"),
        isSystemLowMemory = o.optBoolean("isSystemLowMemory"),
        isLowRamDeviceFlag = o.optBoolean("isLowRamDeviceFlag"),
        appHeapUsedBytes = o.optLong("appHeapUsedBytes"),
        appHeapMaxBytes = o.optLong("appHeapMaxBytes")
    )

    fun encodeAppEntry(a: InstalledAppEntry): JsonObj = JsonObj()
        .put("packageName", a.packageName)
        .put("label", a.label)
        .put("versionName", a.versionName)
        .put("versionCode", a.versionCode)
        .put("apkSizeBytes", a.apkSizeBytes)
        .put("cacheSizeBytes", a.cacheSizeBytes)
        .put("dataSizeBytes", a.dataSizeBytes)
        .put("isSystemApp", a.isSystemApp)
        .put("isEnabled", a.isEnabled)
        .put("isLaunchable", a.isLaunchable)
        .put("canRequestUninstall", a.canRequestUninstall)

    fun decodeAppEntry(o: JsonObj): InstalledAppEntry = InstalledAppEntry(
        packageName = o.optString("packageName"),
        label = o.optString("label"),
        versionName = o.optString("versionName"),
        versionCode = o.optLong("versionCode"),
        apkSizeBytes = o.optLong("apkSizeBytes"),
        cacheSizeBytes = o.optNullableLong("cacheSizeBytes"),
        dataSizeBytes = o.optNullableLong("dataSizeBytes"),
        isSystemApp = o.optBoolean("isSystemApp"),
        isEnabled = o.optBoolean("isEnabled", true),
        isLaunchable = o.optBoolean("isLaunchable"),
        canRequestUninstall = o.optBoolean("canRequestUninstall")
    )

    fun encodeAppListReport(r: AppListReport): JsonObj {
        val arr = JsonArr()
        for (app in r.apps) {
            arr.add(encodeAppEntry(app))
        }
        return JsonObj()
            .put("visibilityMode", r.visibilityMode)
            .put("usageStatsGranted", r.usageStatsGranted)
            .put("totalCount", r.totalCount)
            .put("userAppCount", r.userAppCount)
            .put("systemAppCount", r.systemAppCount)
            .put("apps", arr)
            .put("limitationNote", r.limitationNote)
    }

    fun decodeAppListReport(o: JsonObj): AppListReport {
        val arr = o.optArr("apps")
        val apps = ArrayList<InstalledAppEntry>(arr.size)
        for (i in 0 until arr.size) {
            apps.add(decodeAppEntry(arr.getObj(i)))
        }
        return AppListReport(
            visibilityMode = o.optString("visibilityMode"),
            usageStatsGranted = o.optBoolean("usageStatsGranted"),
            totalCount = o.optInt("totalCount", apps.size),
            userAppCount = o.optInt("userAppCount"),
            systemAppCount = o.optInt("systemAppCount"),
            apps = apps,
            limitationNote = o.optNullableString("limitationNote")
        )
    }

    fun encodeResetMethodStatus(s: ResetMethodStatus): JsonObj = JsonObj()
        .put("method", s.method.name)
        .put("title", s.title)
        .put("supported", s.supported)
        .put("authorized", s.authorized)
        .put("requiredPermission", s.requiredPermission)
        .put("detailMessage", s.detailMessage)

    fun decodeResetMethodStatus(o: JsonObj): ResetMethodStatus = ResetMethodStatus(
        method = parseResetMethod(o.optString("method")) ?: ResetMethodType.DEVICE_OWNER_WIPE,
        title = o.optString("title"),
        supported = o.optBoolean("supported"),
        authorized = o.optBoolean("authorized"),
        requiredPermission = o.optString("requiredPermission"),
        detailMessage = o.optString("detailMessage")
    )

    fun encodeResetCapability(r: ResetCapabilityReport): JsonObj {
        val arr = JsonArr()
        for (m in r.methods) {
            arr.add(encodeResetMethodStatus(m))
        }
        return JsonObj()
            .put("canExecuteAuthorizedReset", r.canExecuteAuthorizedReset)
            .put("activeAuthorizedMethod", r.activeAuthorizedMethod?.name)
            .put("headlineStatus", r.headlineStatus)
            .put("missingPermissionSummary", r.missingPermissionSummary)
            .put("canOpenSystemSettingsFallback", r.canOpenSystemSettingsFallback)
            .put("methods", arr)
            .put("checkedAtEpochMs", r.checkedAtEpochMs)
    }

    fun decodeResetCapability(o: JsonObj): ResetCapabilityReport {
        val arr = o.optArr("methods")
        val methods = ArrayList<ResetMethodStatus>(arr.size)
        for (i in 0 until arr.size) {
            methods.add(decodeResetMethodStatus(arr.getObj(i)))
        }
        return ResetCapabilityReport(
            canExecuteAuthorizedReset = o.optBoolean("canExecuteAuthorizedReset"),
            activeAuthorizedMethod = parseResetMethod(o.optNullableString("activeAuthorizedMethod")),
            headlineStatus = o.optString("headlineStatus", ResetCapabilityReport.UNSUPPORTED_HEADLINE),
            missingPermissionSummary = o.optString("missingPermissionSummary"),
            canOpenSystemSettingsFallback = o.optBoolean("canOpenSystemSettingsFallback"),
            methods = methods,
            checkedAtEpochMs = o.optLong("checkedAtEpochMs")
        )
    }

    fun encodeDiagnosticReport(d: DiagnosticReport): JsonObj = JsonObj()
        .put("device", encodeDeviceInfo(d.device))
        .put("storage", encodeStorage(d.storage))
        .put("memory", encodeMemory(d.memory))
        .put("resetCapability", encodeResetCapability(d.resetCapability))
        .put("uptimeMillis", d.uptimeMillis)
        .put("kernelVersion", d.kernelVersion)
        .put("selinuxMode", d.selinuxMode)
        .put("localIpAddress", d.localIpAddress)
        .put("listeningPort", d.listeningPort)
        .put("tlsCertFingerprintShort", d.tlsCertFingerprintShort)
        .put("wifiRssiDbm", d.wifiRssiDbm)
        .put("wifiLinkSpeedMbps", d.wifiLinkSpeedMbps)
        .put("packageVisibilityMode", d.packageVisibilityMode)
        .put("usageAccessGranted", d.usageAccessGranted)
        .put("deviceAdminActive", d.deviceAdminActive)
        .put("deviceOwnerActive", d.deviceOwnerActive)
        .put("advisories", d.advisories)
        .put("recentAuditEvents", d.recentAuditEvents)

    fun decodeDiagnosticReport(o: JsonObj): DiagnosticReport = DiagnosticReport(
        device = decodeDeviceInfo(o.getObj("device")),
        storage = decodeStorage(o.getObj("storage")),
        memory = decodeMemory(o.getObj("memory")),
        resetCapability = decodeResetCapability(o.getObj("resetCapability")),
        uptimeMillis = o.optLong("uptimeMillis"),
        kernelVersion = o.optString("kernelVersion"),
        selinuxMode = o.optString("selinuxMode"),
        localIpAddress = o.optString("localIpAddress"),
        listeningPort = o.optInt("listeningPort"),
        tlsCertFingerprintShort = o.optString("tlsCertFingerprintShort"),
        wifiRssiDbm = o.optNullableInt("wifiRssiDbm"),
        wifiLinkSpeedMbps = o.optNullableInt("wifiLinkSpeedMbps"),
        packageVisibilityMode = o.optString("packageVisibilityMode"),
        usageAccessGranted = o.optBoolean("usageAccessGranted"),
        deviceAdminActive = o.optBoolean("deviceAdminActive"),
        deviceOwnerActive = o.optBoolean("deviceOwnerActive"),
        advisories = o.optArr("advisories").toStringList(),
        recentAuditEvents = o.optArr("recentAuditEvents").toStringList()
    )

    fun encodeActionResult(r: ActionExecutionResult): JsonObj = JsonObj()
        .put("action", r.action)
        .put("executed", r.executed)
        .put("supported", r.supported)
        .put("requiresTvConfirmation", r.requiresTvConfirmation)
        .put("bytesFreed", r.bytesFreed)
        .put("message", r.message)
        .put("timestampMs", r.timestampMs)

    fun decodeActionResult(o: JsonObj): ActionExecutionResult = ActionExecutionResult(
        action = o.optString("action"),
        executed = o.optBoolean("executed"),
        supported = o.optBoolean("supported"),
        requiresTvConfirmation = o.optBoolean("requiresTvConfirmation"),
        bytesFreed = o.optLong("bytesFreed"),
        message = o.optString("message"),
        timestampMs = o.optLong("timestampMs")
    )

    fun encodePublicPing(p: PublicPingResponse): JsonObj = JsonObj()
        .put("protocolVersion", p.protocolVersion)
        .put("serviceName", p.serviceName)
        .put("brand", p.brand)
        .put("model", p.model)
        .put("pairingAvailable", p.pairingAvailable)
        .put("pairingExpiresInSec", p.pairingExpiresInSec)
        .put("serverTimeMs", p.serverTimeMs)
        .put("tlsCertFingerprintSha256", p.tlsCertFingerprintSha256)

    fun decodePublicPing(o: JsonObj): PublicPingResponse = PublicPingResponse(
        protocolVersion = o.optInt("protocolVersion", 1),
        serviceName = o.optString("serviceName"),
        brand = o.optString("brand"),
        model = o.optString("model"),
        pairingAvailable = o.optBoolean("pairingAvailable"),
        pairingExpiresInSec = o.optLong("pairingExpiresInSec"),
        serverTimeMs = o.optLong("serverTimeMs"),
        tlsCertFingerprintSha256 = o.optString("tlsCertFingerprintSha256")
    )

    fun encodeChallenge(c: PairingChallengeResponse): JsonObj = JsonObj()
        .put("challengeId", c.challengeId)
        .put("serverNonce", c.serverNonce)
        .put("serverTimeMs", c.serverTimeMs)
        .put("expiresInMs", c.expiresInMs)

    fun decodeChallenge(o: JsonObj): PairingChallengeResponse = PairingChallengeResponse(
        challengeId = o.optString("challengeId"),
        serverNonce = o.optString("serverNonce"),
        serverTimeMs = o.optLong("serverTimeMs"),
        expiresInMs = o.optLong("expiresInMs")
    )

    fun encodePairingVerify(v: PairingVerifyResponse): JsonObj = JsonObj()
        .put("sessionId", v.sessionId)
        .put("sessionSecretHex", v.sessionSecretHex)
        .put("serverProofHex", v.serverProofHex)
        .put("serverTimeMs", v.serverTimeMs)
        .put("sessionIdleTimeoutMs", v.sessionIdleTimeoutMs)
        .put("tvDevice", encodeDeviceInfo(v.tvDevice))
        .put("resetCapability", encodeResetCapability(v.resetCapability))

    fun decodePairingVerify(o: JsonObj): PairingVerifyResponse = PairingVerifyResponse(
        sessionId = o.optString("sessionId"),
        sessionSecretHex = o.optString("sessionSecretHex"),
        serverProofHex = o.optString("serverProofHex"),
        serverTimeMs = o.optLong("serverTimeMs"),
        sessionIdleTimeoutMs = o.optLong("sessionIdleTimeoutMs"),
        tvDevice = decodeDeviceInfo(o.getObj("tvDevice")),
        resetCapability = decodeResetCapability(o.getObj("resetCapability"))
    )

    fun encodeResetPrepare(r: ResetPrepareResponse): JsonObj = JsonObj()
        .put("supported", r.supported)
        .put("confirmationToken", r.confirmationToken)
        .put("method", r.method?.name)
        .put("expiresInMs", r.expiresInMs)
        .put("requiresTvScreenApproval", r.requiresTvScreenApproval)
        .put("message", r.message)

    fun decodeResetPrepare(o: JsonObj): ResetPrepareResponse = ResetPrepareResponse(
        supported = o.optBoolean("supported"),
        confirmationToken = o.optNullableString("confirmationToken"),
        method = parseResetMethod(o.optNullableString("method")),
        expiresInMs = o.optLong("expiresInMs"),
        requiresTvScreenApproval = o.optBoolean("requiresTvScreenApproval"),
        message = o.optString("message")
    )

    fun parseResetMethod(raw: String?): ResetMethodType? {
        if (raw.isNullOrBlank()) return null
        return ResetMethodType.entries.firstOrNull { it.name == raw }
    }
}
