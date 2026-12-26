package com.flymeauto.carhelper.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootServiceAuthAndProtocolTest {
    @Test fun s08_timeoutAndMissingVerdict() {
        assertTrue(RootServiceProtocol.timeout("install_apk", 30000) > 900000)
        assertEquals(30000, RootServiceProtocol.timeout("ping", 30000))
        assertTrue(RootServiceProtocol.installUncertain(RootServiceResponse(false, -1, error = "EOF")))
        assertTrue(RootServiceProtocol.installUncertain(RootServiceResponse(true)))
        assertFalse(RootServiceProtocol.installUncertain(RootServiceResponse(true, output = "Success")))
        assertFalse(RootServiceProtocol.installUncertain(RootServiceResponse(false, 1, "Failure [X]")))
    }

    @Test fun s18_legacyOrStaleBuildRequiresReplacement() {
        val ping = RootServiceResponse(true, data = mapOf("protocolVersion" to RootServiceProtocol.PROTOCOL_VERSION.toString(),
            "buildVersion" to RootServiceProtocol.buildVersion))
        assertTrue(RootServiceProtocol.compatible(ping))
        var online = true
        val events = mutableListOf<String>()
        val restarted = RootServiceStarter.ensureCompatible({ RootServiceResponse(online) }, {
            events.add("shutdown")
            online = false
            RootServiceResponse(true)
        }, { events.add("launch"); ping })
        assertEquals(ping, restarted)
        assertEquals(listOf("shutdown", "launch"), events)
        assertEquals(ping, RootServiceStarter.ensureCompatible({ ping }, { error("unexpected") }, { error("unexpected") }))
        assertFalse(RootServiceProtocol.compatible(RootServiceResponse(true)))
        assertFalse(RootServiceProtocol.compatible(ping.copy(data = ping.data + ("buildVersion" to "old"))))
        assertFalse(RootServiceProtocol.compatible(ping.copy(data = ping.data + ("protocolVersion" to "1"))))
    }


    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun peerUidValidationAllowsRootAndExactUserZeroUidOnly() {
        val appUidUser0 = 10123
        val appUidUser10 = 1010123
        val otherAppUid = 10124

        assertTrue(RootServiceProtocol.isPeerAllowed(0, appUidUser0))
        assertTrue(RootServiceProtocol.isPeerAllowed(appUidUser0, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(appUidUser10, appUidUser0))

        assertFalse(RootServiceProtocol.isPeerAllowed(otherAppUid, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(2000, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(-1, appUidUser0))

        // P1-01: 客户端连上 @l6helper_rootsvc 后必须校验对端服务端为 uid == 0
        assertTrue(RootServiceClient.isTrustedServerPeerUid(0))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(2000))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(10123))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(-1))
    }

    @Test
    fun inputValidatorsRejectInjectionAndTraversal() {
        assertTrue(RootServiceProtocol.isValidPackageName("com.example.carapp"))
        assertFalse(RootServiceProtocol.isValidPackageName("com.example.carapp; id"))
        assertFalse(RootServiceProtocol.isValidPackageName("singleword"))

        assertTrue(RootServiceProtocol.isValidOverlayMode("allow"))
        assertTrue(RootServiceProtocol.isValidOverlayMode("default"))
        assertFalse(RootServiceProtocol.isValidOverlayMode("ignore"))

        assertTrue(RootServiceProtocol.isValidPermissionName("android.permission.ACCESS_FINE_LOCATION"))
        assertFalse(RootServiceProtocol.isValidPermissionName("android.permission.FOO && rm -rf /"))

        assertTrue(RootServiceProtocol.isValidManagedApkPath("/data/local/tmp/l6helper_abc12345.apk"))
        assertTrue(RootServiceProtocol.isValidManagedApkPath("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_abc12345.apk"))
        assertFalse(RootServiceProtocol.isValidManagedApkPath("/data/local/tmp/../system/app.apk"))
        assertFalse(RootServiceProtocol.isValidManagedApkPath("/sdcard/other.apk"))
    }

    @Test
    fun starterScriptUsesAppProcessAndRootServiceMain() {
        val script = RootServiceStarter.buildStarterScript(
            apkPath = "/data/app/com.flymeauto.carhelper/base.apk",
            appUid = 10123,
            logPath = "/data/user/0/com.flymeauto.carhelper/no_backup/rootsvc.log"
        )
        assertTrue(script.contains("setsid nohup /system/bin/app_process /system/bin com.flymeauto.carhelper.root.RootServiceMain"))
        assertTrue(script.contains("APP_UID=\"10123\""))
        assertEquals("::1", LocalLoopbackTelnetClient.IPV6_LOOPBACK_HOST)
        assertEquals(23, LocalLoopbackTelnetClient.DEFAULT_TELNET_PORT)
    }

    @Test
    fun starterScriptCleansOldRootServiceAndWaitsForSocketReleaseBeforeLaunch() {
        val script = RootServiceStarter.buildStarterScript(
            apkPath = "/data/app/com.flymeauto.carhelper/base.apk",
            appUid = 10123,
            logPath = "/data/user/0/com.flymeauto.carhelper/no_backup/rootsvc.log"
        )
        val scanIdx = script.indexOf("/proc/[0-9]*/cmdline")
        val selfSkipIdx = script.indexOf("\"\$\$\"")
        val killIdx = script.indexOf("kill \$OLD_PIDS")
        val kill9Idx = script.indexOf("kill -9")
        val unixSockIdx = script.indexOf("/proc/net/unix")
        val sockMarkIdx = script.indexOf("@${RootServiceProtocol.SOCKET_NAME}")
        val launchIdx = script.indexOf("setsid nohup /system/bin/app_process")

        assertTrue("starter.sh 应遍历 /proc/[0-9]*/cmdline", scanIdx > 0)
        assertTrue("starter.sh 应跳过自身 PID $$", selfSkipIdx > scanIdx)
        assertTrue("starter.sh 应先温和 kill 旧进程", killIdx > selfSkipIdx)
        assertTrue("starter.sh 应在旧进程未退出时 kill -9", kill9Idx > killIdx)
        assertTrue("starter.sh 应等待 @l6helper_rootsvc 从 /proc/net/unix 释放", unixSockIdx > kill9Idx && sockMarkIdx > 0)
        assertTrue("starter.sh 应在清理并等待释放后再拉起新 app_process", launchIdx > unixSockIdx)
    }

    @Test
    fun appendLogTailToErrorIncludesLastNonBlankLogLine() {
        val logFile = File(tmp.root, "rootsvc.log")
        assertEquals("等待 RootService 就绪超时", RootServiceStarter.appendLogTailToError("等待 RootService 就绪超时", logFile))

        logFile.writeText(
            "[RootServiceMain] Starting...\n[RootServiceMain] Failed to bind abstract socket: Address already in use\n   \n",
            Charsets.UTF_8
        )
        val enriched = RootServiceStarter.appendLogTailToError("等待 RootService 就绪超时", logFile)
        assertTrue(enriched.contains("等待 RootService 就绪超时"))
        assertTrue(enriched.contains("rootsvc.log: [RootServiceMain] Failed to bind abstract socket: Address already in use"))
    }
}
