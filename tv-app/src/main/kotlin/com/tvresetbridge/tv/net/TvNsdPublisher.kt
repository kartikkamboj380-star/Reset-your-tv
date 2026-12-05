package com.tvresetbridge.tv.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.tvresetbridge.core.model.ProtocolConstants

/**
 * Publishes TV Reset Bridge over local mDNS/DNS-SD (_tvresetbridge._tcp.) using
 * Android's native NsdManager with zero background daemon overhead.
 */
class TvNsdPublisher(
    private val context: Context,
    private val onStatusUpdate: (String) -> Unit
) {
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    var registeredServiceName: String? = null
        private set

    fun start(port: Int, modelName: String) {
        stop()
        acquireMulticastLock()

        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (manager == null) {
            onStatusUpdate("NSD unavailable (manual IP pairing active)")
            return
        }
        nsdManager = manager

        val cleanModel = modelName.replace(Regex("[^A-Za-z0-9_-]"), "").ifEmpty { "AndroidTV" }
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "${ProtocolConstants.NSD_SERVICE_NAME_PREFIX}-$cleanModel"
            serviceType = ProtocolConstants.NSD_SERVICE_TYPE
            setPort(port)
            try {
                setAttribute("v", ProtocolConstants.PROTOCOL_VERSION.toString())
                setAttribute("model", Build.MODEL.orEmpty().take(24))
                setAttribute("tls", "1")
            } catch (_: Throwable) {
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredServiceName = info.serviceName
                onStatusUpdate("NSD active (${info.serviceName})")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                registeredServiceName = null
                onStatusUpdate("NSD error $errorCode (use IP:Port)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                registeredServiceName = null
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            }
        }

        registrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Throwable) {
            registrationListener = null
            onStatusUpdate("NSD unavailable (${e.javaClass.simpleName})")
        }
    }

    fun stop() {
        val listener = registrationListener
        val manager = nsdManager
        registrationListener = null
        registeredServiceName = null
        if (manager != null && listener != null) {
            try {
                manager.unregisterService(listener)
            } catch (_: Throwable) {
            }
        }
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val lock = wm.createMulticastLock("tvresetbridge-nsd").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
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
