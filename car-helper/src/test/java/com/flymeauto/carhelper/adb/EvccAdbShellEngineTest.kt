package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.LocalShellResult
import com.flymeauto.carhelper.root.RootServiceBridge
import com.flymeauto.carhelper.root.RootServiceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvccAdbShellEngineTest {

    @Test
    fun fullEvccFlow_injectsAdbKeys_restartsAdbd_elevatesToRoot_andExecutesOverlay() {
        var enabledWireless = false
        var keyInjected = false
        var adbdRestarted = 0
        var portSeq = mutableListOf(40701, 40702, 40703)
        var adbUid = 2000
        var overlayMode = "default"

        val fakeBridge = object : RootServiceBridge {
            override fun ping() = RootServiceResponse(true, data = mapOf("uid" to "0"))
            override fun enableWirelessAdb(): RootServiceResponse {
                enabledWireless = true
                return RootServiceResponse(true, output = "adb_wifi_enabled=1")
            }
            override fun getTlsPortInfo() = RootServiceResponse(true)
            override fun injectAdbKey(pubkeyLine: String): RootServiceResponse {
                keyInjected = true
                return RootServiceResponse(true, output = "injected")
            }
            override fun restartAdbd(): RootServiceResponse {
                adbdRestarted++
                return RootServiceResponse(true)
            }
            override fun getDeviceInfo() = RootServiceResponse(true)
            override fun listThirdPartyPackages() = RootServiceResponse(true)
            override fun inspectOverlay(packageName: String) = RootServiceResponse(true)
            override fun setOverlay(packageName: String, mode: String) = RootServiceResponse(true)
            override fun grantPermission(packageName: String, permission: String) = RootServiceResponse(true)
            override fun installApk(managedApkPath: String) = RootServiceResponse(true)
        }

        val fakeTransport = object : LocalAdbTransport {
            private var connected = false
            private var connectedPort = -1
            override fun isConnected(): Boolean = connected
            override fun connect(host: String, port: Int): Boolean {
                assertEquals("127.0.0.1", host)
                // Unauthorized before key injection
                if (!keyInjected) return false
                connected = true
                connectedPort = port
                return true
            }
            override fun shell(command: String): LocalShellResult {
                return when {
                    command == "id -u" -> LocalShellResult(0, adbUid.toString())
                    command == "am get-current-user" -> LocalShellResult(0, "0")
                    command.startsWith("appops get --user 0 com.demo.app") ->
                        LocalShellResult(0, "SYSTEM_ALERT_WINDOW: $overlayMode")
                    command.startsWith("appops set --user 0 com.demo.app SYSTEM_ALERT_WINDOW allow") -> {
                        overlayMode = "allow"
                        LocalShellResult(0, "")
                    }
                    else -> LocalShellResult(0, "")
                }
            }
            override fun requestRoot(): String {
                adbUid = 0
                return "restarting adbd as root"
            }
            override fun disconnect() {
                connected = false
            }
        }

        val engine = EvccAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transport = fakeTransport,
            discoverTlsPort = { portSeq.removeFirstOrNull() },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertTrue(enabledWireless)
        assertTrue(keyInjected)
        assertEquals(1, adbdRestarted)
        assertEquals(RootServiceState.CONNECTED, status.rootServiceState)
        assertEquals(AdbKeysState.INJECTED, status.adbKeysState)
        assertTrue(status.adbConnected)
        assertEquals(40703, status.tlsPort)
        assertEquals(0, status.adbShellUid)

        val overlayRes = engine.setOverlay("com.demo.app", "allow")
        assertTrue(overlayRes.ok)
        assertTrue(overlayRes.verified)
        assertEquals("adb_shell", overlayRes.via)
        assertEquals("default", overlayRes.beforeMode)
        assertEquals("allow", overlayRes.afterMode)
    }

    @Test
    fun fallsBackToControlledRootServiceWhenAdbTlsTemporarilyUnavailable() {
        var rootOverlayCalled = false
        val fakeBridge = object : RootServiceBridge {
            override fun ping() = RootServiceResponse(true, data = mapOf("uid" to "0"))
            override fun enableWirelessAdb() = RootServiceResponse(true)
            override fun getTlsPortInfo() = RootServiceResponse(true)
            override fun injectAdbKey(pubkeyLine: String) = RootServiceResponse(true)
            override fun restartAdbd() = RootServiceResponse(true)
            override fun getDeviceInfo() = RootServiceResponse(true)
            override fun listThirdPartyPackages() = RootServiceResponse(true)
            override fun inspectOverlay(packageName: String) = RootServiceResponse(true)
            override fun setOverlay(packageName: String, mode: String): RootServiceResponse {
                rootOverlayCalled = true
                return RootServiceResponse(
                    ok = true,
                    exitCode = 0,
                    data = mapOf(
                        "beforeRaw" to "SYSTEM_ALERT_WINDOW: default",
                        "afterRaw" to "SYSTEM_ALERT_WINDOW: $mode"
                    )
                )
            }
            override fun grantPermission(packageName: String, permission: String) = RootServiceResponse(true)
            override fun installApk(managedApkPath: String) =
                RootServiceResponse(ok = true, exitCode = 0, output = "Success")
        }

        val deadTransport = object : LocalAdbTransport {
            override fun isConnected() = false
            override fun connect(host: String, port: Int) = false
            override fun shell(command: String) = error("disconnected")
            override fun requestRoot() = error("disconnected")
            override fun disconnect() = Unit
        }

        val engine = EvccAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transport = deadTransport,
            discoverTlsPort = { null },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertFalse(status.adbConnected)
        assertEquals(RootServiceState.CONNECTED, status.rootServiceState)

        val overlay = engine.setOverlay("com.demo.app", "allow")
        assertTrue(rootOverlayCalled)
        assertTrue(overlay.ok)
        assertEquals("root_service_fallback", overlay.via)

        val install = engine.installManagedApk("/data/local/tmp/l6helper_test01.apk")
        assertTrue(install.ok)
        assertEquals("root_service_fallback", install.via)
    }
}
