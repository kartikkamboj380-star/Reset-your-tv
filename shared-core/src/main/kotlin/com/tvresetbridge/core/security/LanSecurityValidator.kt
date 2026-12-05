package com.tvresetbridge.core.security

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Enforces local-network-only communication. Prevents TV Reset Bridge from ever
 * binding to or accepting connections from routable public internet addresses.
 */
object LanSecurityValidator {

    fun isAllowedLocalPeer(address: InetAddress?, allowLoopback: Boolean = true): Boolean {
        if (address == null) return false
        if (address.isAnyLocalAddress || address.isMulticastAddress) return false
        if (address.isLoopbackAddress) return allowLoopback

        return when (address) {
            is Inet4Address -> isPrivateOrLinkLocalIpv4(address.address)
            is Inet6Address -> isPrivateOrLinkLocalIpv6(address)
            else -> false
        }
    }

    fun isAllowedTargetHost(host: String, allowLoopback: Boolean = true): Boolean {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return false
        return try {
            val resolved = InetAddress.getAllByName(trimmed)
            resolved.isNotEmpty() && resolved.all { isAllowedLocalPeer(it, allowLoopback) }
        } catch (_: Exception) {
            false
        }
    }

    fun findPrimaryLanIpv4Address(): InetAddress? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackCandidate: InetAddress? = null
            for (nif in Collections.list(interfaces)) {
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                // Skip cellular WAN interfaces (rmnet, ccmni, pdp, wwan)
                if (name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("pdp") ||
                    name.startsWith("wwan") ||
                    name.startsWith("tun") ||
                    name.startsWith("ppp")
                ) {
                    continue
                }
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && isPrivateOrLinkLocalIpv4(addr.address)) {
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                            return addr
                        }
                        if (fallbackCandidate == null) {
                            fallbackCandidate = addr
                        }
                    }
                }
            }
            fallbackCandidate
        } catch (_: Exception) {
            null
        }
    }

    internal fun isPrivateOrLinkLocalIpv4(raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        val b3 = raw[3].toInt() and 0xFF

        // Reject 255.255.255.255 broadcast and 0.0.0.0/8
        if (b0 == 0 || (b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255)) return false
        // 10.0.0.0/8
        if (b0 == 10) return true
        // 172.16.0.0/12
        if (b0 == 172 && b1 in 16..31) return true
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) return true
        // 169.254.0.0/16 (RFC 3927 link-local)
        if (b0 == 169 && b1 == 254) return true
        return false
    }

    private fun isPrivateOrLinkLocalIpv6(addr: Inet6Address): Boolean {
        if (addr.isLinkLocalAddress || addr.isSiteLocalAddress) return true
        val raw = addr.address
        if (raw.size == 16) {
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            val isV4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isPrivateOrLinkLocalIpv4(raw.copyOfRange(12, 16))
            }
            // RFC 4193 Unique Local Address fc00::/7
            val firstByte = raw[0].toInt() and 0xFF
            if ((firstByte and 0xFE) == 0xFC) return true
        }
        return false
    }
}
