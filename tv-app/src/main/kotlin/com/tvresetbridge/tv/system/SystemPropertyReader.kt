package com.tvresetbridge.tv.system

import java.io.File

/**
 * Low-overhead reader for public/read-only system properties and procfs/sysfs
 * metadata without spawning external shell processes (crucial on 512 MB RAM TVs).
 */
object SystemPropertyReader {

    fun getProp(key: String, defaultValue: String = ""): String {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, defaultValue) as? String)?.trim().orEmpty().ifEmpty { defaultValue }
        } catch (_: Throwable) {
            defaultValue
        }
    }

    fun readKernelVersion(): String {
        val prop = System.getProperty("os.version").orEmpty().trim()
        if (prop.isNotEmpty()) return prop
        return try {
            val procVer = File("/proc/version")
            if (procVer.canRead()) {
                procVer.bufferedReader().use { it.readLine()?.take(96).orEmpty() }
            } else {
                "Unknown"
            }
        } catch (_: Throwable) {
            "Unknown"
        }
    }

    fun readSelinuxStatus(): String {
        return try {
            val enforceFile = File("/sys/fs/selinux/enforce")
            if (!enforceFile.exists()) {
                "Disabled / Unmounted"
            } else if (!enforceFile.canRead()) {
                // On Android 8+ SELinux blocks untrusted_app from reading /sys/fs/selinux/enforce,
                // which itself confirms SELinux mandatory access control is Enforcing.
                "Enforcing (MAC restricted)"
            } else {
                when (enforceFile.readText().trim()) {
                    "1" -> "Enforcing"
                    "0" -> "Permissive"
                    else -> "Unknown"
                }
            }
        } catch (_: SecurityException) {
            "Enforcing (SELinux policy active)"
        } catch (_: Throwable) {
            "Enforcing (assumed)"
        }
    }
}
