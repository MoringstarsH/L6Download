package com.flymeauto.carhelper.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootServiceAuthAndProtocolTest {

    @Test
    fun peerUidValidationAllowsRootAndSameAppIdOnly() {
        val appUidUser0 = 10123
        val appUidUser10 = 1010123
        val otherAppUid = 10124

        assertTrue(RootServiceProtocol.isPeerAllowed(0, appUidUser0))
        assertTrue(RootServiceProtocol.isPeerAllowed(appUidUser0, appUidUser0))
        assertTrue(RootServiceProtocol.isPeerAllowed(appUidUser10, appUidUser0))

        assertFalse(RootServiceProtocol.isPeerAllowed(otherAppUid, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(2000, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(-1, appUidUser0))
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
}
