package com.flymeauto.apkinstaller

import org.junit.Assert.*
import org.junit.Test

class OverlayAccessTest {
    private val app = InstalledPackage("com.example.car", 10123)
    private var user = "0"
    private var mode = "default"
    private var device = "abcdef01"
    private var version = "1.2"
    private var applied = true
    private var failReconnect = false
    private var declared = true
    private var openSessions = 0
    private var count = 0
    private val writes = mutableListOf<String>()
    private val access = OverlayAccess {
        check(openSessions == 0)
        if (failReconnect && writes.isNotEmpty()) error("offline")
        openSessions++
        count++
        object : OverlaySession {
            override fun close() { openSessions-- }
            override fun read(command: String): String = when (command) {
                "am get-current-user" -> user
                "id -u" -> "2000"
                "settings get secure android_id" -> device
                "pm list packages -U --user 0" ->
                    "package:com.example.car.extra uid:10124\npackage:com.example.car uid:10123\npackage:bad;name uid:2"
                "dumpsys package com.example.car" ->
                    "versionName=$version\nversionCode=1 minSdk=28 targetSdk=34\n" +
                        if (declared) "  android.permission.SYSTEM_ALERT_WINDOW\n" else ""
                "appops get --user 0 com.example.car SYSTEM_ALERT_WINDOW" ->
                    "SYSTEM_ALERT_WINDOW: $mode; rejectTime=+2m"
                "appops set --user 0 com.example.car SYSTEM_ALERT_WINDOW allow" -> {
                    writes.add(command)
                    if (applied) mode = "allow"
                    ""
                }
                else -> error("Unexpected command $command")
            }
        }
    }

    @Test fun exactMatchAndFreshConnection() {
        assertEquals(listOf(app, InstalledPackage("com.example.car.extra", 10124)), access.list())
        val before = access.preview(app)
        assertEquals("default", before.mode)
        assertEquals(34, before.targetSdk)
        assertTrue(access.grant(before) {}.contains("重连后 allow"))
        assertEquals(4, count)
        assertEquals(1, writes.size)
        assertEquals(0, openSessions)
    }

    @Test fun switchedUserOrChangedDevice() {
        val before = access.preview(app)
        user = "10"
        assertThrows(IllegalStateException::class.java) { access.grant(before) {} }
        user = "0"
        device = "abcdef02"
        assertThrows(IllegalStateException::class.java) { access.grant(before) {} }
        assertTrue(writes.isEmpty())
    }

    @Test fun missingDeclarationOrWrongUid() {
        declared = false
        assertThrows(IllegalStateException::class.java) { access.preview(app) }
        assertThrows(IllegalStateException::class.java) { access.preview(app.copy(uid = 99)) }
        assertTrue(writes.isEmpty())
    }

    @Test fun noWriteAfterUpdateOrWhenAlreadyAllowed() {
        val before = access.preview(app)
        version = "1.3"
        assertThrows(IllegalStateException::class.java) { access.grant(before) {} }
        mode = "allow"
        assertThrows(IllegalStateException::class.java) { access.grant(access.preview(app)) {} }
        assertTrue(writes.isEmpty())
    }

    @Test fun failedVerificationIsNotSuccess() {
        applied = false
        assertTrue(access.grant(access.preview(app)) {}.contains("未生效"))
        assertEquals(1, writes.size)
    }

    @Test fun lostConnectionAfterWriteNeverRetries() {
        failReconnect = true
        val before = access.preview(app)
        assertThrows(IllegalStateException::class.java) { access.grant(before) {} }
        assertEquals(1, writes.size)
        assertEquals(0, openSessions)
    }
}
