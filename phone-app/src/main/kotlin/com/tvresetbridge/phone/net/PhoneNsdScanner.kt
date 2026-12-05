package com.tvresetbridge.phone.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import com.tvresetbridge.core.model.DiscoveredTvEndpoint
import com.tvresetbridge.core.model.ProtocolConstants
import com.tvresetbridge.core.security.LanSecurityValidator
import java.nio.charset.StandardCharsets

/**
 * Discovers TV Reset Bridge companions on local Wi-Fi via Android NSD (_tvresetbridge._tcp.).
 * Queues resolveService() calls sequentially to avoid NsdManager.FAILURE_ALREADY_ACTIVE
 * on Android 7.0 – 11 devices.
 */
class PhoneNsdScanner(
    private val context: Context,
    private val onEndpointsChanged: (List<DiscoveredTvEndpoint>, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val discovered = LinkedHashMap<String, DiscoveredTvEndpoint>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun startScan() {
        stopScan()
        acquireMulticastLock()

        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (manager == null) {
            dispatchUpdate("Android NSD unavailable on this phone; enter TV Local IP manually.")
            return
        }
        nsdManager = manager

        synchronized(lock) {
            discovered.clear()
            resolveQueue.clear()
            resolving = false
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                dispatchUpdate("Scanning local Wi-Fi for TVs...")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_tvresetbridge._tcp")) return
                enqueueResolve(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(lock) {
                    discovered.remove(service.serviceName)
                }
                dispatchUpdate("Updated local Wi-Fi scan results.")
            }

            override fun onDiscoveryStopped(serviceType: String) {
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                dispatchUpdate("Wi-Fi scan error ($errorCode). You can still pair via TV IP:Port.")
                stopScan()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            }
        }

        discoveryListener = listener
        try {
            manager.discoverServices(
                ProtocolConstants.NSD_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (e: Throwable) {
            discoveryListener = null
            dispatchUpdate("Could not start NSD discovery (${e.javaClass.simpleName}). Enter TV IP manually.")
        }
    }

    fun stopScan() {
        val listener = discoveryListener
        val manager = nsdManager
        discoveryListener = null
        if (manager != null && listener != null) {
            try {
                manager.stopServiceDiscovery(listener)
            } catch (_: Throwable) {
            }
        }
        synchronized(lock) {
            resolveQueue.clear()
            resolving = false
        }
        releaseMulticastLock()
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        synchronized(lock) {
            resolveQueue.addLast(serviceInfo)
        }
        drainResolveQueue()
    }

    private fun drainResolveQueue() {
        val manager = nsdManager ?: return
        val next = synchronized(lock) {
            if (resolving || resolveQueue.isEmpty()) return
            resolving = true
            resolveQueue.removeFirst()
        }

        try {
            @Suppress("DEPRECATION")
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(lock) { resolving = false }
                    drainResolveQueue()
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val hostAddr = resolved.host
                    if (hostAddr != null && LanSecurityValidator.isAllowedLocalPeer(hostAddr, allowLoopback = true)) {
                        val ip = hostAddr.hostAddress.orEmpty()
                        val modelAttr = try {
                            resolved.attributes["model"]?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        val endpoint = DiscoveredTvEndpoint(
                            serviceName = resolved.serviceName,
                            host = ip,
                            port = resolved.port,
                            modelHint = modelAttr
                        )
                        synchronized(lock) {
                            discovered[resolved.serviceName] = endpoint
                        }
                        dispatchUpdate("Found ${discovered.size} TV(s) on local Wi-Fi. Tap one to fill IP & port.")
                    }
                    synchronized(lock) { resolving = false }
                    drainResolveQueue()
                }
            })
        } catch (_: Throwable) {
            synchronized(lock) { resolving = false }
            drainResolveQueue()
        }
    }

    private fun dispatchUpdate(statusMsg: String) {
        val snapshot = synchronized(lock) { discovered.values.toList() }
        mainHandler.post {
            onEndpointsChanged(snapshot, statusMsg)
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            multicastLock = wm.createMulticastLock("tvbridge-phone-scan").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            val lock = multicastLock
            multicastLock = null
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Throwable) {
        }
    }
}
