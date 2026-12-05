package com.tvresetbridge.tv.bridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.tvresetbridge.core.crypto.SelfSignedTlsProvider
import com.tvresetbridge.core.crypto.TlsIdentity
import com.tvresetbridge.core.model.ActionExecutionResult
import com.tvresetbridge.core.model.AppListReport
import com.tvresetbridge.core.model.DiagnosticReport
import com.tvresetbridge.core.model.MemorySnapshot
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.model.ResetCapabilityReport
import com.tvresetbridge.core.model.ResetMethodType
import com.tvresetbridge.core.model.StorageSnapshot
import com.tvresetbridge.core.model.TvDeviceInfo
import com.tvresetbridge.core.net.BridgeHttpServer
import com.tvresetbridge.core.net.BridgeServerCallbacks
import com.tvresetbridge.core.security.LanSecurityValidator
import com.tvresetbridge.core.security.PairingSessionManager
import com.tvresetbridge.tv.net.TvNsdPublisher
import com.tvresetbridge.tv.system.ResetCapabilityInspector
import com.tvresetbridge.tv.system.TvActionExecutor
import com.tvresetbridge.tv.system.TvSystemInspector

object TvBridgeRuntime {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()

    private var tlsIdentity: TlsIdentity? = null
    private var server: BridgeHttpServer? = null
    private var nsdPublisher: TvNsdPublisher? = null

    @Volatile
    var nsdStatusText: String = "Initializing NSD..."
        private set

    @Volatile
    var serverErrorText: String? = null
        private set

    val sessionManager = PairingSessionManager(
        onStateChanged = { notifyListeners() }
    )

    fun addListener(listener: () -> Unit) {
        synchronized(lock) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(lock) {
            listeners.remove(listener)
        }
    }

    fun ensureStarted(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            if (server?.isRunning == true) return
            serverErrorText = null
        }

        Thread({
            try {
                val lanIp = LanSecurityValidator.findPrimaryLanIpv4Address()
                if (lanIp == null) {
                    serverErrorText = "No active Wi-Fi/Ethernet LAN IP detected. Connect TV to local Wi-Fi."
                    notifyListeners()
                    return@Thread
                }

                val identity = synchronized(lock) {
                    tlsIdentity ?: SelfSignedTlsProvider.generateIdentity("TVResetBridge-${android.os.Build.MODEL}").also {
                        tlsIdentity = it
                    }
                }

                val callbacks = createCallbacks(appCtx)
                val srv = BridgeHttpServer(
                    tlsIdentity = identity,
                    sessionManager = sessionManager,
                    callbacks = callbacks,
                    bindAddress = null, // Binds all local interfaces while LanSecurityValidator filters peers
                    preferredPort = ProtocolConstants.DEFAULT_PORT,
                    allowLoopbackPeers = true
                )
                val actualPort = srv.start()

                val publisher = TvNsdPublisher(appCtx) { status ->
                    nsdStatusText = status
                    notifyListeners()
                }
                publisher.start(actualPort, android.os.Build.MODEL.orEmpty())

                synchronized(lock) {
                    server = srv
                    nsdPublisher = publisher
                }
                sessionManager.recordAuditEvent("TLS server listening on ${lanIp.hostAddress}:$actualPort")
                notifyListeners()
            } catch (e: Throwable) {
                serverErrorText = "Server start failed: ${e.message ?: e.javaClass.simpleName}"
                notifyListeners()
            }
        }, "tvbridge-bootstrap").apply {
            isDaemon = true
            start()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            nsdPublisher?.stop()
            nsdPublisher = null
            server?.stop()
            server = null
        }
    }

    fun getListeningPort(): Int = synchronized(lock) { server?.boundPort ?: -1 }

    fun getTlsShortFingerprint(): String = synchronized(lock) {
        tlsIdentity?.shortFingerprint ?: "Generating..."
    }

    private fun createCallbacks(appCtx: Context): BridgeServerCallbacks {
        return object : BridgeServerCallbacks {
            override fun getDeviceInfo(): TvDeviceInfo =
                TvSystemInspector.collectDeviceInfo(appCtx)

            override fun getStorageSnapshot(): StorageSnapshot =
                TvSystemInspector.collectStorageSnapshot(appCtx)

            override fun getMemorySnapshot(): MemorySnapshot =
                TvSystemInspector.collectMemorySnapshot(appCtx)

            override fun getInstalledApps(includeSystem: Boolean): AppListReport =
                TvSystemInspector.collectInstalledApps(appCtx, includeSystem)

            override fun getResetCapability(): ResetCapabilityReport =
                ResetCapabilityInspector.inspect(appCtx)

            override fun getDiagnosticReport(
                localIp: String,
                port: Int,
                certShortFp: String
            ): DiagnosticReport = TvSystemInspector.collectDiagnosticReport(
                context = appCtx,
                localIp = localIp,
                listeningPort = port,
                tlsCertShortFp = certShortFp,
                recentAuditEvents = sessionManager.getRecentAuditEvents()
            )

            override fun executeCleanBridgeCache(): ActionExecutionResult =
                TvActionExecutor.cleanBridgeCache(appCtx)

            override fun executeSystemCacheCleaner(): ActionExecutionResult =
                TvActionExecutor.launchSystemCacheCleaner(appCtx)

            override fun executeReclaimMemory(): ActionExecutionResult =
                TvActionExecutor.reclaimBackgroundMemory(appCtx)

            override fun executeAppShortcut(packageName: String, action: String): ActionExecutionResult =
                TvActionExecutor.executeAppShortcut(appCtx, packageName, action)

            override fun executeOpenSystemSettings(): ActionExecutionResult =
                TvActionExecutor.openSystemSettings(appCtx)

            override fun requestAuthorizedFactoryReset(
                method: ResetMethodType,
                requestedByPhone: String
            ): ActionExecutionResult =
                TvActionExecutor.requestAuthorizedResetWithTvScreenConfirmation(appCtx, method, requestedByPhone)
        }
    }

    private fun notifyListeners() {
        mainHandler.post {
            val copy = synchronized(lock) { listeners.toList() }
            for (l in copy) {
                l.invoke()
            }
        }
    }
}
