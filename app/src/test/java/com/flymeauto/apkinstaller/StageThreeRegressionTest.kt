package com.flymeauto.apkinstaller

import com.flymeauto.shared.GrantSafety
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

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
        val saved = store.save(pairing)
        val latest = pairing.copy(token = "b".repeat(64))
        if (File.separatorChar == '\\') {
            // Windows File.renameTo refuses an existing destination; Android and Linux replace it.
            val failure = assertThrows(IOException::class.java) { store.save(latest) }
            assertTrue(failure.message.orEmpty().contains("原子替换"))
            assertEquals(saved, store.load())
        } else {
            assertEquals(store.save(latest), store.load())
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

    @Test fun android11RestrictedRequestedPermissionsNormalizeStrictlyAndRejectArbitraryColon() {
        val sha = "a".repeat(64)
        val profile = ApkPermissionProfile(
            packageName = "com.test.cam",
            versionName = "1.0",
            versionCode = 12L,
            allRequestedPermissions = listOf(
                RequestedApkPermission("android.permission.READ_EXTERNAL_STORAGE"),
                RequestedApkPermission("android.permission.WRITE_EXTERNAL_STORAGE"),
                RequestedApkPermission("android.permission.CAMERA")
            )
        )
        fun verifyDump(requestedBlock: String): String? {
            val dump = "Packages:\n  Package [com.test.cam] (abc):\n    versionCode=12 minSdk=24\n" +
                "    requested permissions:\n$requestedBlock\n    User 0: installed=true"
            return InstalledPackageVerifier.failure(profile, sha) { cmd ->
                val output = when {
                    cmd.startsWith("pm path") -> "package:/data/app/com.test.cam/base.apk"
                    cmd.startsWith("getprop") -> "30"
                    cmd.startsWith("dumpsys package") -> dump
                    cmd.startsWith("sha256sum") -> "$sha  base.apk"
                    else -> ""
                }
                ShellResult(0, output)
            }
        }

        // Android 11 restricted=true / restricted=false suffixes must pass verification
        assertNull(
            verifyDump(
                "      android.permission.READ_EXTERNAL_STORAGE: restricted=true\n" +
                    "      android.permission.WRITE_EXTERNAL_STORAGE: restricted=false\n" +
                    "      android.permission.CAMERA"
            )
        )

        // Arbitrary or malformed colon suffixes must NEVER be truncated broadly
        for (badLine in listOf(
            "android.permission.READ_EXTERNAL_STORAGE: other=true",
            "android.permission.READ_EXTERNAL_STORAGE: restricted=maybe",
            "android.permission.READ_EXTERNAL_STORAGE: restricted=true extra",
            "android.permission.READ_EXTERNAL_STORAGE:"
        )) {
            assertEquals(
                "请求权限清单不符",
                verifyDump(
                    "      $badLine\n" +
                        "      android.permission.WRITE_EXTERNAL_STORAGE\n" +
                        "      android.permission.CAMERA"
                )
            )
        }
    }

    @Test fun healthPreflightRequiresExplicitOkTrueAndValidJsonBeforeSendingBearer() {
        val carId = "car-preflight-ok"
        val identity = CarHelperPairing.computeServerIdentity(carId)
        val badBodies = listOf(
            JSONObject().put("service", "l6helper").put("serverIdentity", identity).toString(), // missing ok
            JSONObject().put("ok", false).put("service", "l6helper").put("serverIdentity", identity).toString(),
            JSONObject().put("ok", "true").put("service", "l6helper").put("serverIdentity", identity).toString(),
            "<html>not json</html>"
        )
        for (bodyText in badBodies) {
            val authorizations = CopyOnWriteArrayList<String>()
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val worker = thread {
                    while (!server.isClosed) {
                        val sock = try { server.accept() } catch (_: IOException) { break }
                        sock.use { s ->
                            val input = s.getInputStream().bufferedReader()
                            input.readLine()
                            while (true) {
                                val h = input.readLine()?.takeIf { it.isNotEmpty() } ?: break
                                if (h.startsWith("Authorization:", ignoreCase = true)) authorizations.add(h)
                            }
                            val bytes = bodyText.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().write(
                                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                    "X-Car-Server-Identity: $identity\r\n" +
                                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                            )
                            s.getOutputStream().write(bytes)
                            s.getOutputStream().flush()
                        }
                    }
                }
                try {
                    val pairing = CarHelperPairing("127.0.0.1", server.localPort, "a".repeat(64), "phone", 1L, carId)
                    assertThrows(CarHelperApiException::class.java) {
                        CarHelperClient().status("127.0.0.1", server.localPort, pairing)
                    }
                    assertTrue("预检未明确 ok==true 时绝不能发送 Bearer 凭证", authorizations.isEmpty())
                } finally {
                    server.close()
                    worker.join(1500)
                }
            }
        }
    }

    @Test fun clearOrBlockBetweenPreflightAndHeaderStopsStatusAndUpload() {
        for (upload in listOf(false, true)) {
            val file = File(tmp.root, "credential-$upload")
            val store = CarHelperStore(file)
            val other = CarHelperStore(file, { src, dst -> src.renameTo(dst) }, { false })
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val host = "127.0.0.1"
                val port = server.localPort
                val original = CarHelperPairing(host, port, "a".repeat(64), "phone", 1L, "car")
                store.save(original)
                val stale = requireNotNull(other.load())
                val requests = CopyOnWriteArrayList<String>()
                val worker = thread {
                    while (!server.isClosed) {
                        val socket = try { server.accept() } catch (_: IOException) { break }
                        socket.use {
                            val input = it.getInputStream().bufferedReader()
                            requests.add(input.readLine().orEmpty().split(" ").getOrNull(1).orEmpty())
                            while (!input.readLine().isNullOrBlank()) { }
                            val body = JSONObject().put("ok", true).put("service", "l6helper")
                                .put("serverIdentity", original.serverIdentity).toString()
                            it.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\n" +
                                "Content-Length: ${body.length}\r\n\r\n$body").toByteArray())
                        }
                    }
                }
                try {
                    val cleared = AtomicBoolean(false)
                    val revoke: (java.io.Closeable) -> Unit = {
                        if (cleared.compareAndSet(false, true)) {
                            if (upload) assertThrows(IOException::class.java) { other.clear() } else store.clear()
                        }
                    }
                    val client = CarHelperClient()
                    assertThrows(java.net.ProtocolException::class.java) {
                        if (upload) client.installApk(rawHost = host, port = port, pairing = stale,
                            apkName = "test.apk", openStream = { ByteArrayInputStream(byteArrayOf(1)) },
                            onConnectionClosed = revoke)
                        else client.status(host, port, stale, onConnectionClosed = revoke)
                    }
                    assertEquals(listOf("/api/v1/health"), requests)
                    assertEquals(upload, store.isClearBlocked())
                    store.clear()
                    val fresh = store.save(original)
                    assertThrows(java.net.ProtocolException::class.java) {
                        CarHelperStore.authorize(stale.copy()) { fail("stale bearer") }
                    }
                    CarHelperStore.authorize(fresh) { assertEquals(original.token, it) }
                } finally {
                    server.close()
                    worker.join(1500)
                }
            }
        }
    }

    @Test fun post202IdentityOrFieldAnomalyRemainsUncertainInClientAndEngine() {
        val carId = "car-post202"
        val goodIdentity = CarHelperPairing.computeServerIdentity(carId)
        val wrongIdentity = CarHelperPairing.computeServerIdentity("other-car")
        val apkBytes = ByteArray(1024) { (it % 199).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }

        val scenarios = listOf(
            *listOf("job_nullitem", "job_badok", "job_killed", "job_wrongtype", "job_http201", "job_revoked").map {
                Triple(goodIdentity, JSONObject().put("jobId", it).put("status", "QUEUED"), false)
            }.toTypedArray(),
            // (responseIdentityHeader, bodyJson, expectUnauthorized)
            Triple(
                wrongIdentity,
                JSONObject().put("jobId", "job_202mismatch").put("status", "QUEUED").put("sha256", sha).put("bytesReceived", apkBytes.size),
                true
            ),
            Triple(
                goodIdentity,
                JSONObject().put("jobId", "job_202badsha").put("status", "QUEUED").put("sha256", "0".repeat(64)).put("bytesReceived", apkBytes.size),
                false
            ),
            Triple(
                goodIdentity,
                JSONObject().put("jobId", "job_202badstat").put("status", "WEIRD_STATE").put("sha256", sha).put("bytesReceived", apkBytes.size),
                false
            )
        )

        for ((respIdHeader, body202, expectUnauth) in scenarios) {
            val unauthCalled = AtomicBoolean(false)
            val job = body202.getString("jobId")
            val store = CarHelperStore(File(tmp.root, job))
            val polled = AtomicBoolean(false)
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val serving = AtomicBoolean(true)
                val worker = thread {
                    while (serving.get()) {
                        val sock = try { server.accept() } catch (_: IOException) { break }
                        sock.use { s ->
                            val inp = s.getInputStream()
                            val sb = StringBuilder()
                            fun readLine(): String? {
                                sb.setLength(0)
                                while (true) {
                                    val b = inp.read()
                                    if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                                    if (b == '\n'.code) break
                                    if (b != '\r'.code) sb.append(b.toChar())
                                }
                                return sb.toString()
                            }
                            val reqLine = readLine() ?: return@use
                            val path = reqLine.split(" ").getOrNull(1).orEmpty()
                            var contentLen = 0
                            while (true) {
                                val h = readLine() ?: break
                                if (h.isEmpty()) break
                                if (h.lowercase().startsWith("content-length:")) {
                                    contentLen = h.substringAfter(":").trim().toInt()
                                }
                            }
                            var rem = contentLen
                            val buf = ByteArray(1024)
                            while (rem > 0) {
                                val n = inp.read(buf, 0, minOf(buf.size, rem))
                                if (n <= 0) break
                                rem -= n
                            }
                            val (code, hdrId, payloadObj) = when (path) {
                                "/api/v1/health" -> Triple(
                                    200,
                                    goodIdentity,
                                    JSONObject().put("ok", true).put("service", "l6helper").put("serverIdentity", goodIdentity)
                                )
                                "/api/v1/status" -> Triple(
                                    200,
                                    goodIdentity,
                                    JSONObject()
                                        .put("androidId", carId)
                                        .put("serverIdentity", goodIdentity)
                                        .put("capabilities", JSONObject().put("asyncInstall", true))
                                )
                                "/api/v1/install/jobs/$job" -> {
                                    polled.set(true)
                                    val reply = JSONObject().put("jobId", job).put("status", "SUCCEEDED")
                                        .put("sha256", sha).put("bytesReceived", apkBytes.size)
                                        .put("ok", job != "job_badok").put("exitCode", if (job == "job_killed") 137 else 0)
                                        .put("cleanedUp", true)
                                    if (job == "job_wrongtype") reply.put("exitCode", "0")
                                    if (job == "job_nullitem") reply.put("permissionReport",
                                        JSONObject().put("items", org.json.JSONArray("[null]")))
                                    Triple(if (job == "job_http201") 201 else 200, goodIdentity, reply)
                                }
                                else -> {
                                    if (job == "job_revoked") store.clear()
                                    Triple(202, respIdHeader, body202)
                                }
                            }
                            val payload = payloadObj.toString().toByteArray(Charsets.UTF_8)
                            s.getOutputStream().write(
                                ("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\n" +
                                    "X-Car-Server-Identity: $hdrId\r\n" +
                                    "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                            )
                            s.getOutputStream().write(payload)
                            s.getOutputStream().flush()
                        }
                    }
                }
                try {
                    val pairing = store.save(CarHelperPairing("127.0.0.1", server.localPort, "a".repeat(64), "phone", 1L, carId))
                    val engine = CarInstallerEngine(
                        openApkStream = { ByteArrayInputStream(apkBytes) },
                        adbFactory = { _, _, _ -> error("unused") },
                        telnetFactory = { _, _ -> error("unused") },
                        httpServerFactory = { _, _, _, _, _ -> error("unused") },
                        localIpResolver = { _, _ -> null to "" },
                        log = {}
                    )
                    val result = engine.execute(
                        InstallConfig(
                            mode = ConnectionMode.CAR_HELPER,
                            carIp = "127.0.0.1",
                            carPort = server.localPort,
                            phoneIp = "",
                            httpPort = 8088,
                            apkUri = null,
                            apkName = "test.apk",
                            apkSize = apkBytes.size.toLong(),
                            userId = "0",
                            cleanupAfterInstall = true,
                            helperPairing = pairing,
                            onUnauthorized = { unauthCalled.set(true) }
                        )
                    )
                    assertEquals("HTTP 202 后异常必须保持 UNCERTAIN，绝不可误报为未进入安装", InstallOutcome.UNCERTAIN, result.outcome)
                    assertTrue("HTTP 202 后必须标记 installInvoked=true", result.installInvoked)
                    assertEquals(expectUnauth, unauthCalled.get())
                    assertEquals(job, job !in setOf("job_revoked", "job_202mismatch", "job_202badsha", "job_202badstat"), polled.get())
                } finally {
                    serving.set(false)
                    server.close()
                    worker.join(1500)
                }
            }
        }
    }

    @Test fun carHelperStoreDetectsDeleteFailureAndReadbackMismatch() {
        val pairing = CarHelperPairing("127.0.0.1", 18623, "a".repeat(64), "dev_store", 100L, "car-store")

        // 1. save() temp file cleanup failure when rename fails and temp still exists must be reported explicitly
        val dir1 = tmp.newFolder("store_tmp_fail")
        val target1 = File(dir1, "pair.json")
        val store1 = CarHelperStore(target1, renamer = { _, _ -> false }, deleter = { false })
        val saveErr = assertThrows(IOException::class.java) { store1.save(pairing) }
        assertTrue("临时文件删除失败不可静默忽略: ${saveErr.message}", saveErr.message.orEmpty().contains("临时凭证文件删除失败"))
        val leftovers = dir1.listFiles().orEmpty().filter { it.name.startsWith("pair.json.tmp.") }
        assertEquals(1, leftovers.size)
        leftovers.forEach { it.delete() }

        // 2. save() readback mismatch after rename must throw explicit IOException
        val dir2 = tmp.newFolder("store_readback_fail")
        val target2 = File(dir2, "pair.json")
        val store2 = CarHelperStore(
            file = target2,
            renamer = { src, dst ->
                src.delete()
                dst.writeText("{\"host\":\"127.0.0.1\",\"port\":18623,\"token\":\"${"z".repeat(64)}\",\"deviceId\":\"dev_store\"}")
                true
            },
            deleter = { it.delete() }
        )
        val rbErr = assertThrows(IOException::class.java) { store2.save(pairing) }
        assertTrue(rbErr.message.orEmpty().contains("回读校验失败"))

        // 3. clear() when deleter returns true while file still exists must detect exists(), throw, and block reuse
        val dir3 = tmp.newFolder("store_clear_lie")
        val target3 = File(dir3, "pair.json")
        CarHelperStore(target3).save(pairing)
        assertTrue(target3.exists())
        val lyingStore = CarHelperStore(target3, renamer = { s, d -> s.renameTo(d) }, deleter = { true })
        val clearErr = assertThrows(IOException::class.java) { lyingStore.clear() }
        assertTrue(clearErr.message.orEmpty().contains("清除旧配对凭证文件失败"))
        assertTrue(lyingStore.isClearBlocked())
        assertNull(lyingStore.load())
        val other = CarHelperStore(File(dir3, "./${target3.name}"))
        assertTrue(other.isClearBlocked())
        assertNull(other.load())
        other.clear()
        assertFalse(lyingStore.isClearBlocked())
        other.save(pairing)
        assertThrows(IOException::class.java) { lyingStore.clear() }
        // Windows File.renameTo cannot replace an existing file. Simulate Android atomic replacement.
        CarHelperStore(target3, renamer = { src, dst ->
            java.nio.file.Files.move(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            true
        }, deleter = { it.delete() }).save(pairing.copy(token = "b".repeat(64)))
        assertEquals("b".repeat(64), lyingStore.load()?.token)
    }
}
