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

    @Test fun telnetSessionCleansPromptsAndSupportsRootGrant() {
        var currentMode = "default"
        val telnetWrites = mutableListOf<String>()
        var closedCount = 0
        val telnetAccess = OverlayAccess {
            val fakeTelnet = object : TelnetTransport {
                override fun connect(onBanner: (String) -> Unit) = Unit
                override fun close() { closedCount++ }
                override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult = when (command) {
                    "am get-current-user" -> ShellResult(0, ":/ # am get-current-user\r\n0\r\n:/ # ")
                    "id -u" -> ShellResult(0, "127|L6:/ # 0\n:/ #")
                    "settings get secure android_id" -> ShellResult(0, ":/ # abcdef0123456789\n:/ # ")
                    "pm list packages -U --user 0" -> ShellResult(
                        0,
                        ":/ # package:com.example.car uid:10123\npackage:com.example.other uid:10124\n:/ # "
                    )
                    "dumpsys package com.example.car" -> ShellResult(
                        0,
                        ":/ # dumpsys package com.example.car\n  versionName=2.0\n  targetSdk=34\n    android.permission.SYSTEM_ALERT_WINDOW\n:/ # "
                    )
                    "appops get --user 0 com.example.car SYSTEM_ALERT_WINDOW" -> ShellResult(
                        0,
                        ":/ # Uid mode: SYSTEM_ALERT_WINDOW: $currentMode\n:/ # "
                    )
                    "appops set --user 0 com.example.car SYSTEM_ALERT_WINDOW allow" -> {
                        telnetWrites.add(command)
                        currentMode = "allow"
                        ShellResult(0, ":/ # appops set --user 0 com.example.car SYSTEM_ALERT_WINDOW allow\n:/ # ")
                    }
                    else -> ShellResult(1, "unknown command: $command")
                }
            }
            TelnetOverlaySession(fakeTelnet)
        }

        val apps = telnetAccess.list()
        assertEquals(listOf(app, InstalledPackage("com.example.other", 10124)), apps)
        val before = telnetAccess.preview(app)
        assertEquals(0, before.shellUid)
        assertEquals("default", before.mode)
        val result = telnetAccess.grant(before) {}
        assertTrue(result.contains("重连后 allow"))
        assertEquals(1, telnetWrites.size)
        assertEquals(4, closedCount)
    }

    @Test fun telnetSessionPreservesNonBlankErrorOutput() {
        val cleaned = TelnetOverlaySession.cleanTelnetOutput(
            "appops set --user 0 com.example.car SYSTEM_ALERT_WINDOW allow",
            ":/ # Error: No such package com.example.car\n:/ # "
        )
        assertEquals("Error: No such package com.example.car", cleaned)
        assertEquals("Telnet", OverlayTarget(ConnectionMode.TELNET_HTTP, "240e::1", 23).channelName)
        assertEquals("ADB", OverlayTarget(ConnectionMode.ADB, "240e::1", 5555).channelName)
    }
}
