package com.flymeauto.carhelper.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LanAccessGuardTest {

    private val localPrefixes = setOf(
        LanAccessGuard.extractIpv6Prefix64("240e:390:1234:5678::1")!!
    )

    @Test
    fun allowsPrivateIpv4_andRejectsPublicIpv4() {
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("10.78.95.12"), localPrefixes))
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("192.168.43.1"), localPrefixes))
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("172.20.10.5"), localPrefixes))
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("169.254.1.2"), localPrefixes))

        assertFalse(LanAccessGuard.isSourceAllowed(InetAddress.getByName("8.8.8.8"), localPrefixes))
        assertFalse(LanAccessGuard.isSourceAllowed(InetAddress.getByName("1.1.1.1"), localPrefixes))
        assertFalse(LanAccessGuard.isSourceAllowed(InetAddress.getByName("172.32.0.1"), localPrefixes))
    }

    @Test
    fun allowsSamePrefix64Ipv6_andBlocksForeignPublicIpv6() {
        // Same /64 as car hotspot
        assertTrue(
            LanAccessGuard.isSourceAllowed(
                InetAddress.getByName("240e:390:1234:5678:abcd:ef01:2345:6789"),
                localPrefixes
            )
        )
        // Different /64 public IPv6 must be blocked!
        assertFalse(
            LanAccessGuard.isSourceAllowed(
                InetAddress.getByName("240e:390:1234:9999::1"),
                localPrefixes
            )
        )
        assertFalse(
            LanAccessGuard.isSourceAllowed(
                InetAddress.getByName("2001:4860:4860::8888"),
                localPrefixes
            )
        )
        // ULA & link-local allowed
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("fd12:3456:789a::1"), localPrefixes))
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("fe80::1"), localPrefixes))
    }

    @Test
    fun handlesIpv4MappedIpv6AddressesProperly() {
        // ::ffff:10.78.95.2 -> private IPv4 -> allowed
        val mappedPrivate = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 10, 78, 95, 2)
        )
        assertTrue(LanAccessGuard.isSourceAllowed(mappedPrivate, localPrefixes))

        // ::ffff:8.8.8.8 -> public IPv4 -> rejected!
        val mappedPublic = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 8, 8, 8, 8)
        )
        assertFalse(LanAccessGuard.isSourceAllowed(mappedPublic, localPrefixes))
    }

    @Test
    fun respectsAllowLoopbackFlag() {
        assertTrue(LanAccessGuard.isSourceAllowed(InetAddress.getByName("127.0.0.1"), localPrefixes, allowLoopback = true))
        assertFalse(LanAccessGuard.isSourceAllowed(InetAddress.getByName("127.0.0.1"), localPrefixes, allowLoopback = false))
        assertFalse(LanAccessGuard.isSourceAllowed(InetAddress.getByName("::1"), localPrefixes, allowLoopback = false))
    }
}
