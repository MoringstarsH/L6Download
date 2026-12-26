package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.RootServiceBridge
import com.flymeauto.carhelper.root.RootServiceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

class TlsPortDiscoveryTest {

    @Test
    fun parsesListeningPortsAboveMinPortFromProcNetTcpAndTcp6() {
        val sampleTcp6 = """
              sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000000000000000000000000000:0017 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 12345 1
               1: 00000000000000000000000000000000:9EFF 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 23456 1
               2: 00000000000000000000000000000000:9F00 00000000000000000000000000000000:0000 01 00000000:00000000 00:00000000 00000000  2000        0 23457 1
               3: 00000000000000000000000000000000:15B3 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 23458 1
        """.trimIndent()

        // 0x0017=23 (<10001), 0x9EFF=40703 (LISTEN), 0x9F00=40704 (ESTABLISHED 01), 0x15B3=5555 (<10001)
        val ports = TlsPortDiscovery.parseProcNetListeningPorts(sampleTcp6)
        assertEquals(listOf(40703), ports)
    }

    @Test
    fun probesLoopbackServerForAdbCnxnToStlsHandshake() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serverThread = thread {
                ss.accept().use { client ->
                    val req = ByteArray(24)
                    var read = 0
                    while (read < 24) {
                        val n = client.getInputStream().read(req, read, 24 - read)
                        if (n <= 0) break
                        read += n
                    }
                    val reqCmd = ByteBuffer.wrap(req, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (reqCmd == TlsPortDiscovery.A_CNXN) {
                        val resp = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(TlsPortDiscovery.A_STLS)
                            .putInt(0x01000000)
                            .putInt(0)
                            .putInt(0)
                            .putInt(0)
                            .putInt(TlsPortDiscovery.A_STLS xor -1)
                            .array()
                        client.getOutputStream().write(resp)
                        client.getOutputStream().flush()
                    }
                }
            }
            assertTrue(TlsPortDiscovery.probeAdbTlsPort("127.0.0.1", port, timeoutMs = 1500))
            serverThread.join(1500)
        }

        // Non-STLS response rejected
        val bogus = ByteArray(24)
        assertFalse(TlsPortDiscovery.isAdbStlsResponse(bogus))
    }

    @Test
    fun discoverOnceNeverTrustsDeadServiceAdbTlsPort_andFallsBackToLiveScan() {
        // Stale service.adb.tls.port=38975 fails A_STLS probe, while new port 40705 (0x9F01) passes
        val stalePropBridge = fakeBridge(
            propPort = "38975",
            procTcp6 = "0: 00000000000000000000000000000000:983F 00000000000000000000000000000000:0000 0A 0:0 0:0 0 2000 0 1 1\n" +
                "1: 00000000000000000000000000000000:9F01 00000000000000000000000000000000:0000 0A 0:0 0:0 0 2000 0 2 1\n"
        )
        val discovered = TlsPortDiscovery.discoverOnce(
            rootBridge = stalePropBridge,
            stlsProber = { _, p -> p == 40705 },
            reflectivePropReader = { null }
        )
        assertEquals(40705, discovered)

        // When neither stale prop nor any /proc/net port passes A_STLS, discoverOnce MUST return null
        val allDead = TlsPortDiscovery.discoverOnce(
            rootBridge = stalePropBridge,
            stlsProber = { _, _ -> false },
            reflectivePropReader = { null }
        )
        assertEquals(null, allDead)
    }

    @Test
    fun discoverOncePrefersPropPortThenFallsBackToProcNetScan() {
        val propBridge = fakeBridge(propPort = "41234", procTcp6 = "")
        val foundProp = TlsPortDiscovery.discoverOnce(
            rootBridge = propBridge,
            stlsProber = { _, p -> p == 41234 },
            reflectivePropReader = { null }
        )
        assertEquals(41234, foundProp)

        val scanBridge = fakeBridge(
            propPort = "",
            procTcp6 = "0: 00000000000000000000000000000000:9EFF 00000000000000000000000000000000:0000 0A 0:0 0:0 0 2000 0 1 1\n" +
                "1: 00000000000000000000000000000000:9F01 00000000000000000000000000000000:0000 0A 0:0 0:0 0 2000 0 2 1\n"
        )
        val foundScan = TlsPortDiscovery.discoverOnce(
            rootBridge = scanBridge,
            stlsProber = { _, p -> p == 40705 }, // 0x9F01
            reflectivePropReader = { null }
        )
        assertEquals(40705, foundScan)
    }

    private fun fakeBridge(propPort: String, procTcp6: String): RootServiceBridge = object : RootServiceBridge {
        override fun ping() = RootServiceResponse(true)
        override fun enableWirelessAdb() = RootServiceResponse(true)
        override fun getTlsPortInfo() = RootServiceResponse(
            ok = true,
            data = mapOf("propPort" to propPort, "procTcp4" to "", "procTcp6" to procTcp6)
        )
        override fun injectAdbKey(pubkeyLine: String) = RootServiceResponse(true)
        override fun restartAdbd() = RootServiceResponse(true)
        override fun getDeviceInfo() = RootServiceResponse(true)
        override fun listThirdPartyPackages() = RootServiceResponse(true)
        override fun inspectOverlay(packageName: String) = RootServiceResponse(true)
        override fun setOverlay(packageName: String, mode: String) = RootServiceResponse(true)
        override fun grantPermission(packageName: String, permission: String) = RootServiceResponse(true)
        override fun installApk(managedApkPath: String) = RootServiceResponse(true)
    }
}
