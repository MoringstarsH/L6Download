package com.flymeauto.apkinstaller

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class StageTwoHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun healthResponse() = JSONObject().put("ok", true).put("serverIdentity", CarHelperPairing.computeServerIdentity("test-car"))

    private fun serveHealth(server: ServerSocket) {
        server.accept().use { socket ->
            val input = socket.getInputStream()
            check(readHttpLine(input).orEmpty().contains("/api/v1/health"))
            while (!readHttpLine(input).isNullOrEmpty()) Unit
            val body = healthResponse().toString()
            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                body.length + "\r\n\r\n" + body).toByteArray())
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun readHttpLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    @Test
    fun s01_identityMismatchOnSameIpPortBlocksBearerTokenBeforeSending() {
        val authRequestsReceived = AtomicInteger(0)
        val token = "a".repeat(64)
        val otherCarId = "other_car_android_id"
        val otherIdentity = CarHelperPairing.computeServerIdentity(otherCarId)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val reqLine = readHttpLine(inp) ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            if (h.lowercase().startsWith("authorization:")) {
                                authRequestsReceived.incrementAndGet()
                            }
                        }
                        val json = if (path == "/api/v1/health") {
                            JSONObject()
                                .put("ok", true)
                                .put("service", "l6helper")
                                .put("protocolVersion", 1)
                                .put("apiVersion", 2)
                                .put("pluginVersion", "1.1.1")
                                .put("serverIdentity", otherIdentity)
                        } else {
                            JSONObject().put("error", "should not reach")
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.ISO_8859_1)
                        )
                        out.write(payload)
                        out.flush()
                    }
                }
            }
            try {
                val pairing = CarHelperPairing(
                    host = "127.0.0.1",
                    port = port,
                    token = token,
                    deviceId = "dev_carA",
                    pairedAtMs = 1000L,
                    carAndroidId = "my_car_android_id"
                )
                val client = CarHelperClient()
                try {
                    client.status("127.0.0.1", port, pairing)
                    fail("同 IP:端口换设备时必须拒绝并抛出 CarHelperIdentityMismatchException")
                } catch (expected: CarHelperIdentityMismatchException) {
                    assertTrue(expected.message.orEmpty().contains("身份不匹配"))
                }
                assertEquals("身份预检不匹配时绝不能发出任何带 Authorization 头的请求", 0, authRequestsReceived.get())
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun s06_apkInspectionStateAndGrantAllResetAcrossPackages() {
        val coordinator = TaskCoordinator()
        val profile = ApkPermissionProfile(
            packageName = "com.demo.cam",
            versionName = "1.0",
            versionCode = 1L,
            runtimePermissions = listOf(RequestedApkPermission("android.permission.READ_MEDIA_VIDEO")),
            appOpsPermissions = listOf(
                RequestedApkPermission("android.permission.SYSTEM_ALERT_WINDOW"),
                RequestedApkPermission("android.permission.SCHEDULE_EXACT_ALARM")
            )
        )
        // Inspecting -> cannot enable grantAll
        coordinator.updateSelectedApk(null, "a.apk", 100L, inspectionState = ApkInspectionState.Inspecting)
        coordinator.setGrantAllPermissions(true)
        assertFalse(coordinator.uiState.value.grantAllPermissions)

        // Ready -> user can opt-in
        coordinator.updateSelectedApk(null, "a.apk", 100L, profile, inspectionState = ApkInspectionState.Ready(profile))
        coordinator.setGrantAllPermissions(true)
        assertTrue(coordinator.uiState.value.grantAllPermissions)

        // Switching to a new APK automatically resets grantAllPermissions to false
        coordinator.updateSelectedApk(null, "b.apk", 200L, inspectionState = ApkInspectionState.Inspecting)
        assertFalse("切换新 APK 时必须自动重置高权勾选", coordinator.uiState.value.grantAllPermissions)

        // Failed state blocks enabling grantAll
        coordinator.updateSelectedApk(null, "b.apk", 200L, inspectionState = ApkInspectionState.Failed("bad axml"))
        coordinator.setGrantAllPermissions(true)
        assertFalse(coordinator.uiState.value.grantAllPermissions)

        // Summary explicitly mentions car API support for high-API perms
        val summary = profile.formatGrantAllSummary(targetCarApiLevel = 30)
        assertTrue(summary.contains("悬浮窗"))
        assertTrue(summary.contains("API 30"))
        assertTrue(summary.contains("自动跳过"))
        coordinator.shutdown()
    }

    @Test
    fun s07_directInstallSuccessPreservedAndCleanedUpWhenGrantThrowsException() {
        val cleanupRan = AtomicBoolean(false)
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("unused") },
            telnetFactory = { _, _ -> error("unused") },
            httpServerFactory = { _, _, _, _, _ -> error("unused") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )
        val profile = ApkPermissionProfile(
            packageName = "com.demo.s07",
            versionName = "1.0",
            versionCode = 1L,
            allRequestedPermissions = listOf(RequestedApkPermission("android.permission.SYSTEM_ALERT_WINDOW")),
            appOpsPermissions = listOf(RequestedApkPermission("android.permission.SYSTEM_ALERT_WINDOW"))
        )

        val result = engine.verifyAndInstallOnCar(
            config = InstallConfig(
                mode = ConnectionMode.TELNET_HTTP,
                carIp = "192.0.2.10",
                carPort = 23,
                phoneIp = "192.0.2.2",
                httpPort = 8088,
                apkUri = null,
                apkName = "s07.apk",
                apkSize = 1024L,
                userId = "0",
                cleanupAfterInstall = true,
                grantAllPermissions = true,
                snapshotSha = "a".repeat(64),
                apkPermissionProfile = profile
            ),
            remoteApkPath = "/data/local/tmp/l6dl_s07.apk",
            transferredBytes = 1024L,
            eofReached = true,
            localSha256 = "a".repeat(64)
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "$tag=1024")
                }
                cmd.contains("sha256sum") && cmd.contains("l6dl_s07.apk") -> {
                    val tag = Regex("""(l6sha_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "$tag=${"a".repeat(64)}")
                }
                cmd.contains("/system/bin/pm") -> ShellResult(0, "Success")
                cmd.startsWith("pm path --user 0 ") -> throw IOException("simulated telnet disconnect during grant")
                cmd.contains("rm -f") -> {
                    cleanupRan.set(true)
                    ShellResult(0, "")
                }
                else -> ShellResult(0, "")
            }
        }

        assertEquals("授权异常绝不能吞掉已成功的安装结果", InstallOutcome.SUCCESS, result.outcome)
        assertNotNull(result.permissionReport)
        assertTrue(result.permissionReport!!.failedCount > 0)
        assertTrue(result.permissionReport!!.summary.contains("安装已成功"))
        assertTrue("finally 必须执行临时包清理", cleanupRan.get())
        assertTrue(result.cleanupAttempted)
        assertEquals(true, result.cleanupSucceeded)
    }

    @Test
    fun s13_dropped202_poll401_missingStatus_andMismatchedTerminalAllReportUncertain() {
        val token = "b".repeat(64)
        val apkBytes = ByteArray(1024) { 3 }
        val expectedSha = sha256(apkBytes)
        val client = CarHelperClient(pollIntervalMs = 10L)

        // 1. Missing status field in parseInstallJob must throw instead of defaulting FAILED
        try {
            client.parseInstallJob(JSONObject().put("jobId", "job_1234"))
            fail("缺失 status 字段绝不能默认 FAILED")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("status"))
        }

        // 2. Dropped 202 after full upload -> UNCERTAIN
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val srv = thread {
                serveHealth(ss)
                ss.accept().use { c ->
                    val inp = c.getInputStream()
                    readHttpLine(inp)
                    var len = 0
                    while (true) {
                        val h = readHttpLine(inp) ?: break
                        if (h.isEmpty()) break
                        if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                    }
                    val buf = ByteArray(1024)
                    var rem = len
                    while (rem > 0) {
                        val n = inp.read(buf, 0, minOf(buf.size, rem))
                        if (n <= 0) break
                        rem -= n
                    }
                    // Close socket immediately without sending HTTP 202
                }
            }
            try {
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = client.installApk(
                    rawHost = "127.0.0.1",
                    port = port,
                    pairing = pairing,
                    apkName = "drop.apk",
                    openStream = { ByteArrayInputStream(apkBytes) }
                )
                assertFalse(res.ok)
                assertTrue(res.uncertain)
                assertEquals("UNCERTAIN", res.outcome)
            } finally {
                ss.close()
                srv.join(1500)
            }
        }

        // 3. Poll returns 401 -> UNCERTAIN + triggers onUnauthorized!
        val unauthTriggered = AtomicBoolean(false)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val reqLine = readHttpLine(inp) ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        var len = 0
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                        }
                        var rem = len
                        val buf = ByteArray(1024)
                        while (rem > 0) {
                            val n = inp.read(buf, 0, minOf(buf.size, rem))
                            if (n <= 0) break
                            rem -= n
                        }
                        val (code, json) = if (path == "/api/v1/health") {
                            200 to healthResponse()
                        } else if (path == "/api/v1/install") {
                            202 to JSONObject().put("jobId", "job_poll401").put("status", "QUEUED")
                        } else {
                            401 to JSONObject().put("error", "revoked")
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }
            try {
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = client.installApk(
                    rawHost = "127.0.0.1",
                    port = port,
                    pairing = pairing,
                    apkName = "poll401.apk",
                    openStream = { ByteArrayInputStream(apkBytes) },
                    onUnauthorized = { unauthTriggered.set(true) }
                )
                assertEquals("UNCERTAIN", res.outcome)
                assertTrue(res.uncertain)
                assertTrue("轮询 401 必须并行触发重配回调", unauthTriggered.get())
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }

        // 4. Terminal receipt with mismatched sha256 -> UNCERTAIN
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val reqLine = readHttpLine(inp) ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        var len = 0
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                        }
                        var rem = len
                        val buf = ByteArray(1024)
                        while (rem > 0) {
                            val n = inp.read(buf, 0, minOf(buf.size, rem))
                            if (n <= 0) break
                            rem -= n
                        }
                        val (code, json) = if (path == "/api/v1/health") {
                            200 to healthResponse()
                        } else if (path == "/api/v1/install") {
                            202 to JSONObject().put("jobId", "job_badsha").put("status", "QUEUED")
                        } else {
                            200 to JSONObject()
                                .put("jobId", "job_badsha")
                                .put("ok", true).put("exitCode", 0)
                                .put("status", "SUCCEEDED")
                                .put("sha256", "0".repeat(64)) // wrong sha
                                .put("bytesReceived", apkBytes.size)
                                .put("cleanedUp", true)
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }
            try {
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = client.installApk(
                    rawHost = "127.0.0.1",
                    port = port,
                    pairing = pairing,
                    apkName = "badterm.apk",
                    openStream = { ByteArrayInputStream(apkBytes) }
                )
                assertFalse(res.ok)
                assertTrue(res.uncertain)
                assertEquals("UNCERTAIN", res.outcome)
                assertEquals(expectedSha, res.sha256)
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun s14_http202WithoutJobIdNeverFallsThroughToSyncSuccess_andLegacyCapabilityTriggersUpgrade() {
        val token = "c".repeat(64)
        val apkBytes = ByteArray(512) { 5 }

        // 1. HTTP 202 with ok=true but missing jobId -> UNCERTAIN (NOT SUCCESS!)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val srv = thread {
                serveHealth(ss)
                ss.accept().use { c ->
                    val inp = c.getInputStream()
                    val out = c.getOutputStream()
                    readHttpLine(inp)
                    var len = 0
                    while (true) {
                        val h = readHttpLine(inp) ?: break
                        if (h.isEmpty()) break
                        if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                    }
                    var rem = len
                    val buf = ByteArray(512)
                    while (rem > 0) {
                        val n = inp.read(buf, 0, minOf(buf.size, rem))
                        if (n <= 0) break
                        rem -= n
                    }
                    val payload = JSONObject().put("ok", true).put("outcome", "SUCCESS").toString().toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 202 Accepted\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.write(payload)
                    out.flush()
                }
            }
            try {
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = CarHelperClient().installApk(
                    rawHost = "127.0.0.1",
                    port = port,
                    pairing = pairing,
                    apkName = "nojob.apk",
                    openStream = { ByteArrayInputStream(apkBytes) }
                )
                assertFalse("202 缺 jobId 绝不能落入同步成功", res.ok)
                assertTrue(res.uncertain)
                assertEquals("UNCERTAIN", res.outcome)
            } finally {
                ss.close()
                srv.join(1500)
            }
        }

        // 2. Old plugin lacking asyncInstall/grantAllPermissions shows upgrade notice & blocks early
        val legacyStatus = CarHelperStatus(
            model = "Geely L6",
            androidId = "aid",
            pluginVersion = "1.0.0",
            port = 18623,
            lanAddresses = listOf("10.0.0.1"),
            pairedCount = 1,
            rootServiceState = "CONNECTED",
            rootServiceUid = 0,
            adbConnected = true,
            tlsPort = 40000,
            hasPersistentKey = true,
            adbKeysState = "INJECTED",
            adbShellUid = 0,
            adbStage = "ok",
            adbLastError = "",
            apiVersion = 1,
            capabilities = CarHelperCapabilities(apiVersion = 1, asyncInstall = false, grantAllPermissions = false)
        )
        val pairing = CarHelperPairing("10.0.0.1", 18623, token, "dev_1", 1000L)
        val overview = CarHelperUiFormatter.formatOverview(
            pairing = pairing,
            status = legacyStatus,
            statusError = null,
            carHost = "10.0.0.1",
            embeddedVersion = "1.1.1",
            awaitingPair = false
        )
        assertNotNull(overview.upgradeNotice)
        assertTrue(overview.upgradeNotice!!.contains("升级"))

        val engine = CarInstallerEngine(
            openApkStream = { ByteArrayInputStream(apkBytes) },
            adbFactory = { _, _, _ -> error("unused") },
            telnetFactory = { _, _ -> error("unused") },
            httpServerFactory = { _, _, _, _, _ -> error("unused") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )
        val blocked = engine.execute(
            InstallConfig(
                mode = ConnectionMode.CAR_HELPER,
                carIp = "10.0.0.1",
                carPort = 18623,
                phoneIp = "",
                httpPort = 8088,
                apkUri = null,
                apkName = "test.apk",
                apkSize = apkBytes.size.toLong(),
                userId = "0",
                cleanupAfterInstall = true,
                grantAllPermissions = true,
                helperPairing = pairing,
                helperStatus = legacyStatus
            )
        )
        assertEquals(InstallOutcome.FAILED, blocked.outcome)
        assertFalse(blocked.installInvoked)
        assertTrue(blocked.message.contains("升级"))
    }

    @Test
    fun s15_taskCoordinatorIsolatesResourcesPerTask_closesLateRegisteredOnCancel_andCancelsDigestStream() {
        val coordinator = TaskCoordinator()
        val task1Closed = AtomicBoolean(false)
        val lateClosed = AtomicBoolean(false)
        val task2Closed = AtomicBoolean(false)
        val task1CancelledLatch = CountDownLatch(1)
        val task1Done = CountDownLatch(1)

        // 1. Late-registered resource after cancel is closed immediately
        assertTrue(
            coordinator.launchExclusive("t1") { ctx ->
                ctx.registerResource(Closeable { task1Closed.set(true) })
                assertTrue(task1CancelledLatch.await(2, TimeUnit.SECONDS))
                // Register AFTER cancel -> must close immediately!
                ctx.registerResource(Closeable { lateClosed.set(true) })
                task1Done.countDown()
            }
        )
        Thread.sleep(30)
        coordinator.cancelActiveTask()
        task1CancelledLatch.countDown()
        assertTrue(task1Done.await(2, TimeUnit.SECONDS))
        assertTrue(task1Closed.get())
        assertTrue("已取消状态下新登记的句柄必须立即关闭", lateClosed.get())

        val deadline = System.currentTimeMillis() + 2000L
        while (coordinator.isTaskRunning() && System.currentTimeMillis() < deadline) Thread.sleep(10)

        // 2. Task 2 starts cleanly and its resource is NOT prematurely closed by Task 1
        val task2Running = CountDownLatch(1)
        val task2Release = CountDownLatch(1)
        assertTrue(
            coordinator.launchExclusive("t2") { ctx ->
                ctx.registerResource(Closeable { task2Closed.set(true) })
                task2Running.countDown()
                task2Release.await(2, TimeUnit.SECONDS)
            }
        )
        assertTrue(task2Running.await(2, TimeUnit.SECONDS))
        assertFalse("Task 2 资源绝不能被 Task 1 收尾误关", task2Closed.get())
        task2Release.countDown()
        val deadline2 = System.currentTimeMillis() + 2000L
        while (coordinator.isTaskRunning() && System.currentTimeMillis() < deadline2) Thread.sleep(10)
        assertTrue(task2Closed.get())
        coordinator.shutdown()

        // 3. Digest stream in CarHelperClient is registered as cancellable resource
        val streamClosed = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val blockingStream = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                cancelled.set(true)
                return 1
            }
            override fun close() {
                streamClosed.set(true)
            }
        }
        val openedResources = mutableListOf<Closeable>()
        try {
            CarHelperClient().installApk(
                rawHost = "127.0.0.1",
                port = 18623,
                pairing = CarHelperPairing("127.0.0.1", 18623, "d".repeat(64), "dev_1", 1000L, "test-car"),
                apkName = "cancel.apk",
                openStream = { blockingStream },
                isCancelled = { cancelled.get() },
                onConnectionOpened = { openedResources.add(it) }
            )
            fail("取消必须抛 CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertTrue("摘要读取流必须纳入取消资源注册并关闭", openedResources.contains(blockingStream) && streamClosed.get())
    }

    @Test
    fun s17_atomicPairRollsBackOnInitialStatus401_andClearFailureBlocksReuse() {
        val storeFile = File(tmp.root, "auth_s17.json")
        val store = CarHelperStore(storeFile)
        val issuedToken = "e".repeat(64)
        val unauthCalled = AtomicBoolean(false)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val reqLine = readHttpLine(inp) ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        var len = 0
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                        }
                        var rem = len
                        val buf = ByteArray(1024)
                        while (rem > 0) {
                            val n = inp.read(buf, 0, minOf(buf.size, rem))
                            if (n <= 0) break
                            rem -= n
                        }
                        val (code, json) = if (path == "/api/v1/pair") {
                            200 to JSONObject()
                                .put("token", issuedToken)
                                .put("deviceId", "dev_new")
                                .put("androidId", "aid_1")
                                .put("protocolVersion", 1)
                        } else if (path == "/api/v1/health") {
                            200 to JSONObject()
                                .put("ok", true)
                                .put("service", "l6helper")
                                .put("protocolVersion", 1)
                                .put("serverIdentity", CarHelperPairing.computeServerIdentity("aid_1"))
                        } else {
                            401 to JSONObject().put("error", "revoked immediately")
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }
            try {
                try {
                    InstallerViewModel.pairAndVerifyAtomically(
                        client = CarHelperClient(),
                        store = store,
                        cleanHost = "127.0.0.1",
                        pluginPort = port,
                        pairingCode = "123456",
                        deviceName = "Test",
                        onUnauthorized = { unauthCalled.set(true) }
                    )
                    fail("首次 status 401 必须抛错回滚")
                } catch (e: CarHelperApiException) {
                    assertEquals(401, e.statusCode)
                }
                assertTrue(unauthCalled.get())
                assertNull("首次 status 401 绝不能将失效凭证落盘", store.load())
                assertFalse(storeFile.exists())
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }

        // CarHelperStore.clear() failure (non-empty directory cannot be deleted by File.delete())
        val nonEmptyDir = tmp.newFolder("undeletable_store_dir")
        File(nonEmptyDir, "child.txt").writeText("lock")
        val failingStore = CarHelperStore(nonEmptyDir)
        try {
            failingStore.clear()
            fail("clear() 删除失败必须抛 IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("阻断"))
        }
        assertTrue(failingStore.isClearBlocked())
        assertNull("clear() 失败后必须阻断继续复用", failingStore.load())
    }

    @Test
    fun t01_pollingDistinguishesQueueTimeoutFromExecutionTimeout() {
        val token = "f".repeat(64)
        val apkBytes = ByteArray(256) { 1 }
        val expectedSha = sha256(apkBytes)
        val now = AtomicLong(1_000L)
        val pollStep = AtomicInteger(0)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val reqLine = readHttpLine(inp) ?: return@use
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        var len = 0
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(":").trim().toInt()
                        }
                        var rem = len
                        val buf = ByteArray(512)
                        while (rem > 0) {
                            val n = inp.read(buf, 0, minOf(buf.size, rem))
                            if (n <= 0) break
                            rem -= n
                        }
                        val (code, json) = if (path == "/api/v1/health") {
                            200 to healthResponse()
                        } else if (path == "/api/v1/install") {
                            202 to JSONObject().put("jobId", "job_t01").put("status", "QUEUED").put("queuedPosition", 2)
                        } else {
                            val step = pollStep.incrementAndGet()
                            val st = when (step) {
                                1, 2 -> "QUEUED"
                                3, 4 -> "INSTALLING"
                                else -> "SUCCEEDED"
                            }
                            200 to JSONObject()
                                .put("jobId", "job_t01")
                                .put("ok", true)
                                .put("status", st)
                                .put("queuedPosition", if (st == "QUEUED") 1 else 0)
                                .put("via", "adb_shell")
                                .put("exitCode", 0)
                                .put("output", "Success")
                                .put("sha256", expectedSha)
                                .put("bytesReceived", apkBytes.size)
                                .put("cleanedUp", true)
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }
            try {
                // Queue wait = 100ms, execution wait = 100ms.
                // Each poll advances clock by 40ms: 2 queued polls (80ms < 100ms) + 2 installing polls (80ms < 100ms) -> SUCCEEDED!
                // (Total 160ms > 100ms would have timed out if queue and execution shared one 100ms deadline.)
                val client = CarHelperClient(
                    pollIntervalMs = 1L,
                    maxQueueWaitDurationMs = 100L,
                    maxPollDurationMs = 100L,
                    sleepFn = { now.addAndGet(40L) },
                    clockMs = { now.get() }
                )
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = client.installApk(
                    rawHost = "127.0.0.1",
                    port = port,
                    pairing = pairing,
                    apkName = "t01.apk",
                    openStream = { ByteArrayInputStream(apkBytes) }
                )
                assertTrue("排队与执行分别计时时不应误超时", res.ok)
                assertEquals("SUCCESS", res.outcome)
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun t04_ipValidationChecksRawValueBeforeTrimAndUnbracket() {
        // Valid
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1"))
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("2409:8900:1234::1"))
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("[2409:8900:1234::1]"))

        // Reject single-side brackets
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("[2409:8900:1234::1"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("2409:8900:1234::1]"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("[192.168.43.1"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1]"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("[192.168.43.1]"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("[[2409::1]]"))

        // Reject leading/trailing control characters that trim() would have stripped
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("\n192.168.43.1"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1\n"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1\r"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("\t192.168.43.1"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1\u0000"))
    }
}
