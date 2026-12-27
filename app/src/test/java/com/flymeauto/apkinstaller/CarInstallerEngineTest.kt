package com.flymeauto.apkinstaller

import okio.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class CarInstallerEngineTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun baseConfig(
        mode: ConnectionMode = ConnectionMode.TELNET_HTTP,
        apkSize: Long = 50L * 1024 * 1024,
        cleanup: Boolean = true
    ) = InstallConfig(
        mode = mode,
        carIp = "192.0.2.10",
        carPort = if (mode == ConnectionMode.ADB) 5555 else 23,
        phoneIp = "192.0.2.2",
        httpPort = 8088,
        apkUri = null,
        apkName = "test.apk",
        apkSize = apkSize,
        userId = "",
        cleanupAfterInstall = cleanup
    )

    private class FakeHttpServerHandle(
        private val recordProvider: () -> TargetTransferRecord?
    ) : HttpServerHandle {
        override val accessToken: String = "deadbeef1234567890abcdef12345678"
        override val boundAddressDescription: String = "192.0.2.2:8088"
        var started = false
        var closed = false
        var invalidated = false

        override fun start() {
            started = true
        }

        override fun buildTargetUrl(phoneHost: String): String =
            "http://$phoneHost:8088/dl/$accessToken/target.apk"

        override fun buildRedactedUrl(phoneHost: String): String =
            "http://$phoneHost:8088/dl/***/target.apk"

        override fun getTargetTransferRecord(): TargetTransferRecord? = recordProvider()

        override fun invalidateToken() {
            invalidated = true
        }

        override fun close() {
            invalidated = true
            closed = true
        }
    }

    private class FakeTelnetTransport(
        private val handler: (command: String, installCalls: AtomicInteger) -> ShellResult
    ) : TelnetTransport {
        val commands = mutableListOf<String>()
        val installCallCount = AtomicInteger(0)
        var closed = false

        override fun connect(onBanner: (String) -> Unit) {
            onBanner(":/ #")
        }

        override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult {
            commands.add(command)
            if (command.contains("/system/bin/pm")) {
                installCallCount.incrementAndGet()
            }
            return handler(command, installCallCount)
        }

        override fun close() {
            closed = true
        }
    }

    // ==================== 01: 传输失败不得进入安装 ====================

    @Test
    fun test01_downloadWrites30MBThenReturnsNonZero_neverInvokesInstall_andCleansUp() {
        val logs = mutableListOf<String>()
        val thirtyMb = 30L * 1024 * 1024
        val fakeHttp = FakeHttpServerHandle {
            TargetTransferRecord(
                bytesSent = thirtyMb,
                eofReached = false,
                sha256Hex = null,
                succeeded = false,
                cancelled = false,
                errorMessage = "对端断开"
            )
        }
        val fakeTelnet = FakeTelnetTransport { cmd, _ ->
            when {
                cmd.contains("curl") -> ShellResult(18, "curl: (18) transfer closed with remaining bytes to read")
                cmd.contains("rm -f") -> ShellResult(0, "")
                else -> ShellResult(0, "unexpected")
            }
        }

        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> fakeTelnet },
            httpServerFactory = { _, _, _, _, _ -> fakeHttp },
            localIpResolver = { _, _ -> "192.0.2.2" to "test" },
            log = { logs.add(it) }
        )

        val result = engine.execute(baseConfig(apkSize = 50L * 1024 * 1024))

        assertEquals(InstallOutcome.FAILED, result.outcome)
        assertEquals(InstallStage.TRANSFER, result.stage)
        assertFalse(result.installInvoked)
        assertEquals("下载失败后安装调用次数必须为 0", 0, fakeTelnet.installCallCount.get())
        assertTrue("HTTP 服务应在下载结束后立即关闭", fakeHttp.closed)
        assertTrue("失败后应尝试清理本次临时文件", result.cleanupAttempted)
        assertEquals(true, result.cleanupSucceeded)
        assertTrue("日志中不能泄露临时凭证", logs.none { it.contains(fakeHttp.accessToken) })
    }

    @Test
    fun test01_adbPushThrowsException_neverInvokesInstall() {
        val installCalls = AtomicInteger(0)
        val fakeAdb = object : AdbTransferClient {
            override fun push(source: Source, remotePath: String, mode: Int, lastModifiedMs: Long) {
                throw IOException("ADB sync broken pipe after 30MB")
            }

            override fun shell(command: String): ShellResult {
                if (command.contains("/system/bin/pm")) installCalls.incrementAndGet()
                return ShellResult(0, "")
            }

            override fun close() = Unit
        }

        val engine = CarInstallerEngine(
            openApkStream = { ByteArrayInputStream(ByteArray(1024)) },
            adbFactory = { _, _, _ -> fakeAdb },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val result = engine.execute(baseConfig(mode = ConnectionMode.ADB, apkSize = 1024))
        assertEquals(InstallOutcome.FAILED, result.outcome)
        assertEquals(InstallStage.TRANSFER, result.stage)
        assertFalse(result.installInvoked)
        assertEquals(0, installCalls.get())
    }

    // ==================== 02: 完整性校验（移除 100KB 门槛） ====================

    @Test
    fun test02_smallValidApkUnder100KB_passesVerificationAndInstalls() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() } // 16 KB (< 100 KB)
        val payloadSha = sha256(payload)
        val installCalls = AtomicInteger(0)

        val engine = CarInstallerEngine(
            openApkStream = { ByteArrayInputStream(payload) },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = payload.size.toLong()),
            remoteApkPath = "/data/local/tmp/l6dl_small01.apk",
            transferredBytes = payload.size.toLong(),
            eofReached = true,
            localSha256 = payloadSha
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=${payload.size}")
                }
                cmd.contains("sha256sum") -> {
                    val tag = Regex("""(l6sha_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=$payloadSha")
                }
                cmd.contains("/system/bin/pm") -> {
                    installCalls.incrementAndGet()
                    ShellResult(0, "Success")
                }
                cmd.contains("rm -f") -> ShellResult(0, "")
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.SUCCESS, result.outcome)
        assertTrue(result.installInvoked)
        assertEquals(1, installCalls.get())
    }

    @Test
    fun test02_truncatedLargeApk_abortsBeforeInstall() {
        val installCalls = AtomicInteger(0)
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val expectedSize = 50L * 1024 * 1024
        val truncatedRemote = 30L * 1024 * 1024
        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = expectedSize),
            remoteApkPath = "/data/local/tmp/l6dl_trunc01.apk",
            transferredBytes = expectedSize,
            eofReached = true,
            localSha256 = null
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=$truncatedRemote")
                }
                cmd.contains("/system/bin/pm") -> {
                    installCalls.incrementAndGet()
                    ShellResult(0, "Success")
                }
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.FAILED, result.outcome)
        assertEquals(InstallStage.VERIFY, result.stage)
        assertEquals(0, installCalls.get())
    }

    @Test
    fun test02_unknownSourceSize_withCleanEofAndMatchingRemote_succeeds() {
        val installCalls = AtomicInteger(0)
        val logs = mutableListOf<String>()
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = { logs.add(it) }
        )

        val actualBytes = 42_000L
        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = -1L), // SAF 大小未知
            remoteApkPath = "/data/local/tmp/l6dl_unk01.apk",
            transferredBytes = actualBytes,
            eofReached = true,
            localSha256 = "a".repeat(64)
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=$actualBytes")
                }
                cmd.contains("sha256sum") -> {
                    val tag = Regex("""(l6sha_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=UNAVAILABLE")
                }
                cmd.contains("/system/bin/pm") -> {
                    installCalls.incrementAndGet()
                    ShellResult(0, "Success")
                }
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.SUCCESS, result.outcome)
        assertEquals(1, installCalls.get())
        assertTrue(logs.any { it.contains("仅证明传输完整") })
    }

    @Test
    fun test02_zeroByteFile_abortsBeforeInstall() {
        val installCalls = AtomicInteger(0)
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = 0L),
            remoteApkPath = "/data/local/tmp/l6dl_zero01.apk",
            transferredBytes = 0L,
            eofReached = true,
            localSha256 = null
        ) { cmd ->
            if (cmd.contains("/system/bin/pm")) installCalls.incrementAndGet()
            ShellResult(0, "")
        }

        assertEquals(InstallOutcome.FAILED, result.outcome)
        assertEquals(InstallStage.VERIFY, result.stage)
        assertEquals(0, installCalls.get())
    }

    @Test
    fun test02_verifyCommandNonZeroWithNumbers_andNoisyTerminalEcho_rejected() {
        // 校验命令退出码非零，即便输出包含数字，也必须返回 null
        assertNull(
            CarInstallerEngine.parseStrictRemoteSize(
                ShellResult(1, "error 404: l6sz_abc123=999999"),
                "l6sz_abc123"
            )
        )
        // 混杂提示符数字与命令回显时，仅提取唯一精确哨兵值
        assertEquals(
            123456L,
            CarInstallerEngine.parseStrictRemoteSize(
                ShellResult(0, ":/ # 2026 error 500\nl6sz_abc123=123456\n:/ # 888"),
                "l6sz_abc123"
            )
        )
        // 缺少哨兵键（只有裸数字）也必须拒收
        assertNull(
            CarInstallerEngine.parseStrictRemoteSize(
                ShellResult(0, ":/ # 999999"),
                "l6sz_abc123"
            )
        )
    }

    @Test
    fun test02_sha256Mismatch_abortsBeforeInstall() {
        val installCalls = AtomicInteger(0)
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = 10_000L),
            remoteApkPath = "/data/local/tmp/l6dl_sha01.apk",
            transferredBytes = 10_000L,
            eofReached = true,
            localSha256 = "a".repeat(64)
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=10000")
                }
                cmd.contains("sha256sum") -> {
                    val tag = Regex("""(l6sha_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=${"b".repeat(64)}")
                }
                cmd.contains("/system/bin/pm") -> {
                    installCalls.incrementAndGet()
                    ShellResult(0, "Success")
                }
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.FAILED, result.outcome)
        assertEquals(InstallStage.VERIFY, result.stage)
        assertEquals(0, installCalls.get())
    }

    // ==================== 09: 临时路径隔离与断线保留 ====================

    @Test
    fun test09_eachTaskUsesDistinctIsolatedTempPath() {
        val paths = mutableListOf<String>()
        repeat(2) {
            val fakeHttp = FakeHttpServerHandle { null }
            val fakeTelnet = FakeTelnetTransport { _, _ -> ShellResult(1, "fail") }
            val engine = CarInstallerEngine(
                openApkStream = { null },
                adbFactory = { _, _, _ -> error("not used") },
                telnetFactory = { _, _ -> fakeTelnet },
                httpServerFactory = { _, _, _, _, _ -> fakeHttp },
                localIpResolver = { _, _ -> "192.0.2.2" to "test" },
                log = {}
            )
            val res = engine.execute(baseConfig())
            assertNotNull(res.remotePath)
            assertTrue(res.remotePath!!.startsWith("/data/local/tmp/l6dl_"))
            paths.add(res.remotePath!!)
        }
        assertNotEquals("两次任务不能复用同一个临时文件路径", paths[0], paths[1])
    }

    @Test
    fun test09_disconnectAfterInstallCommandSent_returnsUncertainAndRetainsTempFile() {
        val cleanupCalled = AtomicInteger(0)
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )

        val result = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = 4096L, cleanup = true),
            remoteApkPath = "/data/local/tmp/l6dl_disc01.apk",
            transferredBytes = 4096L,
            eofReached = true,
            localSha256 = null
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=4096")
                }
                cmd.contains("/system/bin/pm") -> throw EOFException("peer closed during pm install")
                cmd.contains("rm -f") -> {
                    cleanupCalled.incrementAndGet()
                    ShellResult(0, "")
                }
                else -> ShellResult(0, "")
            }
        }

        assertEquals(InstallOutcome.UNCERTAIN, result.outcome)
        assertTrue(result.installInvoked)
        assertFalse(result.cleanupAttempted)
        assertEquals("远端可能仍在安装时不得删除临时文件", 0, cleanupCalled.get())
    }

    // ==================== 10: 结果判定、清理分离、ADB 测试校验 ====================

    @Test
    fun test10_pmInstallVerdicts_andCleanupFailureReportedSeparately() {
        assertEquals(InstallOutcome.UNCERTAIN, CarInstallerEngine.evaluatePmInstallResult(ShellResult(137, "Killed")))
        // 明确 Failure 终态优先
        assertEquals(
            InstallOutcome.FAILED,
            CarInstallerEngine.evaluatePmInstallResult(ShellResult(1, "Success? Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"))
        )
        // 退出码 0 但无明确 Success/Failure -> 判为 UNCERTAIN
        assertEquals(
            InstallOutcome.UNCERTAIN,
            CarInstallerEngine.evaluatePmInstallResult(ShellResult(0, "pkg: /data/local/tmp/l6dl_1.apk"))
        )
        // 退出码 0 且明确返回 Success -> SUCCESS
        assertEquals(
            InstallOutcome.SUCCESS,
            CarInstallerEngine.evaluatePmInstallResult(ShellResult(0, "Success\n"))
        )

        // 安装成功但清理失败：安装结果仍为 SUCCESS，清理单独标记为 false
        val engine = CarInstallerEngine(
            openApkStream = { null },
            adbFactory = { _, _, _ -> error("not used") },
            telnetFactory = { _, _ -> error("not used") },
            httpServerFactory = { _, _, _, _, _ -> error("not used") },
            localIpResolver = { _, _ -> null to "" },
            log = {}
        )
        val res = engine.verifyAndInstallOnCar(
            config = baseConfig(apkSize = 2048L, cleanup = true),
            remoteApkPath = "/data/local/tmp/l6dl_cln01.apk",
            transferredBytes = 2048L,
            eofReached = true,
            localSha256 = null
        ) { cmd ->
            when {
                cmd.contains("wc -c") -> {
                    val tag = Regex("""(l6sz_[a-f0-9]+)=""", RegexOption.IGNORE_CASE).find(cmd)!!.groupValues[1]
                    ShellResult(0, "${tag}=2048")
                }
                cmd.contains("/system/bin/pm") -> ShellResult(0, "Success")
                cmd.contains("rm -f") -> ShellResult(1, "Permission denied")
                else -> ShellResult(0, "")
            }
        }
        assertEquals(InstallOutcome.SUCCESS, res.outcome)
        assertTrue(res.cleanupAttempted)
        assertEquals(false, res.cleanupSucceeded)

        // ADB 连接测试响应校验
        assertTrue(HotspotIpv6Scanner.verifyAdbTestResponse(0, "ADB_OK\nuid=2000(shell)"))
        assertFalse(HotspotIpv6Scanner.verifyAdbTestResponse(1, "ADB_OK\nuid=2000(shell)"))
        assertFalse(HotspotIpv6Scanner.verifyAdbTestResponse(0, ""))
        assertFalse(HotspotIpv6Scanner.verifyAdbTestResponse(0, "error: closed"))
    }
}
