package com.tvresetbridge.tv.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.tvresetbridge.core.model.InstalledAppEntry
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.security.LanSecurityValidator
import com.tvresetbridge.core.util.ByteFormatters
import com.tvresetbridge.tv.R
import com.tvresetbridge.tv.bridge.TvBridgeRuntime
import com.tvresetbridge.tv.system.ResetCapabilityInspector
import com.tvresetbridge.tv.system.TvActionExecutor
import com.tvresetbridge.tv.system.TvSystemInspector

class MainActivity : Activity() {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var cachedResetCapability: ResetCapabilityReport? = null

    private lateinit var tvDeviceSubtitle: TextView
    private lateinit var tvConnectionBadge: TextView
    private lateinit var tvPairingCode: TextView
    private lateinit var tvPairingCountdown: TextView
    private lateinit var tvEndpointInfo: TextView
    private lateinit var tvResetHeadline: TextView
    private lateinit var tvResetPermissionDetail: TextView
    private lateinit var tvHardwareSpecs: TextView
    private lateinit var tvStorageSummary: TextView
    private lateinit var pbStorage: ProgressBar
    private lateinit var tvRamSummary: TextView
    private lateinit var pbRam: ProgressBar
    private lateinit var tvAuditFeed: TextView

    private lateinit var btnNewCode: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnCleanCache: Button
    private lateinit var btnReclaimRam: Button
    private lateinit var btnInstalledApps: Button
    private lateinit var btnDiagnostics: Button
    private lateinit var btnTvSettings: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnAuthorizedReset: Button

    private val runtimeListener: () -> Unit = {
        renderPairingAndAuditState()
    }

    private val countdownRunnable = object : Runnable {
        override fun run() {
            renderPairingAndAuditState()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        wireActions()
        TvBridgeRuntime.ensureStarted(this)
        refreshSystemTelemetryAsync()
    }

    override fun onStart() {
        super.onStart()
        TvBridgeRuntime.addListener(runtimeListener)
        TvBridgeRuntime.ensureStarted(this)
    }

    override fun onResume() {
        super.onResume()
        renderPairingAndAuditState()
        refreshSystemTelemetryAsync()
        uiHandler.removeCallbacks(countdownRunnable)
        uiHandler.postDelayed(countdownRunnable, 1000L)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(countdownRunnable)
        super.onPause()
    }

    override fun onStop() {
        TvBridgeRuntime.removeListener(runtimeListener)
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        if (isFinishing) {
            TvBridgeRuntime.shutdown()
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Runtime.getRuntime().gc()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        TvBridgeRuntime.sessionManager.recordAuditEvent("Low-memory callback handled on TV")
        Runtime.getRuntime().gc()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showDiagnosticsDialog()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun bindViews() {
        tvDeviceSubtitle = findViewById(R.id.tvDeviceSubtitle)
        tvConnectionBadge = findViewById(R.id.tvConnectionBadge)
        tvPairingCode = findViewById(R.id.tvPairingCode)
        tvPairingCountdown = findViewById(R.id.tvPairingCountdown)
        tvEndpointInfo = findViewById(R.id.tvEndpointInfo)
        tvResetHeadline = findViewById(R.id.tvResetHeadline)
        tvResetPermissionDetail = findViewById(R.id.tvResetPermissionDetail)
        tvHardwareSpecs = findViewById(R.id.tvHardwareSpecs)
        tvStorageSummary = findViewById(R.id.tvStorageSummary)
        pbStorage = findViewById(R.id.pbStorage)
        tvRamSummary = findViewById(R.id.tvRamSummary)
        pbRam = findViewById(R.id.pbRam)
        tvAuditFeed = findViewById(R.id.tvAuditFeed)

        btnNewCode = findViewById(R.id.btnNewCode)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        btnCleanCache = findViewById(R.id.btnCleanCache)
        btnReclaimRam = findViewById(R.id.btnReclaimRam)
        btnInstalledApps = findViewById(R.id.btnInstalledApps)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        btnTvSettings = findViewById(R.id.btnTvSettings)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnAuthorizedReset = findViewById(R.id.btnAuthorizedReset)

        btnNewCode.post { btnNewCode.requestFocus() }
    }

    private fun wireActions() {
        btnNewCode.setOnClickListener {
            TvBridgeRuntime.sessionManager.rotatePairingCode("Generated new pairing code via TV remote")
            renderPairingAndAuditState()
        }

        btnDisconnect.setOnClickListener {
            ConfirmActionActivity.launchLocalConfirmation(this, ConfirmActionActivity.TYPE_DISCONNECT_PHONE)
        }

        btnCleanCache.setOnClickListener {
            ConfirmActionActivity.launchLocalConfirmation(this, ConfirmActionActivity.TYPE_CLEAN_CACHE)
        }

        btnReclaimRam.setOnClickListener {
            Thread({
                val res = TvActionExecutor.reclaimBackgroundMemory(applicationContext)
                TvBridgeRuntime.sessionManager.recordAuditEvent(res.message)
                uiHandler.post {
                    Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                    refreshSystemTelemetryAsync()
                }
            }, "tvbridge-ram-trim").start()
        }

        btnInstalledApps.setOnClickListener {
            showInstalledAppsDialog()
        }

        btnDiagnostics.setOnClickListener {
            showDiagnosticsDialog()
        }

        btnTvSettings.setOnClickListener {
            val res = TvActionExecutor.openSystemSettings(this)
            Toast.makeText(this, res.message, Toast.LENGTH_SHORT).show()
        }

        btnRefresh.setOnClickListener {
            TvBridgeRuntime.ensureStarted(this)
            refreshSystemTelemetryAsync()
            Toast.makeText(this, "Telemetry & capabilities refreshed", Toast.LENGTH_SHORT).show()
        }

        btnAuthorizedReset.setOnClickListener {
            val cap = cachedResetCapability ?: ResetCapabilityInspector.inspect(this)
            val method = cap.activeAuthorizedMethod
            if (cap.canExecuteAuthorizedReset && method != null) {
                ConfirmActionActivity.launchForFactoryReset(this, method, "Local TV Remote")
            } else {
                Toast.makeText(this, ResetCapabilityReport.UNSUPPORTED_HEADLINE, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderPairingAndAuditState() {
        val now = System.currentTimeMillis()
        val codeState = TvBridgeRuntime.sessionManager.getPairingCodeState()
        val activeSession = TvBridgeRuntime.sessionManager.getActiveSession()

        if (codeState.isExpired) {
            tvPairingCode.text = "EXPIRED"
            tvPairingCountdown.text = "Code expired — select 'New Code' to pair a phone"
            tvPairingCountdown.setTextColor(resources.getColor(R.color.tv_status_warn, theme))
        } else {
            tvPairingCode.text = ByteFormatters.formatPairingCodeDisplay(codeState.code)
            val countdown = ByteFormatters.formatCountdownSeconds(codeState.remainingMs(now))
            val attemptsText = if (codeState.failedAttempts > 0) {
                " • Failed attempts: ${codeState.failedAttempts}/3"
            } else {
                ""
            }
            tvPairingCountdown.text = "Expires in $countdown$attemptsText"
            tvPairingCountdown.setTextColor(resources.getColor(R.color.tv_text_secondary, theme))
        }

        if (activeSession != null) {
            tvConnectionBadge.text = "CONNECTED: ${activeSession.phoneName} (${activeSession.phoneIp})"
            tvConnectionBadge.setTextColor(resources.getColor(R.color.tv_status_ok, theme))
            btnDisconnect.visibility = View.VISIBLE
        } else if (TvBridgeRuntime.serverErrorText != null) {
            tvConnectionBadge.text = "NETWORK OFFLINE"
            tvConnectionBadge.setTextColor(resources.getColor(R.color.tv_status_error, theme))
            btnDisconnect.visibility = View.GONE
        } else {
            tvConnectionBadge.text = "WAITING FOR PHONE PAIRING"
            tvConnectionBadge.setTextColor(resources.getColor(R.color.tv_text_accent, theme))
            btnDisconnect.visibility = View.GONE
        }

        val lanIp = LanSecurityValidator.findPrimaryLanIpv4Address()?.hostAddress ?: "No LAN IP"
        val port = TvBridgeRuntime.getListeningPort()
        val endpoint = if (port > 0) "$lanIp:$port (TLS 1.3/1.2)" else TvBridgeRuntime.serverErrorText ?: "Starting..."
        tvEndpointInfo.text = buildString {
            append("Endpoint: ").append(endpoint).append('\n')
            append("Discovery: ").append(TvBridgeRuntime.nsdStatusText).append('\n')
            append("TLS Pin: ").append(TvBridgeRuntime.getTlsShortFingerprint())
        }

        val events = TvBridgeRuntime.sessionManager.getRecentAuditEvents()
        tvAuditFeed.text = if (events.isEmpty()) {
            "No security events logged yet."
        } else {
            events.takeLast(5).joinToString("\n")
        }
    }

    private fun refreshSystemTelemetryAsync() {
        Thread({
            val appCtx = applicationContext
            val dev = TvSystemInspector.collectDeviceInfo(appCtx)
            val storage = TvSystemInspector.collectStorageSnapshot(appCtx)
            val mem = TvSystemInspector.collectMemorySnapshot(appCtx)
            val resetCap = ResetCapabilityInspector.inspect(appCtx)

            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                cachedResetCapability = resetCap

                val targetBadge = if (dev.isDexanDx32s1) " [Dexan DX32S1 Target Profile]" else ""
                tvDeviceSubtitle.text = "${dev.brand} ${dev.model} • Android ${dev.androidRelease} (API ${dev.sdkInt})$targetBadge"

                tvHardwareSpecs.text = buildString {
                    append("Model: ${dev.brand} ${dev.model} (${dev.manufacturer})\n")
                    append("Android: ${dev.androidRelease} (SDK ${dev.sdkInt}) • Patch: ${dev.securityPatch.ifBlank { "N/A" }}\n")
                    append("Firmware: ${dev.firmwareDisplay}\n")
                    append("CPU / ABI: ${dev.primaryAbi} (${dev.supportedAbis.joinToString(", ")}) • Low-RAM: ${if (dev.isLowRamDevice) "Yes" else "No"}")
                }

                val lowStoreWarn = if (storage.isLowStorage) " [LOW SPACE]" else ""
                tvStorageSummary.text = "Internal Storage: ${ByteFormatters.formatBytes(storage.usedBytes)} / ${ByteFormatters.formatBytes(storage.totalBytes)} (${ByteFormatters.formatBytes(storage.availableBytes)} free)$lowStoreWarn"
                pbStorage.progress = storage.usedPercent

                val lowRamWarn = if (mem.isSystemLowMemory) " [LOW RAM PRESSURE]" else ""
                tvRamSummary.text = "System RAM: ${ByteFormatters.formatBytes(mem.availableBytes)} free of ${ByteFormatters.formatBytes(mem.totalBytes)} (${mem.usedPercent}% used)$lowRamWarn"
                pbRam.progress = mem.usedPercent

                tvResetHeadline.text = resetCap.headlineStatus
                if (resetCap.canExecuteAuthorizedReset) {
                    tvResetHeadline.setTextColor(resources.getColor(R.color.tv_status_ok, theme))
                    btnAuthorizedReset.visibility = View.VISIBLE
                } else {
                    tvResetHeadline.setTextColor(resources.getColor(R.color.tv_status_warn, theme))
                    btnAuthorizedReset.visibility = View.GONE
                }
                tvResetPermissionDetail.text = resetCap.missingPermissionSummary
            }
        }, "tvbridge-telemetry").apply {
            isDaemon = true
            start()
        }
    }

    private fun showInstalledAppsDialog() {
        Toast.makeText(this, "Scanning installed packages...", Toast.LENGTH_SHORT).show()
        Thread({
            val report = TvSystemInspector.collectInstalledApps(applicationContext, includeSystem = true)
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (report.apps.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("Installed Applications (0)")
                        .setMessage(report.limitationNote ?: "No packages visible under current Android permissions.")
                        .setPositiveButton("Close", null)
                        .show()
                    return@post
                }

                val labels = report.apps.map { app ->
                    val kind = if (app.isSystemApp) "SYS" else "USER"
                    val size = ByteFormatters.formatBytes(app.apkSizeBytes)
                    "[$kind] ${app.label} (${app.versionName}) — $size\n${app.packageName}"
                }.toTypedArray()

                AlertDialog.Builder(this)
                    .setTitle("Installed Apps (${report.userAppCount} User, ${report.systemAppCount} System)")
                    .setItems(labels) { _, which ->
                        val chosen = report.apps.getOrNull(which) ?: return@setItems
                        showSingleAppActionsDialog(chosen)
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }, "tvbridge-apps").start()
    }

    private fun showSingleAppActionsDialog(app: InstalledAppEntry) {
        val options = ArrayList<Pair<String, String>>(3)
        options.add("Open App Info (Clear Cache / Force Stop)" to "OPEN_APP_INFO")
        if (app.isLaunchable) {
            options.add("Launch Application" to "LAUNCH_APP")
        }
        if (app.canRequestUninstall) {
            options.add("Uninstall Application" to "REQUEST_UNINSTALL")
        }

        val titles = options.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${app.label} (${app.packageName})")
            .setItems(titles) { _, idx ->
                val action = options[idx].second
                val res = TvActionExecutor.executeAppShortcut(this, app.packageName, action)
                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showDiagnosticsDialog() {
        Thread({
            val lanIp = LanSecurityValidator.findPrimaryLanIpv4Address()?.hostAddress ?: "Offline"
            val diag = TvSystemInspector.collectDiagnosticReport(
                context = applicationContext,
                localIp = lanIp,
                listeningPort = TvBridgeRuntime.getListeningPort(),
                tlsCertShortFp = TvBridgeRuntime.getTlsShortFingerprint(),
                recentAuditEvents = TvBridgeRuntime.sessionManager.getRecentAuditEvents()
            )
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                val msg = buildString {
                    append("=== HARDWARE & FIRMWARE ===\n")
                    append("Brand / Model: ${diag.device.brand} ${diag.device.model}\n")
                    append("Android: ${diag.device.androidRelease} (SDK ${diag.device.sdkInt})\n")
                    append("Firmware: ${diag.device.firmwareDisplay}\n")
                    append("Build ID: ${diag.device.buildId}\n")
                    append("ABIs: ${diag.device.supportedAbis.joinToString(", ")}\n")
                    append("Board / SoC: ${diag.device.boardPlatform} (${diag.device.hardware})\n")
                    append("Kernel: ${diag.kernelVersion}\n")
                    append("SELinux: ${diag.selinuxMode}\n")
                    append("Uptime: ${ByteFormatters.formatDurationMillis(diag.uptimeMillis)}\n\n")

                    append("=== NETWORK & SECURITY ===\n")
                    append("Local Endpoint: ${diag.localIpAddress}:${diag.listeningPort}\n")
                    append("TLS Certificate Pin: ${diag.tlsCertFingerprintShort}\n")
                    if (diag.wifiRssiDbm != null) {
                        append("Wi-Fi Signal: ${diag.wifiRssiDbm} dBm @ ${diag.wifiLinkSpeedMbps ?: 0} Mbps\n")
                    }
                    append("App Heap: ${ByteFormatters.formatBytes(diag.memory.appHeapUsedBytes)} / ${ByteFormatters.formatBytes(diag.memory.appHeapMaxBytes)}\n")
                    append("Bridge Own Cache: ${ByteFormatters.formatBytes(diag.storage.ownCacheBytes)}\n\n")

                    append("=== FACTORY RESET CAPABILITY MATRIX ===\n")
                    append("Overall: ${diag.resetCapability.headlineStatus}\n")
                    for (m in diag.resetCapability.methods) {
                        val badge = if (m.authorized) "[AUTHORIZED]" else "[UNAVAILABLE]"
                        append("• $badge ${m.title}\n  ${m.detailMessage}\n")
                    }
                    append("\n=== SYSTEM ADVISORIES ===\n")
                    for (note in diag.advisories) {
                        append("• $note\n")
                    }
                }

                AlertDialog.Builder(this)
                    .setTitle("TV Diagnostic & Security Report")
                    .setMessage(msg)
                    .setPositiveButton("Close", null)
                    .show()
            }
        }, "tvbridge-diag").start()
    }
}
