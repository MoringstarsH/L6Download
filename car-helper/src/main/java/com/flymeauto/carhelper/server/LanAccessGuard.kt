package com.flymeauto.carhelper.server

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 车机局域网 HTTP API 来源地址访问控制：
 * 车机 wlan0 同时拥有局域网 IPv4（如 10.78.95.x/24）与公网 IPv6，且防火墙对高位端口默认 ACCEPT。
 * 因此必须严格拦截公网来源，仅允许：
 * 1. 私网 IPv4（RFC 1918: 10/8, 172.16/12, 192.168/16 及链路本地 169.254/16）；
 * 2. 链路本地 IPv6（fe80::/10）或 ULA IPv6（fc00::/7）；
 * 3. 与车机本机活跃网口共享相同 /64 前缀的 IPv6（同一热点/局域网）；
 * 4. 可选本机回环地址（127.0.0.1 / ::1）。
 * 所有其他公网 IPv4 / 公网 IPv6（包括 IPv4-mapped IPv6）一律拒绝！
 */
object LanAccessGuard {

    fun isSourceAllowed(
        remoteAddr: InetAddress?,
        localIpv6Prefixes64: Set<String> = detectLocalIpv6Prefixes64(),
        allowLoopback: Boolean = true
    ): Boolean {
        if (remoteAddr == null) return false
        val normalized = unwrapMappedIpv4(remoteAddr)

        if (normalized.isLoopbackAddress) {
            return allowLoopback
        }

        if (normalized is Inet4Address) {
            return isPrivateIpv4(normalized)
        }

        if (normalized is Inet6Address) {
            if (normalized.isLinkLocalAddress) return true
            if (isUniqueLocalIpv6(normalized)) return true
            val prefix = extractIpv6Prefix64(normalized) ?: return false
            return prefix in localIpv6Prefixes64
        }

        return false
    }

    fun isPrivateIpv4(addr: Inet4Address): Boolean {
        val b = addr.address
        if (b.size != 4) return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return when {
            b0 == 10 -> true // 10.0.0.0/8
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16
            else -> false
        }
    }

    fun isUniqueLocalIpv6(addr: Inet6Address): Boolean {
        val b = addr.address
        if (b.size != 16) return false
        // fc00::/7 -> top 7 bits are 1111110 (0xFC or 0xFD)
        return ((b[0].toInt() and 0xFE) == 0xFC)
    }

    fun unwrapMappedIpv4(addr: InetAddress): InetAddress {
        val b = addr.address
        if (b.size == 16) {
            val mapped = (0 until 10).all { b[it] == 0.toByte() } &&
                b[10] == 0xFF.toByte() &&
                b[11] == 0xFF.toByte()
            if (mapped) {
                return InetAddress.getByAddress(b.copyOfRange(12, 16))
            }
        }
        return addr
    }

    fun extractIpv6Prefix64(addr: Inet6Address): String? {
        val b = addr.address
        if (b.size != 16) return null
        return (0 until 8 step 2).joinToString(":") { i ->
            val v = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            "%04x".format(v)
        }
    }

    fun extractIpv6Prefix64(rawIp: String): String? {
        return try {
            val clean = rawIp.trim().removePrefix("[").removeSuffix("]").substringBefore("%")
            val addr = InetAddress.getByName(clean)
            if (addr is Inet6Address) extractIpv6Prefix64(addr) else null
        } catch (_: Exception) {
            null
        }
    }

    fun detectLocalIpv6Prefixes64(): Set<String> {
        val prefixes = linkedSetOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptySet()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("dummy") || name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni")) {
                    continue
                }
                for (addr in iface.inetAddresses) {
                    if (addr is Inet6Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        extractIpv6Prefix64(addr)?.let { prefixes.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return prefixes
    }

    fun detectLanAddresses(): List<String> {
        val v4 = mutableListOf<String>()
        val v6 = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("dummy") || name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni")) {
                    continue
                }
                for (addr in iface.inetAddresses) {
                    if (addr.isLoopbackAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) continue
                    when (addr) {
                        is Inet4Address -> if (isPrivateIpv4(addr)) {
                            addr.hostAddress?.let { v4.add(it) }
                        }
                        is Inet6Address -> if (!addr.isLinkLocalAddress) {
                            addr.hostAddress?.substringBefore("%")?.let { v6.add(it) }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return (v4.distinct() + v6.distinct())
    }
}
