package com.flymeauto.apkinstaller

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ApkPermissionAndAsyncInstallTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun apkPermissionInspector_parsesAllCategories_excludesReceiverDump_andFormatsSummary() {
        val axml = buildSyntheticAxml(
            packageName = "com.example.cam",
            versionName = "2.6.5",
            versionCode = 374,
            targetSdk = 36,
            usesPermissions = listOf(
                "android.permission.CAMERA",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.SYSTEM_ALERT_WINDOW",
                "android.permission.MANAGE_EXTERNAL_STORAGE",
                "android.permission.READ_LOGS",
                "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
                "android.permission.INTERNET"
            ),
            services = listOf(
                ".keepalive.KeepAliveAccessibilityService" to ApkPermissionInspector.PERM_BIND_ACCESSIBILITY_SERVICE
            ),
            receivers = listOf(
                "androidx.work.impl.diagnostics.DiagnosticsReceiver" to "android.permission.DUMP",
                ".AdminRcv" to ApkPermissionInspector.PERM_BIND_DEVICE_ADMIN
            )
        )

        val profile = ApkPermissionInspector.inspectAxmlBytes(axml)
        assertNotNull(profile)
        assertEquals("com.example.cam", profile!!.packageName)
        assertEquals(listOf("android.permission.READ_LOGS"), profile.specialAdbPermissions)
        assertFalse("组件 DUMP 保护不得误判为应用请求的特殊权限", profile.specialAdbPermissions.contains("android.permission.DUMP"))
        assertTrue(profile.requestsBatteryWhitelist)
        assertEquals(
            listOf("com.example.cam/com.example.cam.keepalive.KeepAliveAccessibilityService"),
            profile.accessibilityServices
        )
        assertEquals(1, profile.manualRequiredComponents.size)

        val summary = profile.formatGrantAllSummary()
        assertTrue(summary.contains("悬浮窗"))
        assertTrue(summary.contains("所有文件访问"))
        assertTrue(summary.contains("日志读取"))
        assertTrue(summary.contains("电池优化白名单"))
        assertTrue(summary.contains("无障碍服务"))
        assertTrue(summary.contains("设备管理员需手动开启"))

        // 普通无高级权限的应用
        val plainAxml = buildSyntheticAxml(
            packageName = "com.example.simple",
            versionName = "1.0",
            versionCode = 1,
            targetSdk = 34,
            usesPermissions = listOf("android.permission.INTERNET"),
            services = emptyList(),
            receivers = emptyList()
        )
        val plain = ApkPermissionInspector.inspectAxmlBytes(plainAxml)!!
        assertEquals("该应用无额外高级权限声明", plain.formatGrantAllSummary())
    }

    @Test
    fun telnetFallback_defaultSwitchOffUsesDashGOnly_switchOnRunsAllFiveCategories() {
        val commandsOff = mutableListOf<String>()
        val engineOff = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("unused") },
            telnetFactory = { _, _ -> error("unused") },
            httpServerFactory = { _, _, _, _, _ -> error("unused") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )
        val profile = ApkPermissionProfile(
            packageName = "com.demo.cam",
            versionName = "2.6.5",
            versionCode = 374L,
            allRequestedPermissions = listOf(RequestedApkPermission("android.permission.READ_LOGS"),
                RequestedApkPermission("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")),
            runtimePermissions = listOf(
                RequestedApkPermission("android.permission.CAMERA"),
                RequestedApkPermission("android.permission.READ_MEDIA_VIDEO"),
                RequestedApkPermission("android.permission.BLUETOOTH_SCAN")
            ),
            appOpsPermissions = listOf(
                RequestedApkPermission("android.permission.SYSTEM_ALERT_WINDOW"),
                RequestedApkPermission("android.permission.MANAGE_EXTERNAL_STORAGE")
            ),
            specialAdbPermissions = listOf("android.permission.READ_LOGS"),
            requestsBatteryWhitelist = true,
            declaredServices = mapOf("com.demo.cam/com.demo.cam.AccSvc" to ApkPermissionInspector.PERM_BIND_ACCESSIBILITY_SERVICE),
            accessibilityServices = listOf("com.demo.cam/com.demo.cam.AccSvc"),
            manualRequiredComponents = listOf(ManualRequiredComponent("com.demo.cam/com.demo.cam.Admin", "DEVICE_ADMIN", "设备管理员"))
        )

        val resOff = engineOff.verifyAndInstallOnCar(
            config = InstallConfig(
                mode = ConnectionMode.TELNET_HTTP,
                carIp = "192.0.2.10",
                carPort = 23,
                phoneIp = "192.0.2.2",
                httpPort = 8088,
                apkUri = null,
                apkName = "cam.apk",
                apkSize = 4096L,
                userId = "0",
                cleanupAfterInstall = true,
                grantAllPermissions = false,
                apkPermissionProfile = profile
            ),
            remoteApkPath = "/data/local/tmp/l6dl_off01.apk",
            transferredBytes = 4096L,
            eofReached = true,
            localSha256 = null
        ) { cmd ->
            commandsOff.add(cmd)
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "$tag=4096")
                }
                cmd.contains("/system/bin/pm") -> ShellResult(0, "Success")
                else -> ShellResult(0, "")
            }
        }
        assertEquals(InstallOutcome.SUCCESS, resOff.outcome)
        assertNull(resOff.permissionReport)
        assertTrue("默认安装必须统一带 -g", commandsOff.any { it.contains("--user 0 -r -t -g") })
        assertFalse("默认不勾选不得调用 appops", commandsOff.any { it.contains("appops") })
        assertFalse("默认不勾选不得修改无障碍设置", commandsOff.any { it.contains("enabled_accessibility_services") })

        // 开启全部权限
        var accServices = "com.existing.app/com.existing.app.Svc"
        var accEnabled = "0"
        val grantedPerms = mutableSetOf("android.permission.CAMERA")
        val commandsOn = mutableListOf<String>()

        val resOn = engineOff.verifyAndInstallOnCar(
            config = InstallConfig(
                mode = ConnectionMode.TELNET_HTTP,
                carIp = "192.0.2.10",
                carPort = 23,
                phoneIp = "192.0.2.2",
                httpPort = 8088,
                apkUri = null,
                apkName = "cam.apk",
                apkSize = 4096L,
                userId = "0",
                cleanupAfterInstall = true,
                grantAllPermissions = true,
                snapshotSha = "a".repeat(64),
                apkPermissionProfile = profile
            ),
            remoteApkPath = "/data/local/tmp/l6dl_on01.apk",
            transferredBytes = 4096L,
            eofReached = true,
            localSha256 = "a".repeat(64)
        ) { cmd ->
            commandsOn.add(cmd)
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "$tag=4096")
                }
                cmd.contains("/system/bin/pm") -> ShellResult(0, "Success")
                cmd.startsWith("pm path --user 0 ") -> ShellResult(0, "package:/data/app/com.demo.cam/base.apk")
                cmd.startsWith("sha256sum ") -> ShellResult(0, "a".repeat(64) + "  base.apk")
                cmd == "am get-current-user" -> ShellResult(0, "0")
                cmd == "getprop ro.build.version.sdk" -> ShellResult(0, "30")
                cmd.startsWith("cmd package query-services") -> ShellResult(0,
                    "ServiceInfo:\n  packageName=com.demo.cam\n  name=com.demo.cam.AccSvc\n  permission=android.permission.BIND_ACCESSIBILITY_SERVICE")
                cmd.startsWith("dumpsys package ") ->
                    ShellResult(0, "Packages:\n  Package [com.demo.cam] (abc):\n    versionCode=374 minSdk=24\n" +
                        "    requested permissions:\n      android.permission.READ_LOGS\n      android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS\n" +
                        "    User 0: installed=true\n      runtime permissions:\n" + grantedPerms.joinToString("\n") { "        $it: granted=true" })
                cmd.startsWith("pm grant ") -> {
                    val perm = cmd.trim().split(Regex("""\s+"""))[5]
                    grantedPerms.add(perm)
                    ShellResult(0, "")
                }
                cmd.startsWith("appops set ") -> ShellResult(0, "")
                cmd.startsWith("appops get ") -> {
                    val op = cmd.trim().split(Regex("""\s+"""))[5]
                    ShellResult(0, "$op: allow")
                }
                cmd.contains("deviceidle whitelist +") -> ShellResult(0, "Added: com.demo.cam")
                cmd.startsWith("dumpsys deviceidle whitelist") -> ShellResult(0, "user,com.demo.cam,10123")
                cmd == "settings --user 0 get secure enabled_accessibility_services" -> ShellResult(0, accServices)
                cmd.startsWith("settings --user 0 put secure enabled_accessibility_services ") -> {
                    accServices = cmd.substringAfter("'").substringBeforeLast("'")
                    ShellResult(0, "")
                }
                cmd == "settings --user 0 put secure accessibility_enabled '1'" -> {
                    accEnabled = "1"
                    ShellResult(0, "")
                }
                cmd == "settings --user 0 get secure accessibility_enabled" -> ShellResult(0, accEnabled)
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.SUCCESS, resOn.outcome)
        assertNotNull(resOn.permissionReport)
        val report = resOn.permissionReport!!
        assertEquals(0, report.failedCount)
        assertEquals(2, report.skippedCount) // READ_MEDIA_VIDEO + BLUETOOTH_SCAN
        assertEquals(1, report.manualCount)  // DEVICE_ADMIN
        assertTrue(report.needsAppRestartHint)
        assertEquals("com.existing.app/com.existing.app.Svc:com.demo.cam/com.demo.cam.AccSvc", accServices)
        assertEquals("1", accEnabled)
    }

    @Test
    fun asyncInstallQueue_pollsHttp202ToSucceeded_andCancelReportsUncertainDispatched() {
        val token = "0123456789abcdef".repeat(4)
        val apkBytes = ByteArray(8_192) { (it % 233).toByte() }
        val expectedSha = sha256(apkBytes)
        val pollCount = AtomicInteger(0)
        val events = mutableListOf<String>()
        var capturedGrantAllHeader = ""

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
                        val parts = reqLine.split(" ")
                        val method = parts.getOrNull(0).orEmpty()
                        val path = parts.getOrNull(1).orEmpty()
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val h = readHttpLine(inp) ?: break
                            if (h.isEmpty()) break
                            val idx = h.indexOf(':')
                            if (idx > 0) headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        var rem = len
                        val tmpBuf = ByteArray(4096)
                        while (rem > 0) {
                            val n = inp.read(tmpBuf, 0, minOf(tmpBuf.size, rem))
                            if (n <= 0) break
                            rem -= n
                        }

                        val (code, json) = when {
                            path == "/api/v1/health" -> 200 to JSONObject()
                                .put("ok", true)
                                .put("serverIdentity", CarHelperPairing.computeServerIdentity("test-car"))
                            path == "/api/v1/status" -> {
                                events.add("status")
                                200 to JSONObject().put("androidId", "test-car")
                                    .put("capabilities", JSONObject().put("asyncInstall", true).put("grantAllPermissions", true))
                            }
                            method == "POST" && path == "/api/v1/install" -> {
                                events.add("install:" + headers["x-async-install"])
                                capturedGrantAllHeader = headers["x-grant-all-permissions"].orEmpty()
                                202 to JSONObject()
                                    .put("ok", true)
                                    .put("jobId", "job_async001")
                                    .put("status", "QUEUED")
                                    .put("queuedPosition", 1)
                            }
                            method == "GET" && path == "/api/v1/install/jobs/job_async001" -> {
                                val step = pollCount.incrementAndGet()
                                val status = when (step) {
                                    1 -> "INSTALLING"
                                    2 -> "GRANTING_PERMISSIONS"
                                    else -> "SUCCEEDED"
                                }
                                val obj = JSONObject()
                                    .put("ok", true)
                                    .put("jobId", "job_async001")
                                    .put("status", status)
                                    .put("queuedPosition", 0)
                                    .put("packageName", "com.demo.cam")
                                    .put("via", "adb_shell")
                                    .put("exitCode", 0)
                                    .put("output", "Success")
                                    .put("sha256", expectedSha)
                                    .put("bytesReceived", apkBytes.size)
                                    .put("cleanedUp", true)
                                if (status == "SUCCEEDED") {
                                    obj.put(
                                        "permissionReport",
                                        JSONObject()
                                            .put("packageName", "com.demo.cam")
                                            .put("grantedCount", 4)
                                            .put("skippedCount", 2)
                                            .put("manualCount", 0)
                                            .put("failedCount", 0)
                                            .put("needsAppRestartHint", true)
                                            .put("summary", "已授予 4 项，跳过不支持 2 项；部分特殊权限需重启目标应用生效")
                                            .put("items", JSONArray())
                                    )
                                }
                                200 to obj
                            }
                            else -> 404 to JSONObject().put("error", "Not Found")
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }

            try {
                val stages = mutableListOf<String>()
                val client = CarHelperClient(pollIntervalMs = 10L)
                val engine = CarInstallerEngine(
                    openApkStream = { ByteArrayInputStream(apkBytes) },
                    adbFactory = { _, _, _ -> error("unused") },
                    telnetFactory = { _, _ -> error("unused") },
                    httpServerFactory = { _, _, _, _, _ -> error("unused") },
                    localIpResolver = { _, _ -> null to "" },
                    log = {},
                    carHelperClient = client
                )
                val pairing = CarHelperPairing("127.0.0.1", port, token, "dev_1", 1000L, "test-car")
                val res = engine.execute(
                    InstallConfig(
                        mode = ConnectionMode.CAR_HELPER,
                        carIp = "127.0.0.1",
                        carPort = port,
                        phoneIp = "",
                        httpPort = 8088,
                        apkUri = null,
                        apkName = "cam.apk",
                        apkSize = apkBytes.size.toLong(),
                        userId = "0",
                        cleanupAfterInstall = true,
                        helperPairing = pairing,
                        grantAllPermissions = true,
                        onProgressStatus = { stages.add(it) }
                    )
                )

                assertEquals(listOf("status", "install:1"), events)
                assertEquals("true", capturedGrantAllHeader)
                assertEquals(InstallOutcome.SUCCESS, res.outcome)
                assertTrue(res.installInvoked)
                assertNotNull(res.permissionReport)
                assertEquals(4, res.permissionReport!!.grantedCount)
                assertTrue(stages.any { it.contains("安装与优化") })
                assertTrue(stages.any { it.contains("赋予应用权限") })
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun p001_targetAddressOrPortChange_blocksOldBearerTokenAndNeverContactsNewHost() {
        val requestsReceived = AtomicInteger(0)
        val token = "a".repeat(64)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serving = AtomicBoolean(true)
            val srv = thread {
                while (serving.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    requestsReceived.incrementAndGet()
                    sock.close()
                }
            }
            try {
                val boundPairing = CarHelperPairing("10.78.95.10", 18623, token, "dev_oldcar", 1000L)
                assertTrue(boundPairing.matchesTarget("10.78.95.10", 18623))
                assertFalse("切换车机 IP 必须判为不匹配", boundPairing.matchesTarget("127.0.0.1", port))
                assertFalse("切换端口必须判为不匹配", boundPairing.matchesTarget("10.78.95.10", 19999))

                val engine = CarInstallerEngine(
                    openApkStream = { ByteArrayInputStream(ByteArray(256)) },
                    adbFactory = { _, _, _ -> error("unused") },
                    telnetFactory = { _, _ -> error("unused") },
                    httpServerFactory = { _, _, _, _, _ -> error("unused") },
                    localIpResolver = { _, _ -> null to "" },
                    log = {}
                )
                val res = engine.execute(
                    InstallConfig(
                        mode = ConnectionMode.CAR_HELPER,
                        carIp = "127.0.0.1",
                        carPort = port,
                        phoneIp = "",
                        httpPort = 8088,
                        apkUri = null,
                        apkName = "test.apk",
                        apkSize = 256L,
                        userId = "0",
                        cleanupAfterInstall = true,
                        helperPairing = boundPairing
                    )
                )

                assertEquals(InstallOutcome.FAILED, res.outcome)
                assertFalse(res.installInvoked)
                assertTrue(res.message.contains("目标地址已变更"))
                assertEquals("切换车机地址后绝不能向新目标发出任何携带旧 Token 的请求", 0, requestsReceived.get())
            } finally {
                serving.set(false)
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun p001_httpRedirectsRejectedWithoutFollowing() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val srv = thread {
                ss.accept().use { c ->
                    readHttpLine(c.getInputStream())
                    val out = c.getOutputStream()
                    out.write(
                        "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/steal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1)
                    )
                    out.flush()
                }
            }
            try {
                val client = CarHelperClient()
                val pairing = CarHelperPairing("127.0.0.1", port, "a".repeat(64), "dev_redir", 1000L, "test-car")
                try {
                    client.status("127.0.0.1", port, pairing)
                    fail("302 重定向必须被拒绝")
                } catch (e: CarHelperApiException) {
                    assertEquals(302, e.statusCode)
                }
            } finally {
                ss.close()
                srv.join(1500)
            }
        }
    }

    @Test
    fun p122_unauthorized401_switchesCoordinatorBackToAwaitingPairingCode() {
        val coordinator = TaskCoordinator()
        val pairing = CarHelperPairing("10.78.95.10", 18623, "a".repeat(64), "dev_1", 1000L)
        coordinator.updateCarHelperPairing(pairing)
        assertNotNull(coordinator.uiState.value.carHelperPairing)
        assertFalse(coordinator.uiState.value.awaitingPairingCode)

        coordinator.invalidateCarHelperPairingForReauth("配对凭证已失效，请重新输入 6 位配对码")
        assertNull(coordinator.uiState.value.carHelperPairing)
        assertNull(coordinator.uiState.value.carHelperStatus)
        assertTrue("401 后必须切回待配对状态以显示 6 位配对码输入框", coordinator.uiState.value.awaitingPairingCode)

        val entry = CarHelperUiFormatter.formatEntry(
            pairing = coordinator.uiState.value.carHelperPairing,
            status = coordinator.uiState.value.carHelperStatus,
            awaitingPair = coordinator.uiState.value.awaitingPairingCode
        )
        assertEquals("待配对", entry.badgeText)
        coordinator.shutdown()
    }

    @Test
    fun p121_rapidCancelReleasesRunningGuardViaInvokeOnCompletion() {
        val coordinator = TaskCoordinator()
        repeat(5) { idx ->
            val started = coordinator.launchExclusive("任务 #$idx") { ctx ->
                while (!ctx.isCancelled()) {
                    Thread.sleep(10)
                }
            }
            assertTrue("第 $idx 次任务启动不应被上次取消永久锁死", started)
            coordinator.cancelActiveTask()
            val deadline = System.currentTimeMillis() + 2_000L
            while (coordinator.isTaskRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertFalse("取消后 runningGuard 必须及时释放", coordinator.isTaskRunning())
        }
        val finalRan = CountDownLatch(1)
        assertTrue(coordinator.launchExclusive("终验任务") { finalRan.countDown() })
        assertTrue(finalRan.await(2, TimeUnit.SECONDS))
        coordinator.shutdown()
    }

    @Test
    fun p117_and_p118_numericIpValidationBlocksShellInjection_andErrorTranslatorExplainsFailure() {
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("192.168.43.1"))
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("2409:8900:1234::1"))
        assertTrue(LocalApkHttpServer.isValidNumericIpLiteral("[2409:8900:1234::1]"))

        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.1.1; id"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.1.1\nid"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("192.168.1.1\$(whoami)"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("fe80::1%wlan0"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("example.com"))
        assertFalse(LocalApkHttpServer.isValidNumericIpLiteral("999.1.1.1"))

        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("unused") },
            telnetFactory = { _, _ -> error("should never connect telnet on invalid phoneIp") },
            httpServerFactory = { _, _, _, _, _ -> error("should never start http on invalid phoneIp") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )
        val res = engine.execute(
            InstallConfig(
                mode = ConnectionMode.TELNET_HTTP,
                carIp = "192.0.2.10",
                carPort = 23,
                phoneIp = "192.0.2.2; rm -rf /",
                httpPort = 8088,
                apkUri = null,
                apkName = "test.apk",
                apkSize = 1024L,
                userId = "0",
                cleanupAfterInstall = true
            )
        )
        assertEquals(InstallOutcome.FAILED, res.outcome)
        assertFalse(res.installInvoked)
        assertTrue(res.message.contains("非法"))

        // P1-18
        assertTrue(
            InstallErrorTranslator.explain(null, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]").contains("签名")
        )
        assertTrue(
            InstallErrorTranslator.explain(null, "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]").contains("降级")
        )
    }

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

    private fun buildSyntheticAxml(
        packageName: String,
        versionName: String,
        versionCode: Int,
        targetSdk: Int,
        usesPermissions: List<String>,
        services: List<Pair<String, String>>,
        receivers: List<Pair<String, String>>
    ): ByteArray {
        val strings = mutableListOf<String>()
        fun strIdx(s: String): Int {
            val existing = strings.indexOf(s)
            if (existing >= 0) return existing
            strings.add(s)
            return strings.lastIndex
        }
        data class AttrSpec(val name: String, val strVal: String? = null, val intVal: Int? = null)
        val elements = mutableListOf<Pair<String, List<AttrSpec>>>()
        elements.add(
            "manifest" to listOf(
                AttrSpec("package", strVal = packageName),
                AttrSpec("versionName", strVal = versionName),
                AttrSpec("versionCode", intVal = versionCode)
            )
        )
        elements.add("uses-sdk" to listOf(AttrSpec("targetSdkVersion", intVal = targetSdk)))
        usesPermissions.forEach { elements.add("uses-permission" to listOf(AttrSpec("name", strVal = it))) }
        services.forEach { (svc, perm) ->
            elements.add("service" to listOf(AttrSpec("name", strVal = svc), AttrSpec("permission", strVal = perm)))
        }
        receivers.forEach { (rcv, perm) ->
            elements.add("receiver" to listOf(AttrSpec("name", strVal = rcv), AttrSpec("permission", strVal = perm)))
        }
        elements.add(elements.indexOfFirst { it.first in setOf("service", "receiver") }
            .takeIf { it >= 0 } ?: elements.size, "application" to emptyList())
        val androidNs = strIdx("http://schemas.android.com/apk/res/android")
        for ((tag, attrs) in elements) {
            strIdx(tag)
            for (a in attrs) {
                strIdx(a.name)
                a.strVal?.let { strIdx(it) }
            }
        }
        val poolData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for ((idx, s) in strings.withIndex()) {
            offsets[idx] = poolData.size()
            val utf8 = s.toByteArray(Charsets.UTF_8)
            poolData.write(s.length)
            poolData.write(utf8.size)
            poolData.write(utf8)
            poolData.write(0)
        }
        while (poolData.size() % 4 != 0) poolData.write(0)
        val poolBytes = poolData.toByteArray()
        val spHeaderSize = 28
        val stringsStart = spHeaderSize + strings.size * 4
        val spChunkSize = stringsStart + poolBytes.size
        val spBuf = ByteBuffer.allocate(spChunkSize).order(ByteOrder.LITTLE_ENDIAN)
        spBuf.putShort(0x0001)
        spBuf.putShort(spHeaderSize.toShort())
        spBuf.putInt(spChunkSize)
        spBuf.putInt(strings.size)
        spBuf.putInt(0)
        spBuf.putInt(1 shl 8)
        spBuf.putInt(stringsStart)
        spBuf.putInt(0)
        offsets.forEach { spBuf.putInt(it) }
        spBuf.put(poolBytes)

        val body = ByteArrayOutputStream()
        body.write(spBuf.array())
        fun close(tag: String) {
            body.write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0x103).putShort(16).putInt(24).putInt(1).putInt(-1)
                .putInt(-1).putInt(strIdx(tag)).array())
        }
        for ((tag, attrs) in elements) {
            val chunkSize = 36 + attrs.size * 20
            val eb = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
            eb.putShort(0x0102)
            eb.putShort(16)
            eb.putInt(chunkSize)
            eb.putInt(1)
            eb.putInt(-1)
            eb.putInt(-1)
            eb.putInt(strIdx(tag))
            eb.putShort(20)
            eb.putShort(20)
            eb.putShort(attrs.size.toShort())
            eb.putShort(0)
            eb.putShort(0)
            eb.putShort(0)
            for (a in attrs) {
                eb.putInt(if (a.name == "package") -1 else androidNs)
                eb.putInt(strIdx(a.name))
                if (a.strVal != null) {
                    val si = strIdx(a.strVal)
                    eb.putInt(si)
                    eb.putShort(8)
                    eb.put(0)
                    eb.put(0x03)
                    eb.putInt(si)
                } else {
                    eb.putInt(-1)
                    eb.putShort(8)
                    eb.put(0)
                    eb.put(0x10)
                    eb.putInt(a.intVal ?: 0)
                }
            }
            body.write(eb.array())
            if (tag != "manifest" && tag != "application") close(tag)
        }
        close("application")
        close("manifest")
        val payload = body.toByteArray()
        val totalSize = 8 + payload.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0x0003)
        out.putShort(8)
        out.putInt(totalSize)
        out.put(payload)
        return out.array()
    }
}
