package com.tvresetbridge.phone.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.DiscoveredTvEndpoint
import com.tvresetbridge.core.model.InstalledAppEntry
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.net.BridgeApiException
import com.tvresetbridge.core.net.BridgeHttpClient
import com.tvresetbridge.core.net.TvLiveStatus
import com.tvresetbridge.core.util.ByteFormatters
import com.tvresetbridge.phone.R
import com.tvresetbridge.phone.net.PhoneNsdScanner

class PhoneMainActivity : Activity() {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var nsdScanner: PhoneNsdScanner? = null
    private var activeClient: BridgeHttpClient? = null

    private var includeSystemApps: Boolean = false
    private var cachedAppReport: AppListReport? = null
    private var lastDiagnosticsText: String = ""

    private lateinit var tvConnStatus: TextView
    private lateinit var btnPhoneDisconnect: Button
    private lateinit var tvErrorBanner: TextView

    private lateinit var panelPairing: LinearLayout
    private lateinit var btnScanNsd: Button
    private lateinit var tvDiscoveryHint: TextView
    private lateinit var containerDiscoveredTvs: LinearLayout
    private lateinit var etTvHost: EditText
    private lateinit var etTvPort: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var btnPairNow: Button

    private lateinit var panelDashboard: LinearLayout
    private lateinit var tabOverview: Button
    private lateinit var tabApps: Button
    private lateinit var tabDiagnostics: Button
    private lateinit var tabReset: Button

    private lateinit var sectionOverview: LinearLayout
    private lateinit var sectionApps: LinearLayout
    private lateinit var sectionDiagnostics: LinearLayout
    private lateinit var sectionReset: LinearLayout

    private lateinit var tvPhoneDeviceSummary: TextView
    private lateinit var tvPhoneStorageNumbers: TextView
    private lateinit var pbPhoneStorage: ProgressBar
    private lateinit var btnRemoteCleanBridgeCache: Button
    private lateinit var btnRemoteSystemCacheUi: Button
    private lateinit var tvPhoneRamNumbers: TextView
    private lateinit var pbPhoneRam: ProgressBar
    private lateinit var btnRemoteReclaimRam: Button
    private lateinit var btnRefreshStatus: Button

    private lateinit var etAppSearch: EditText
    private lateinit var btnToggleSystemApps: Button
    private lateinit var tvAppsVisibilityNote: TextView
    private lateinit var containerTvApps: LinearLayout

    private lateinit var btnRunDiagnostics: Button
    private lateinit var btnCopyDiagnostics: Button
    private lateinit var tvDiagnosticsOutput: TextView

    private lateinit var tvPhoneResetHeadline: TextView
    private lateinit var tvPhoneResetExplanation: TextView
    private lateinit var tvPhoneResetMethods: TextView
    private lateinit var btnOpenTvSettingsFallback: Button
    private lateinit var btnMasterReset: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_phone_main)
        bindViews()
        wireEvents()

        nsdScanner = PhoneNsdScanner(applicationContext) { endpoints, statusMsg ->
            if (!isFinishing && !isDestroyed) {
                tvDiscoveryHint.text = statusMsg
                renderDiscoveredEndpoints(endpoints)
            }
        }
        nsdScanner?.startScan()
    }

    override fun onResume() {
        super.onResume()
        val client = activeClient
        if (client != null && client.isPaired) {
            refreshLiveStatusAsync(silent = true)
        }
    }

    override fun onDestroy() {
        nsdScanner?.stopScan()
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun bindViews() {
        tvConnStatus = findViewById(R.id.tvConnStatus)
        btnPhoneDisconnect = findViewById(R.id.btnPhoneDisconnect)
        tvErrorBanner = findViewById(R.id.tvErrorBanner)

        panelPairing = findViewById(R.id.panelPairing)
        btnScanNsd = findViewById(R.id.btnScanNsd)
        tvDiscoveryHint = findViewById(R.id.tvDiscoveryHint)
        containerDiscoveredTvs = findViewById(R.id.containerDiscoveredTvs)
        etTvHost = findViewById(R.id.etTvHost)
        etTvPort = findViewById(R.id.etTvPort)
        etPairingCode = findViewById(R.id.etPairingCode)
        btnPairNow = findViewById(R.id.btnPairNow)

        panelDashboard = findViewById(R.id.panelDashboard)
        tabOverview = findViewById(R.id.tabOverview)
        tabApps = findViewById(R.id.tabApps)
        tabDiagnostics = findViewById(R.id.tabDiagnostics)
        tabReset = findViewById(R.id.tabReset)

        sectionOverview = findViewById(R.id.sectionOverview)
        sectionApps = findViewById(R.id.sectionApps)
        sectionDiagnostics = findViewById(R.id.sectionDiagnostics)
        sectionReset = findViewById(R.id.sectionReset)

        tvPhoneDeviceSummary = findViewById(R.id.tvPhoneDeviceSummary)
        tvPhoneStorageNumbers = findViewById(R.id.tvPhoneStorageNumbers)
        pbPhoneStorage = findViewById(R.id.pbPhoneStorage)
        btnRemoteCleanBridgeCache = findViewById(R.id.btnRemoteCleanBridgeCache)
        btnRemoteSystemCacheUi = findViewById(R.id.btnRemoteSystemCacheUi)
        tvPhoneRamNumbers = findViewById(R.id.tvPhoneRamNumbers)
        pbPhoneRam = findViewById(R.id.pbPhoneRam)
        btnRemoteReclaimRam = findViewById(R.id.btnRemoteReclaimRam)
        btnRefreshStatus = findViewById(R.id.btnRefreshStatus)

        etAppSearch = findViewById(R.id.etAppSearch)
        btnToggleSystemApps = findViewById(R.id.btnToggleSystemApps)
        tvAppsVisibilityNote = findViewById(R.id.tvAppsVisibilityNote)
        containerTvApps = findViewById(R.id.containerTvApps)

        btnRunDiagnostics = findViewById(R.id.btnRunDiagnostics)
        btnCopyDiagnostics = findViewById(R.id.btnCopyDiagnostics)
        tvDiagnosticsOutput = findViewById(R.id.tvDiagnosticsOutput)

        tvPhoneResetHeadline = findViewById(R.id.tvPhoneResetHeadline)
        tvPhoneResetExplanation = findViewById(R.id.tvPhoneResetExplanation)
        tvPhoneResetMethods = findViewById(R.id.tvPhoneResetMethods)
        btnOpenTvSettingsFallback = findViewById(R.id.btnOpenTvSettingsFallback)
        btnMasterReset = findViewById(R.id.btnMasterReset)
    }

    private fun wireEvents() {
        btnScanNsd.setOnClickListener {
            clearErrorBanner()
            nsdScanner?.startScan()
        }

        btnPairNow.setOnClickListener {
            performSecurePairing()
        }

        btnPhoneDisconnect.setOnClickListener {
            val client = activeClient
            activeClient = null
            Thread({
                client?.disconnect()
            }, "phone-disconnect").start()
            transitionToDisconnected("Disconnected from TV.")
        }

        tabOverview.setOnClickListener { selectTab(0) }
        tabApps.setOnClickListener {
            selectTab(1)
            if (cachedAppReport == null) loadRemoteAppsAsync()
        }
        tabDiagnostics.setOnClickListener {
            selectTab(2)
            if (lastDiagnosticsText.isEmpty()) runFullDiagnosticsAsync()
        }
        tabReset.setOnClickListener {
            selectTab(3)
            refreshResetCapabilityAsync()
        }

        btnRefreshStatus.setOnClickListener { refreshLiveStatusAsync(silent = false) }

        btnRemoteCleanBridgeCache.setOnClickListener {
            runRemoteActionAsync("Cleaning Bridge cache...") { it.cleanBridgeCache() }
        }

        btnRemoteSystemCacheUi.setOnClickListener {
            runRemoteActionAsync("Opening OS Cache Cleaner on TV...") { it.triggerSystemCacheCleaner() }
        }

        btnRemoteReclaimRam.setOnClickListener {
            runRemoteActionAsync("Reclaiming background RAM on TV...") { it.reclaimTvMemory() }
        }

        btnToggleSystemApps.setOnClickListener {
            includeSystemApps = !includeSystemApps
            btnToggleSystemApps.text = if (includeSystemApps) "User Only" else "Incl. System"
            loadRemoteAppsAsync()
        }

        etAppSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                cachedAppReport?.let { renderAppEntries(it) }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnRunDiagnostics.setOnClickListener { runFullDiagnosticsAsync() }

        btnCopyDiagnostics.setOnClickListener {
            if (lastDiagnosticsText.isBlank()) {
                Toast.makeText(this, "Run diagnostics first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("TV Reset Bridge Diagnostics", lastDiagnosticsText))
            Toast.makeText(this, "Diagnostic report copied to clipboard.", Toast.LENGTH_SHORT).show()
        }

        btnOpenTvSettingsFallback.setOnClickListener {
            runRemoteActionAsync("Opening System Settings on TV...") { it.openTvSystemSettings() }
        }

        btnMasterReset.setOnClickListener {
            initiateAuthorizedMasterResetFlow()
        }
    }

    private fun renderDiscoveredEndpoints(endpoints: List<DiscoveredTvEndpoint>) {
        containerDiscoveredTvs.removeAllViews()
        for (ep in endpoints) {
            val btn = Button(this).apply {
                isAllCaps = false
                setBackgroundResource(R.drawable.bg_phone_secondary_btn)
                setTextColor(resources.getColor(R.color.ph_text_primary, theme))
                val modelTag = if (ep.modelHint.isNotBlank()) " [${ep.modelHint}]" else ""
                text = "${ep.serviceName}$modelTag\n${ep.host}:${ep.port} (Tap to select)"
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = dp(6)
                layoutParams = lp
                setOnClickListener {
                    etTvHost.setText(ep.host)
                    etTvPort.setText(ep.port.toString())
                    etPairingCode.requestFocus()
                    Toast.makeText(
                        this@PhoneMainActivity,
                        "Selected ${ep.host}:${ep.port}. Enter 6-digit TV code.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            containerDiscoveredTvs.addView(btn)
        }
    }

    private fun performSecurePairing() {
        clearErrorBanner()
        val host = etTvHost.text?.toString()?.trim().orEmpty()
        val port = etTvPort.text?.toString()?.trim()?.toIntOrNull() ?: ProtocolConstants.DEFAULT_PORT
        val code = etPairingCode.text?.toString()?.trim().orEmpty()

        if (host.isEmpty()) {
            showErrorBanner("Enter the TV's local Wi-Fi IP address or tap a discovered TV above.")
            return
        }
        if (code.filter { it.isDigit() }.length != 6) {
            showErrorBanner("Enter the exact 6-digit pairing code shown on your TV screen.")
            return
        }

        btnPairNow.isEnabled = false
        btnPairNow.text = "Performing TLS + PBKDF2 Handshake..."
        tvConnStatus.text = "● Connecting to $host:$port..."
        tvConnStatus.setTextColor(resources.getColor(R.color.ph_accent, theme))

        val phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        Thread({
            try {
                val client = BridgeHttpClient(host = host, port = port, allowLoopback = true)
                client.pair(pairingCode = code, phoneDisplayName = phoneModel)
                val liveStatus = client.fetchLiveStatus()

                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnPairNow.isEnabled = true
                    btnPairNow.text = "Pair & Connect over Encrypted TLS"
                    etPairingCode.setText("")
                    nsdScanner?.stopScan()
                    activeClient = client
                    cachedAppReport = null
                    lastDiagnosticsText = ""

                    panelPairing.visibility = View.GONE
                    panelDashboard.visibility = View.VISIBLE
                    btnPhoneDisconnect.visibility = View.VISIBLE
                    selectTab(0)
                    renderLiveStatus(liveStatus, host, port)
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnPairNow.isEnabled = true
                    btnPairNow.text = "Pair & Connect over Encrypted TLS"
                    tvConnStatus.text = "● Pairing failed"
                    tvConnStatus.setTextColor(resources.getColor(R.color.ph_danger, theme))
                    showErrorBanner(e.message)
                }
            } catch (e: Throwable) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnPairNow.isEnabled = true
                    btnPairNow.text = "Pair & Connect over Encrypted TLS"
                    tvConnStatus.text = "● Connection error"
                    tvConnStatus.setTextColor(resources.getColor(R.color.ph_danger, theme))
                    showErrorBanner("Unexpected pairing error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }, "phone-pair").start()
    }

    private fun refreshLiveStatusAsync(silent: Boolean) {
        val client = activeClient ?: return
        Thread({
            try {
                val status = client.fetchLiveStatus()
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    clearErrorBanner()
                    renderLiveStatus(status, client.host, client.port)
                    if (!silent) {
                        Toast.makeText(this, "TV telemetry updated (${status.roundTripMs} ms)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-status").start()
    }

    private fun renderLiveStatus(status: TvLiveStatus, host: String, port: Int) {
        val dev = status.device
        val store = status.storage
        val mem = status.memory

        tvConnStatus.text = "● Connected to ${dev.brand} ${dev.model} ($host:$port • TLS ${status.roundTripMs} ms)"
        tvConnStatus.setTextColor(resources.getColor(R.color.ph_ok, theme))

        val targetNote = if (dev.isDexanDx32s1) "\nTarget Profile: Dexan DX32S1 Verified" else ""
        tvPhoneDeviceSummary.text = buildString {
            append("Model: ${dev.brand} ${dev.model} (${dev.manufacturer})")
            append(targetNote)
            append("\nAndroid: ${dev.androidRelease} (API ${dev.sdkInt})")
            append("\nFirmware: ${dev.firmwareDisplay}")
            append("\nArchitecture: ${dev.primaryAbi} (${dev.supportedAbis.joinToString(", ")})")
            append("\nLow-RAM Optimization: ${if (dev.isLowRamDevice) "Active" else "Standard"}")
        }

        val lowStoreBadge = if (store.isLowStorage) " • LOW STORAGE" else ""
        tvPhoneStorageNumbers.text = "${ByteFormatters.formatBytes(store.usedBytes)} used of ${ByteFormatters.formatBytes(store.totalBytes)} (${ByteFormatters.formatBytes(store.availableBytes)} free • ${store.usedPercent}%)$lowStoreBadge"
        pbPhoneStorage.progress = store.usedPercent

        val lowRamBadge = if (mem.isSystemLowMemory) " • MEMORY PRESSURE" else ""
        tvPhoneRamNumbers.text = "${ByteFormatters.formatBytes(mem.availableBytes)} free of ${ByteFormatters.formatBytes(mem.totalBytes)} (${mem.usedPercent}% used)$lowRamBadge"
        pbPhoneRam.progress = mem.usedPercent

        renderResetCapability(status.resetCapability)
    }

    private fun loadRemoteAppsAsync() {
        val client = activeClient ?: return
        tvAppsVisibilityNote.text = "Loading installed applications from TV..."
        Thread({
            try {
                val report = client.fetchInstalledApps(includeSystem = includeSystemApps)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    cachedAppReport = report
                    renderAppEntries(report)
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-apps").start()
    }

    private fun renderAppEntries(report: AppListReport) {
        val query = etAppSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (query.isEmpty()) {
            report.apps
        } else {
            report.apps.filter {
                it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query)
            }
        }

        val baseSummary = "Showing ${filtered.size} package(s) (${report.userAppCount} user, ${report.systemAppCount} system on TV)."
        tvAppsVisibilityNote.text = if (!report.limitationNote.isNullOrBlank()) {
            "$baseSummary\n${report.limitationNote}"
        } else {
            baseSummary
        }

        containerTvApps.removeAllViews()
        for (app in filtered) {
            val row = Button(this).apply {
                isAllCaps = false
                setBackgroundResource(R.drawable.bg_phone_secondary_btn)
                setTextColor(resources.getColor(R.color.ph_text_primary, theme))
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                val badge = if (app.isSystemApp) "SYSTEM" else "USER"
                val cacheStr = app.cacheSizeBytes?.let { " • Cache: ${ByteFormatters.formatBytes(it)}" }.orEmpty()
                text = "${app.label} [$badge]\n${app.packageName} • v${app.versionName} • APK: ${ByteFormatters.formatBytes(app.apkSizeBytes)}$cacheStr"
                textSize = 12f
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = dp(8)
                layoutParams = lp
                setOnClickListener { showAppShortcutDialog(app) }
            }
            containerTvApps.addView(row)
        }
    }

    private fun showAppShortcutDialog(app: InstalledAppEntry) {
        val actions = ArrayList<Pair<String, String>>(3)
        actions.add("Open App Info on TV (Clear Cache / Force Stop)" to "OPEN_APP_INFO")
        if (app.isLaunchable) {
            actions.add("Launch App on TV" to "LAUNCH_APP")
        }
        if (app.canRequestUninstall) {
            actions.add("Prompt Uninstall on TV" to "REQUEST_UNINSTALL")
        }

        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                val code = actions[which].second
                runRemoteActionAsync("Sending shortcut to TV...") {
                    it.executeAppShortcut(app.packageName, code)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runFullDiagnosticsAsync() {
        val client = activeClient ?: return
        tvDiagnosticsOutput.text = "Collecting live diagnostic report over TLS..."
        Thread({
            try {
                val pingStart = System.nanoTime()
                client.ping()
                val pingMs = ((System.nanoTime() - pingStart) / 1_000_000L).coerceAtLeast(1L)
                val diag = client.fetchDiagnostics()
                val formatted = formatDiagnosticReport(diag, pingMs)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    lastDiagnosticsText = formatted
                    tvDiagnosticsOutput.text = formatted
                    renderResetCapability(diag.resetCapability)
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-diag").start()
    }

    private fun formatDiagnosticReport(d: DiagnosticReport, pingMs: Long): String = buildString {
        append("=== TV HARDWARE & OS ===\n")
        append("Brand / Model : ${d.device.brand} ${d.device.model}\n")
        append("Target Match  : ${if (d.device.isDexanDx32s1) "Dexan DX32S1" else "Generic Android TV"}\n")
        append("Android       : ${d.device.androidRelease} (SDK ${d.device.sdkInt})\n")
        append("Security Patch: ${d.device.securityPatch.ifBlank { "N/A" }}\n")
        append("Firmware      : ${d.device.firmwareDisplay}\n")
        append("Build ID      : ${d.device.buildId}\n")
        append("Primary ABI   : ${d.device.primaryAbi} (${d.device.supportedAbis.joinToString()})\n")
        append("Board / SoC   : ${d.device.boardPlatform} (${d.device.hardware})\n")
        append("Kernel        : ${d.kernelVersion}\n")
        append("SELinux       : ${d.selinuxMode}\n")
        append("Uptime        : ${ByteFormatters.formatDurationMillis(d.uptimeMillis)}\n\n")

        append("=== NETWORK & TLS SECURITY ===\n")
        append("TV Endpoint   : ${d.localIpAddress}:${d.listeningPort}\n")
        append("TLS RTT Ping  : $pingMs ms\n")
        append("TLS Cert Pin  : ${d.tlsCertFingerprintShort}\n")
        if (d.wifiRssiDbm != null) {
            append("TV Wi-Fi      : ${d.wifiRssiDbm} dBm (${d.wifiLinkSpeedMbps ?: 0} Mbps)\n")
        }
        append("Pkg Visibility: ${d.packageVisibilityMode}\n")
        append("Usage Access  : ${if (d.usageAccessGranted) "Granted" else "Not Granted"}\n")
        append("Device Owner  : ${if (d.deviceOwnerActive) "Yes" else "No"}\n\n")

        append("=== STORAGE & MEMORY ===\n")
        append("Data Storage  : ${ByteFormatters.formatBytes(d.storage.usedBytes)} / ${ByteFormatters.formatBytes(d.storage.totalBytes)} (${ByteFormatters.formatBytes(d.storage.availableBytes)} free)\n")
        append("Bridge Cache  : ${ByteFormatters.formatBytes(d.storage.ownCacheBytes)}\n")
        append("System RAM    : ${ByteFormatters.formatBytes(d.memory.availableBytes)} free / ${ByteFormatters.formatBytes(d.memory.totalBytes)}\n")
        append("TV JVM Heap   : ${ByteFormatters.formatBytes(d.memory.appHeapUsedBytes)} / ${ByteFormatters.formatBytes(d.memory.appHeapMaxBytes)}\n\n")

        append("=== ADVISORIES ===\n")
        for (adv in d.advisories) {
            append("• $adv\n")
        }
        append("\n=== TV SECURITY AUDIT LOG ===\n")
        for (ev in d.recentAuditEvents.takeLast(10)) {
            append("$ev\n")
        }
    }

    private fun refreshResetCapabilityAsync() {
        val client = activeClient ?: return
        Thread({
            try {
                val cap = client.fetchResetCapability()
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    renderResetCapability(cap)
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-reset-cap").start()
    }

    private fun renderResetCapability(cap: ResetCapabilityReport) {
        tvPhoneResetHeadline.text = cap.headlineStatus
        tvPhoneResetExplanation.text = cap.missingPermissionSummary

        if (cap.canExecuteAuthorizedReset) {
            tvPhoneResetHeadline.setTextColor(resources.getColor(R.color.ph_ok, theme))
            btnMasterReset.visibility = View.VISIBLE
        } else {
            tvPhoneResetHeadline.setTextColor(resources.getColor(R.color.ph_warn, theme))
            // REQUIREMENT 5.10: Master reset button MUST NOT be exposed if unsupported
            btnMasterReset.visibility = View.GONE
        }

        btnOpenTvSettingsFallback.visibility = if (cap.canOpenSystemSettingsFallback) View.VISIBLE else View.GONE

        tvPhoneResetMethods.text = buildString {
            for (m in cap.methods) {
                val statusTag = if (m.authorized) "[AUTHORIZED]" else "[NOT SUPPORTED]"
                append("$statusTag ${m.title}\n")
                append("  Required: ${m.requiredPermission}\n")
                append("  Status: ${m.detailMessage}\n\n")
            }
        }.trim()
    }

    private fun initiateAuthorizedMasterResetFlow() {
        val client = activeClient ?: return
        Toast.makeText(this, "Verifying authorized reset privilege on TV...", Toast.LENGTH_SHORT).show()
        Thread({
            try {
                val prep = client.prepareAuthorizedReset()
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    if (!prep.supported || prep.confirmationToken.isNullOrBlank()) {
                        btnMasterReset.visibility = View.GONE
                        showErrorBanner(prep.message)
                        return@post
                    }
                    showMasterResetConfirmDialog(prep.confirmationToken!!, prep.method?.name ?: "AUTHORIZED")
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-reset-prep").start()
    }

    private fun showMasterResetConfirmDialog(token: String, methodName: String) {
        val input = EditText(this).apply {
            hint = "Type RESET in uppercase"
            setSingleLine(true)
            val pad = dp(14)
            setPadding(pad, pad, pad, pad)
        }

        AlertDialog.Builder(this)
            .setTitle("Confirm Authorized Master Reset")
            .setMessage(
                "Authorized TV API: $methodName\n\n" +
                    "This permanently erases all data and apps on the TV. " +
                    "Type RESET below to send the request. You will ALSO need to approve " +
                    "the final confirmation screen on the TV within 30 seconds."
            )
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send Reset Request") { _, _ ->
                val phrase = input.text?.toString()?.trim().orEmpty()
                if (phrase != "RESET") {
                    showErrorBanner("Master reset cancelled: you must type RESET in uppercase.")
                    return@setPositiveButton
                }
                executeAuthorizedResetAsync(token, phrase)
            }
            .show()
    }

    private fun executeAuthorizedResetAsync(token: String, phrase: String) {
        val client = activeClient ?: return
        Thread({
            try {
                val res = client.executeAuthorizedReset(token, phrase)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    AlertDialog.Builder(this)
                        .setTitle("Reset Confirmation Displayed on TV")
                        .setMessage(res.message)
                        .setPositiveButton("OK", null)
                        .show()
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-reset-exec").start()
    }

    private fun runRemoteActionAsync(
        progressToast: String,
        call: (BridgeHttpClient) -> com.tvresetbridge.core.model.ActionExecutionResult
    ) {
        val client = activeClient ?: return
        Toast.makeText(this, progressToast, Toast.LENGTH_SHORT).show()
        Thread({
            try {
                val res = call(client)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    clearErrorBanner()
                    Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                    refreshLiveStatusAsync(silent = true)
                }
            } catch (e: BridgeApiException) {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleApiFailure(e)
                }
            }
        }, "phone-action").start()
    }

    private fun handleApiFailure(e: BridgeApiException) {
        if (!activeClient?.sessionId.isNullOrBlank() && e.isNetworkError) {
            tvConnStatus.text = "● Network Interrupted — Check TV Wi-Fi"
            tvConnStatus.setTextColor(resources.getColor(R.color.ph_warn, theme))
            showErrorBanner(e.message)
        } else if (e.httpStatus == 401 && (activeClient == null || activeClient?.isPaired == false)) {
            transitionToDisconnected("Session ended: ${e.message}")
        } else {
            showErrorBanner(e.message)
        }
    }

    private fun transitionToDisconnected(reason: String) {
        activeClient?.clearLocalSession()
        activeClient = null
        panelDashboard.visibility = View.GONE
        panelPairing.visibility = View.VISIBLE
        btnPhoneDisconnect.visibility = View.GONE
        tvConnStatus.text = "● Disconnected — Discover TV on local Wi-Fi"
        tvConnStatus.setTextColor(resources.getColor(R.color.ph_text_secondary, theme))
        showErrorBanner(reason)
        nsdScanner?.startScan()
    }

    private fun selectTab(index: Int) {
        val tabs = listOf(tabOverview, tabApps, tabDiagnostics, tabReset)
        val sections = listOf(sectionOverview, sectionApps, sectionDiagnostics, sectionReset)
        for (i in tabs.indices) {
            val active = (i == index)
            tabs[i].setBackgroundResource(
                if (active) R.drawable.bg_phone_primary_btn else R.drawable.bg_phone_secondary_btn
            )
            sections[i].visibility = if (active) View.VISIBLE else View.GONE
        }
    }

    private fun showErrorBanner(msg: String) {
        tvErrorBanner.text = msg
        tvErrorBanner.visibility = View.VISIBLE
    }

    private fun clearErrorBanner() {
        tvErrorBanner.text = ""
        tvErrorBanner.visibility = View.GONE
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
