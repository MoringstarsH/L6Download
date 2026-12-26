package com.flymeauto.apkinstaller

import com.flymeauto.shared.GrantSafety
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class StageThreeRegressionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun android11DevelopmentGrantsAndUserBoundaries() {
        for (name in listOf("READ_LOGS", "WRITE_SECURE_SETTINGS", "DUMP")) {
            val p = "android.permission.$name"
            val section = "    install permissions:\n      $p: granted=true, flags=[ ]"
            assertTrue(GrantSafety.granted("$section\n    User 0: installed=true", p))
            assertFalse(GrantSafety.granted("  User 10: installed=true\n$section", p))
            assertFalse(GrantSafety.granted(section.replace("true", "false"), p))
            assertFalse(GrantSafety.granted(section.replace("install", "runtime"), p))
            assertFalse(GrantSafety.granted(section.replace(name, name + "_EXTRA"), p))
        }
    }

    @Test fun replacementLeavesOnlyLatestCredentialAndNoTemporaryFile() {
        val file = File(tmp.root, "pair.json")
        val store = CarHelperStore(file)
        val pairing = CarHelperPairing("127.0.0.1", 1234, "a".repeat(64), "phone", 1L, "car")
        store.save(pairing)
        val latest = pairing.copy(token = "b".repeat(64))
        if (File.separatorChar == '\\') {
            // Windows File.renameTo refuses an existing destination; Android and Linux replace it.
            val failure = assertThrows(IOException::class.java) { store.save(latest) }
            assertTrue(failure.message.orEmpty().contains("原子替换"))
            assertEquals(pairing, store.load())
        } else {
            store.save(latest)
            assertEquals(latest, store.load())
        }
        assertEquals(listOf(file), tmp.root.listFiles()!!.toList())
        assertFalse(File("src/main/java/com/flymeauto/apkinstaller/CarHelperStore.kt").readText().contains("java.nio.file"))
    }

    @Test fun missingBindingAndBrokenPreflightNeverSendBearerEvenForJobPoll() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val authorizations = CopyOnWriteArrayList<String>()
        val listener = thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                socket.use {
                    val input = it.getInputStream().bufferedReader()
                    requests.add(input.readLine().orEmpty().split(" ").getOrNull(1).orEmpty())
                    while (true) {
                        val line = input.readLine()?.takeIf { h -> h.isNotEmpty() } ?: break
                        if (line.startsWith("Authorization:", true)) authorizations.add(line)
                    }
                    // Break the connection without a response.
                }
            }
        }
        try {
            val client = CarHelperClient()
            val pair = CarHelperPairing("127.0.0.1", server.localPort, "a".repeat(64), "phone", 1L)
            assertThrows(CarHelperIdentityMismatchException::class.java) {
                client.status(pair.host, pair.port, pair)
            }
            assertTrue(requests.isEmpty())
            assertThrows(IOException::class.java) {
                client.queryInstallJob(pair.host, pair.port, pair.copy(carAndroidId = "car"), "job_1234")
            }
            assertTrue(requests.isNotEmpty() && requests.all { it == "/api/v1/health" })
            assertTrue(authorizations.isEmpty())
        } finally {
            server.close()
            listener.join(1500)
        }
    }

    @Test fun directVerificationRejectsWrongPackageVersionRequestsAndServiceBeforeWrites() {
        val engine = CarInstallerEngine(openApkStream = { null }, adbFactory = { _, _, _ -> error("unused") },
            telnetFactory = { _, _ -> error("unused") }, httpServerFactory = { _, _, _, _, _ -> error("unused") },
            localIpResolver = { _, _ -> null to "" }, log = {})
        val permission = "android.permission.READ_LOGS"
        val service = "com.test/com.test.Reader"
        val binding = ApkPermissionInspector.PERM_BIND_ACCESSIBILITY_SERVICE
        val profile = ApkPermissionProfile("com.test", "1", 1L,
            allRequestedPermissions = listOf(RequestedApkPermission(permission)), specialAdbPermissions = listOf(permission),
            accessibilityServices = listOf(service), declaredServices = mapOf(service to binding))
        val sha = "a".repeat(64)
        val dump = "Packages:\n  Package [com.test] (abc):\n    versionCode=1 minSdk=24\n" +
            "    requested permissions:\n      $permission\n    User 0: installed=true"
        val info = "ServiceInfo:\n  name=com.test.Reader\n  packageName=com.test\n  permission=$binding"
        for ((observed, services) in listOf(dump.replace("com.test", "com.other") to info,
            dump.replace("versionCode=1", "versionCode=10") to info, dump.replace(permission, "other") to info,
            ("Service Resolver Table:\n  abc com.test/.Extra filter abc\n" + dump) to info,
            dump to "", dump to info.replace(binding, "other"), dump to info.replace("Reader", "Other"))) {
            val commands = mutableListOf<String>()
            val config = InstallConfig(ConnectionMode.ADB, "192.0.2.1", 5555, "", 8088, null, "test.apk", 32L,
                "0", true, snapshotSha = sha, grantAllPermissions = true, apkPermissionProfile = profile)
            val result = engine.verifyAndInstallOnCar(config, "/data/local/tmp/l6dl_test.apk", 32L, true, sha) { cmd ->
                commands.add(cmd)
                val output = when {
                    "wc -c" in cmd -> Regex("""l6sz_[a-f0-9]+=""").find(cmd)!!.value + "32"
                    "sha256sum" in cmd && "l6dl_test" in cmd -> Regex("""l6sha_[a-f0-9]+=""").find(cmd)!!.value + sha
                    "/system/bin/pm" in cmd -> "Success"
                    cmd.startsWith("pm path") -> "package:/data/app/com.test/base.apk"
                    cmd.startsWith("sha256sum") -> "$sha  base.apk"
                    cmd.startsWith("getprop") -> "30"
                    cmd.startsWith("dumpsys package") -> observed
                    cmd.startsWith("cmd package query-services") -> services
                    cmd == "am get-current-user" -> "0"
                    else -> ""
                }
                ShellResult(0, output)
            }
            assertEquals(InstallOutcome.SUCCESS, result.outcome)
            assertEquals("VERIFY", result.permissionReport!!.items.single().category)
            assertFalse(commands.any { "pm grant" in it || "appops set" in it || " put secure " in it || "whitelist +" in it })
        }
    }

    @Test fun versionLabelsFollowBothBuildConfigs() {
        for ((dir, layout, version, pkg) in listOf(
            listOf(".", "activity_main", BuildConfig.VERSION_NAME, "apkinstaller"),
            listOf("../car-helper", "activity_car_helper", "1.1.1", "carhelper")
        )) {
            assertTrue(File("$dir/src/main/res/layout/$layout.xml").readText().contains(version))
            assertTrue(File("$dir/src/main/java/com/flymeauto/$pkg/MainActivity.kt").readLines()
                .any { "R.id.versionLabel" in it && "BuildConfig.VERSION_NAME" in it })
        }
    }
}
