package com.flymeauto.apkinstaller

import com.flymeauto.shared.GrantSafety
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class StageOneSafetyTest {
    @Test fun coldStartAndTargetChange() {
        var port = "8080"
        var calls = 0
        val host = object : HelperPortSource by HelperPort({ calls++; port }) {}
        assertEquals(8080, host.currentHelperPort())
        assertEquals(1, calls)
        for (value in listOf("", "-1", "0", "65536", "bad")) {
            port = value
            assertEquals(0, host.currentHelperPort())
        }
        assertFalse(HelperPort.showPair(false, false))
        assertTrue(HelperPort.showPair(false, true))
        assertFalse(HelperPort.showPair(true, true))
    }

    @Test fun providerOpenedOnceAndDigestBoundToCopiedBytes() {
        val dir = Files.createTempDirectory("snapshot").toFile()
        var calls = 0
        val snapshot = SelectedSnapshot.capture(dir) { (if (++calls == 1) "abc" else "other").byteInputStream() }
        try {
            assertEquals("abc", snapshot.file.readText())
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", snapshot.sha256)
            assertEquals(1, calls)
        } finally {
            snapshot.file.setWritable(true)
            snapshot.file.delete()
            dir.delete()
        }
    }

    @Test fun remoteSettingsAreLiteralAndReadFailureStopsWrites() {
        val component = "com.demo/.Svc\$Inner"
        val profile = ApkPermissionProfile("com.demo", "1", 1, accessibilityServices = listOf(component))
        for (fail in listOf(true, false)) {
            val writes = mutableListOf<String>()
            var services = "null"
            val result = RemotePermissionGrantRunner.grantAllDeclared(profile, "0", { cmd ->
                when {
                    cmd == "am get-current-user" -> ShellResult(0, "0")
                    cmd.startsWith("getprop") -> ShellResult(0, "33")
                    cmd.contains(" put ") -> {
                        writes.add(cmd)
                        if (cmd.contains("enabled_accessibility_services")) services = cmd.substringAfter("'").substringBefore("'")
                        ShellResult(0, "")
                    }
                    cmd.endsWith("enabled_accessibility_services") -> ShellResult(if (fail) 1 else 0, services)
                    else -> ShellResult(0, "1")
                }
            }, {})
            if (fail) {
                assertTrue(writes.isEmpty())
                assertEquals(1, result.failedCount)
            } else {
                assertEquals("settings --user 0 put secure enabled_accessibility_services '$component'", writes.first())
                assertEquals(1, result.grantedCount)
            }
        }
    }

    @Test fun userSdkAndMaxSdkGateEveryWrite() {
        val perm = "android.permission.READ_LOGS"
        val battery = ApkPermissionInspector.PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
        val profile = ApkPermissionProfile("com.demo", "1", 1,
            allRequestedPermissions = listOf(RequestedApkPermission(perm, 29), RequestedApkPermission(battery, 29)),
            specialAdbPermissions = listOf(perm), requestsBatteryWhitelist = true)
        for ((user, api) in listOf("0" to "", "10" to "30", "0" to "30")) {
            val report = RemotePermissionGrantRunner.grantAllDeclared(profile, "0", {
                when (it) {
                    "am get-current-user" -> ShellResult(0, user)
                    "getprop ro.build.version.sdk" -> ShellResult(0, api)
                    "dumpsys package com.demo" -> ShellResult(0, "")
                    else -> error(it)
                }
            }, {})
            assertEquals(if (user == "0" && api == "30") 0 else 1, report.failedCount)
        }
    }

    @Test fun onlyExactUserZeroRuntimeSectionCounts() {
        val p = "android.permission.CAMERA"
        val dump = "User 0: installed=true\n  runtime permissions:\n    $p: granted=false\nUser 10: installed=true\n  runtime permissions:\n    $p: granted=true"
        assertFalse(GrantSafety.granted(dump, p))
        assertTrue(GrantSafety.granted(dump.replace("false", "true"), p))
        assertFalse(GrantSafety.granted(dump.replace("false", "true"), "CAMERA"))
    }
}
