package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.LocalShellResult
import com.flymeauto.carhelper.root.RootServiceBridge
import com.flymeauto.carhelper.root.RootServiceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.flymeauto.carhelper.install.InstallJobManager
import com.flymeauto.carhelper.install.InstallJobStatus
import com.flymeauto.carhelper.install.EnqueueJobResult
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

class LocalTlsAdbShellEngineTest {

    @Test
    fun fullFlow_injectsAdbKeys_createsFreshTransportAfterRoot_retriesAcrossPortChange() {
        var enabledWireless = false
        var keyInjected = false
        var adbdRestarted = 0
        val portSeq = ArrayDeque(listOf(40701, 40702, null, 40703, 40703))
        var adbUid = 2000
        var overlayMode = "default"
        val createdCount = AtomicInteger(0)
        val disconnectedIds = mutableSetOf<Int>()
        var postRootConnectAttempt = 0

        val fakeBridge = fakeRootBridge(
            onEnable = { enabledWireless = true },
            onInject = { keyInjected = true },
            onRestart = { adbdRestarted++ }
        )

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                val id = createdCount.incrementAndGet()
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected(): Boolean = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        assertEquals("127.0.0.1", host)
                        if (!keyInjected) return false
                        if (adbUid == 0) {
                            postRootConnectAttempt++
                            // Simulate transient failure on first post-root attempt, succeed on second
                            if (postRootConnectAttempt == 1) {
                                throw IOException("transient TLS handshake reset")
                            }
                        }
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        return when {
                            command == "id -u" -> LocalShellResult(0, "$adbUid\r\n")
                            command == "am get-current-user" -> LocalShellResult(0, "0")
                            command.startsWith("appops get --user 0 com.demo.app") ->
                                LocalShellResult(0, "SYSTEM_ALERT_WINDOW: $overlayMode")
                            command.startsWith("appops set --user 0 com.demo.app SYSTEM_ALERT_WINDOW allow") -> {
                                overlayMode = "allow"
                                LocalShellResult(0, "")
                            }
                            else -> LocalShellResult(0, "")
                        }
                    }
                    override fun requestRoot(timeoutMs: Long): String {
                        adbUid = 0
                        connected = false
                        disconnectedIds.add(id)
                        return "restarting adbd as root"
                    }
                    override fun disconnect() {
                        connected = false
                        disconnectedIds.add(id)
                    }
                }
            },
            discoverTlsPort = { if (portSeq.isEmpty()) 40703 else portSeq.removeFirst() },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertTrue(enabledWireless)
        assertTrue(keyInjected)
        assertEquals(1, adbdRestarted)
        assertEquals(RootServiceState.CONNECTED, status.rootServiceState)
        assertEquals(AdbKeysState.INJECTED, status.adbKeysState)
        assertTrue(status.adbConnected)
        assertEquals(40703, status.tlsPort)
        assertEquals(0, status.adbShellUid)
        // Must create fresh transport instances across retries rather than reusing the same one
        assertTrue("Expected >= 4 fresh transport instances, got ${createdCount.get()}", createdCount.get() >= 4)
        // All prior instances before the final active one were disconnected
        assertTrue(disconnectedIds.contains(1))
        assertTrue(disconnectedIds.contains(2))
        assertTrue(disconnectedIds.contains(3))

        val overlayRes = engine.setOverlay("com.demo.app", "allow")
        assertTrue(overlayRes.ok)
        assertTrue(overlayRes.verified)
        assertEquals("adb_shell", overlayRes.via)
        assertEquals("default", overlayRes.beforeMode)
        assertEquals("allow", overlayRes.afterMode)
    }

    @Test
    fun postRootReconnect_succeedsWhenPortStaysSameWithFreshInstance() {
        var adbUid = 2000
        val createdCount = AtomicInteger(0)
        var postRootAttempts = 0
        val fakeBridge = fakeRootBridge()

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                val id = createdCount.incrementAndGet()
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        assertEquals(38975, port)
                        if (adbUid == 0) {
                            postRootAttempts++
                            if (postRootAttempts == 1) return false
                        }
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long) = LocalShellResult(0, adbUid.toString())
                    override fun requestRoot(timeoutMs: Long): String {
                        adbUid = 0
                        connected = false
                        return "restarting adbd as root"
                    }
                    override fun disconnect() {
                        connected = false
                    }
                }
            },
            discoverTlsPort = { 38975 },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertTrue(status.adbConnected)
        assertEquals(38975, status.tlsPort)
        assertEquals(0, status.adbShellUid)
        assertEquals(3, createdCount.get())
    }

    @Test
    fun postRootFallback_reinjectsAdbKeysAndRestartsAdbdAfterFiveFailedRetries() {
        var adbUid = 2000
        var injectCalls = 0
        var restartCalls = 0
        var rekeyDone = false
        val fakeBridge = fakeRootBridge(
            onInject = {
                injectCalls++
                rekeyDone = true
            },
            onRestart = { restartCalls++ }
        )

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        if (adbUid == 0 && !rekeyDone) return false
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long) = LocalShellResult(0, adbUid.toString())
                    override fun requestRoot(timeoutMs: Long): String {
                        adbUid = 0
                        connected = false
                        return "restarting adbd as root"
                    }
                    override fun disconnect() {
                        connected = false
                    }
                }
            },
            discoverTlsPort = { if (rekeyDone) 41999 else 38975 },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertTrue(status.adbConnected)
        assertEquals(0, status.adbShellUid)
        assertEquals(41999, status.tlsPort)
        assertEquals(1, injectCalls)
        assertEquals(1, restartCalls)
    }

    @Test
    fun fallsBackToControlledRootServiceWhenAdbTlsUnavailable_andParsesShellUid() {
        assertEquals(0, LocalTlsAdbShellEngine.parseShellUid("\u001B[0m0\r\n"))
        assertEquals(2000, LocalTlsAdbShellEngine.parseShellUid("2000\n"))
        assertEquals(null, LocalTlsAdbShellEngine.parseShellUid("error: closed"))

        var rootOverlayCalled = false
        val fakeBridge = fakeRootBridge(
            onSetOverlay = { _, mode ->
                rootOverlayCalled = true
                RootServiceResponse(
                    ok = true,
                    exitCode = 0,
                    data = mapOf(
                        "beforeRaw" to "SYSTEM_ALERT_WINDOW: default",
                        "afterRaw" to "SYSTEM_ALERT_WINDOW: $mode"
                    )
                )
            }
        )

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    override fun isConnected() = false
                    override fun connect(host: String, port: Int, timeoutMs: Long) = false
                    override fun shell(command: String, timeoutMs: Long) = error("disconnected")
                    override fun requestRoot(timeoutMs: Long) = error("disconnected")
                    override fun disconnect() = Unit
                }
            },
            discoverTlsPort = { null },
            sleepFn = {}
        )

        val status = engine.ensureConnected()
        assertFalse(status.adbConnected)
        assertEquals(RootServiceState.CONNECTED, status.rootServiceState)

        val overlay = engine.setOverlay("com.demo.app", "allow")
        assertTrue(rootOverlayCalled)
        assertTrue(overlay.ok)
        assertEquals("root_service_fallback", overlay.via)

        val install = engine.installManagedApk("/data/local/tmp/l6helper_test01.apk")
        assertTrue(install.ok)
        assertEquals("root_service_fallback", install.via)
    }

    @Test
    fun readShellOutput_stopsAtMarkerAndDoesNotWaitForPeerClose() {
        val payload = "0\n\n__l6rc_abcd1234_0\n".toByteArray(Charsets.UTF_8)
        var reads = 0
        val input = object : InputStream() {
            override fun read(): Int = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (reads == 1) {
                    System.arraycopy(payload, 0, b, off, payload.size)
                    return payload.size
                }
                throw IOException("Stream closed.")
            }
        }

        val raw = LibAdbTlsTransport.readShellOutput(input, "__l6rc_abcd1234_")

        assertEquals("0\n\n__l6rc_abcd1234_0\n", raw)
        // Must stop after reading the marker line instead of issuing a second read that
        // would hit libadb 3.1.1's CLSE race and throw IOException("Stream closed.").
        assertEquals(1, reads)
    }

    @Test
    fun readShellOutput_acceptsPeerCloseWhenMarkerAlreadyArrived() {
        val payload = "2000\n\n__l6rc_abcd1234_0".toByteArray(Charsets.UTF_8)
        var reads = 0
        val input = object : InputStream() {
            override fun read(): Int = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (reads == 1) {
                    System.arraycopy(payload, 0, b, off, payload.size)
                    return payload.size
                }
                throw IOException("Stream closed.")
            }
        }

        val raw = LibAdbTlsTransport.readShellOutput(input, "__l6rc_abcd1234_")

        assertEquals("2000\n\n__l6rc_abcd1234_0", raw)
        assertEquals(2, reads)
    }

    @Test
    fun streamClosedDuringUidCheck_doesNotSendRootOrRestartAdbd() {
        var requestRootCalls = 0
        var injectCalls = 0
        var restartCalls = 0
        var connectCalls = 0
        val fakeBridge = fakeRootBridge(
            onInject = { injectCalls++ },
            onRestart = { restartCalls++ }
        )
        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connectCalls++
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        throw IOException("Stream closed.")
                    }
                    override fun requestRoot(timeoutMs: Long): String {
                        requestRootCalls++
                        return ""
                    }
                    override fun disconnect() {
                        connected = false
                    }
                }
            },
            discoverTlsPort = { 38975 },
            sleepFn = {}
        )

        val status = engine.ensureConnected()

        assertFalse(status.adbConnected)
        assertEquals("Shell 读取失败", status.stage)
        assertTrue(status.lastError.orEmpty().contains("Stream closed"))
        assertEquals(0, requestRootCalls)
        // ensureConnected must not inject adb_keys / kill adbd on a shell EOF race.
        assertEquals(0, injectCalls)
        assertEquals(0, restartCalls)
        // 1 initial connection + 2 fresh reconnect verification attempts
        assertEquals(3, connectCalls)
    }

    @Test
    fun streamClosedOnceThenFreshReconnectSucceedsWithoutRootFlow() {
        val fakeBridge = fakeRootBridge()
        var requestRootCalls = 0
        val created = AtomicInteger(0)
        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                val id = created.incrementAndGet()
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        if (id == 1) throw IOException("Stream closed.")
                        return LocalShellResult(0, "0\n")
                    }
                    override fun requestRoot(timeoutMs: Long): String {
                        requestRootCalls++
                        return ""
                    }
                    override fun disconnect() {
                        connected = false
                    }
                }
            },
            discoverTlsPort = { 38975 },
            sleepFn = {}
        )

        val status = engine.ensureConnected()

        assertTrue(status.adbConnected)
        assertEquals(0, status.adbShellUid)
        assertEquals(0, requestRootCalls)
        assertEquals(2, created.get())
    }

    @Test
    fun p002_installCommandAvoidsInnerExit_parseMarkedShellResultRejectsMissingMarker() {
        val cmd = LocalTlsAdbShellEngine.buildAdbInstallCommand("/data/local/tmp/l6helper_abc.apk", removeAfter = true)
        assertTrue(cmd.contains("--user 0 -r -t -g"))
        assertTrue(cmd.contains("(exit \$__pm_rc)"))
        assertFalse("禁止在花括号内直接调用 exit 跳过外层 marker", cmd.contains("{ "))

        val ok = LibAdbTlsTransport.parseMarkedShellResult("Success\n\n__l6rc_11223344_0\n", "__l6rc_11223344_")
        assertEquals(0, ok.exitCode)
        assertEquals("Success", ok.output)

        val failRc = LibAdbTlsTransport.parseMarkedShellResult("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]\n\n__l6rc_11223344_1\n", "__l6rc_11223344_")
        assertEquals(1, failRc.exitCode)

        try {
            LibAdbTlsTransport.parseMarkedShellResult("Success without marker", "__l6rc_11223344_")
            fail("缺失完整 marker 帧时绝不能默认返回 rc=0")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("缺少完整退出码帧"))
        }
    }

    @Test
    fun revokeAfterStagingCopyPreventsAdbAndRootDispatch() {
        var authorized = true
        val commands = mutableListOf<String>()
        val rootInstallCalls = AtomicInteger(0)
        val fakeBridge = object : RootServiceBridge by fakeRootBridge() {
            override fun installApk(managedApkPath: String): RootServiceResponse {
                rootInstallCalls.incrementAndGet()
                return RootServiceResponse(ok = true, exitCode = 0, output = "Success")
            }
        }

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        commands.add(command)
                        return when {
                            command == "id -u" -> LocalShellResult(0, "0\n")
                            command.startsWith("cp ") -> LocalShellResult(0, "").also { authorized = false }
                            command.contains("/system/bin/pm") -> throw IOException("ADB shell 超时 (900000ms)")
                            else -> LocalShellResult(0, "")
                        }
                    }
                    override fun requestRoot(timeoutMs: Long) = ""
                    override fun disconnect() { connected = false }
                }
            },
            discoverTlsPort = { 41234 },
            sleepFn = {}
        )

        assertTrue(engine.ensureConnected().adbConnected)
        val result = engine.installManagedApk("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_big258.apk") { authorized }
        assertFalse(result.dispatched)
        assertFalse(result.ok)
        assertFalse(authorized)
        assertTrue(commands.any { it.startsWith("rm -f ") })
        assertFalse(commands.any { "/system/bin/pm" in it })
        assertEquals(0, rootInstallCalls.get())
    }

    @Test
    fun p002_dispatchedInstallTimeoutOrDisconnect_neverFallsBackToDuplicateRootInstall() {
        val rootInstallCalls = AtomicInteger(0)
        val fakeBridge = object : RootServiceBridge by fakeRootBridge() {
            override fun installApk(managedApkPath: String): RootServiceResponse {
                rootInstallCalls.incrementAndGet()
                return RootServiceResponse(ok = true, exitCode = 0, output = "Success")
            }
        }

        val engine = connectedEngine(fakeBridge) { throw IOException("ADB shell 超时 (900000ms)") }
        val res = engine.installManagedApk("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_big258.apk")
        assertFalse(res.ok)
        assertTrue(res.dispatched)
        assertTrue(res.uncertain)
        assertEquals("已派发 pm install 后超时绝不能回退 RootService 重复安装", 0, rootInstallCalls.get())
        assertEquals("安装超时待重连", engine.status().stage)
        assertFalse(engine.status().adbConnected)
        assertEquals(null, engine.status().adbShellUid)
    }

    @Test
    fun p002_preDispatchCopyFailure_fallsBackOnceToRootService() {
        val rootInstallCalls = AtomicInteger(0)
        val fakeBridge = object : RootServiceBridge by fakeRootBridge() {
            override fun installApk(managedApkPath: String): RootServiceResponse {
                rootInstallCalls.incrementAndGet()
                return RootServiceResponse(ok = true, exitCode = 0, output = "Success", data = mapOf("tmpCleanedUp" to "true"))
            }
        }

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        return when {
                            command == "id -u" -> LocalShellResult(0, "0\n")
                            command.startsWith("cp ") -> LocalShellResult(1, "cp: permission denied")
                            else -> LocalShellResult(0, "")
                        }
                    }
                    override fun requestRoot(timeoutMs: Long) = ""
                    override fun disconnect() { connected = false }
                }
            },
            discoverTlsPort = { 41234 },
            sleepFn = {}
        )

        assertTrue(engine.ensureConnected().adbConnected)
        val res = engine.installManagedApk("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_copyfail.apk")
        assertTrue(res.ok)
        assertEquals("root_service_fallback", res.via)
        assertEquals(1, rootInstallCalls.get())
    }

    @Test
    fun s09_disconnectAfterCopy_fallsBackOnceToRootService() {
        val rootInstallCalls = AtomicInteger(0)
        val fakeBridge = object : RootServiceBridge by fakeRootBridge() {
            override fun installApk(managedApkPath: String): RootServiceResponse {
                rootInstallCalls.incrementAndGet()
                return RootServiceResponse(ok = true, exitCode = 0, output = "Success", data = mapOf("tmpCleanedUp" to "true"))
            }
        }

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        return when {
                            command == "id -u" -> LocalShellResult(0, "0\n")
                            command.startsWith("cp ") -> { connected = false; LocalShellResult(0, "") }
                            else -> LocalShellResult(0, "")
                        }
                    }
                    override fun requestRoot(timeoutMs: Long) = ""
                    override fun disconnect() { connected = false }
                }
            },
            discoverTlsPort = { 41234 },
            sleepFn = {}
        )

        assertTrue(engine.ensureConnected().adbConnected)
        val res = engine.installManagedApk("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_copyfail.apk")
        assertFalse(engine.status().adbConnected)
        assertEquals(null, engine.status().adbShellUid)
        assertTrue(res.ok)
        assertEquals("root_service_fallback", res.via)
        assertEquals(1, rootInstallCalls.get())
    }

    @Test
    fun s08_rootFallbackUncertainAlwaysSetsMayStillBeRunningEvenIfFinishedTrue() {
        val fakeBridge = object : RootServiceBridge by fakeRootBridge() {
            override fun installApk(managedApkPath: String): RootServiceResponse = RootServiceResponse(
                ok = false,
                exitCode = 0,
                output = "",
                data = mapOf("dispatched" to "true", "finished" to "true", "tmpCleanedUp" to "true")
            )
        }
        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = { error("no adb") },
            discoverTlsPort = { null },
            sleepFn = {}
        )

        val res = engine.installManagedApk("/data/local/tmp/l6helper_uncertain.apk")
        assertFalse(res.ok)
        assertTrue(res.dispatched)
        assertTrue(res.uncertain)
        assertTrue("Root 兜底任何 UNCERTAIN 必须标记 mayStillBeRunning=true 冻结队列", res.mayStillBeRunning)
    }

    @Test
    fun s20_standaloneWritesAndRootInstallPropagateAuthRevocationCheck() {
        var capturedEpoch: Long? = null
        var capturedEpochFile: String? = null
        val rootSetOverlayCalls = AtomicInteger(0)
        val rootGrantCalls = AtomicInteger(0)
        val enableWirelessCalls = AtomicInteger(0)

        val fakeBridge = object : RootServiceBridge by fakeRootBridge(
            onEnable = { enableWirelessCalls.incrementAndGet() },
            onSetOverlay = { _, _ ->
                rootSetOverlayCalls.incrementAndGet()
                RootServiceResponse(true)
            }
        ) {
            override fun grantPermission(packageName: String, permission: String): RootServiceResponse {
                rootGrantCalls.incrementAndGet()
                return RootServiceResponse(true, data = mapOf("granted" to "true"))
            }

            override fun installApk(
                managedApkPath: String,
                expectedAuthEpoch: Long?,
                authEpochFilePath: String?
            ): RootServiceResponse {
                capturedEpoch = expectedAuthEpoch
                capturedEpochFile = authEpochFilePath
                return RootServiceResponse(
                    ok = false,
                    exitCode = 401,
                    data = mapOf("dispatched" to "false", "tmpCleanedUp" to "true", "revoked" to "true"),
                    error = "配对凭证已撤销"
                )
            }
        }

        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = { error("no adb") },
            discoverTlsPort = { null },
            sleepFn = {}
        )

        // 1. Root install forwards expectedAuthEpoch & authEpochFilePath, and revoked pre-dispatch is NOT uncertain
        val installRes = engine.installManagedApk(
            managedApkPath = "/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_s200.apk",
            expectedAuthEpoch = 7L,
            authEpochFilePath = "/data/user/0/com.flymeauto.carhelper/no_backup/paired_tokens.revocation_epoch",
            checkAuthStillValid = { true }
        )
        assertEquals(7L, capturedEpoch)
        assertEquals("/data/user/0/com.flymeauto.carhelper/no_backup/paired_tokens.revocation_epoch", capturedEpochFile)
        assertFalse(installRes.ok)
        assertFalse(installRes.dispatched)
        assertFalse(installRes.uncertain)
        assertTrue(installRes.tmpCleanedUp)

        // 2. Standalone writes abort with AuthRevokedException before hitting RootService when revoked
        try {
            engine.setOverlay("com.demo.app", "allow") { false }
            fail("撤销后 setOverlay 必须抛 AuthRevokedException")
        } catch (_: AuthRevokedException) {
        }
        assertEquals(0, rootSetOverlayCalls.get())

        try {
            engine.grantPermission("com.demo.app", "android.permission.CAMERA") { false }
            fail("撤销后 grantPermission 必须抛 AuthRevokedException")
        } catch (_: AuthRevokedException) {
        }
        assertEquals(0, rootGrantCalls.get())

        try {
            engine.ensureConnected { false }
            fail("撤销后 ensureConnected 必须抛 AuthRevokedException")
        } catch (_: AuthRevokedException) {
        }
        assertEquals(0, enableWirelessCalls.get())
    }

    private fun connectedEngine(
        fakeBridge: RootServiceBridge,
        disconnectAfterCopy: Boolean = false,
        install: () -> LocalShellResult
    ): LocalTlsAdbShellEngine {
        val engine = LocalTlsAdbShellEngine(
            rootBootstrapper = { fakeBridge.ping() },
            rootBridge = fakeBridge,
            pubKeyLineProvider = { "A".repeat(400) + " l6helper@adb" },
            hasPersistentKeyProvider = { true },
            transportFactory = {
                object : LocalAdbTransport {
                    private var connected = false
                    override fun isConnected() = connected
                    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
                        connected = true
                        return true
                    }
                    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
                        return when {
                            command == "id -u" -> LocalShellResult(0, "0\n")
                            command.startsWith("cp ") -> {
                                if (disconnectAfterCopy) connected = false
                                LocalShellResult(0, "")
                            }
                            command.contains("/system/bin/pm") -> install()
                            else -> LocalShellResult(0, "")
                        }
                    }
                    override fun requestRoot(timeoutMs: Long) = ""
                    override fun disconnect() { connected = false }
                }
            },
            discoverTlsPort = { 41234 },
            sleepFn = {}
        )

        assertTrue(engine.ensureConnected().adbConnected)
        return engine
    }

    @Test fun disconnectedCopyRevokedCannotClaimCleanup() {
        val engine = connectedEngine(fakeRootBridge(), true) { error("unexpected install") }
        val result = engine.installManagedApk("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_copy.apk") { false }
        assertFalse(result.dispatched)
        assertFalse(result.tmpCleanedUp)
    }

    @Test fun killedAdbInstallFreezesQueue() {
        val engine = connectedEngine(fakeRootBridge()) { LocalShellResult(137, "Killed") }
        InstallJobManager(
            installRunner = { _, _ -> engine.installManagedApk("/data/local/tmp/l6helper_killed.apk") },
            permissionGranter = { _, _ -> error("unexpected grant") }
        ).use { queue ->
            val file = java.io.File.createTempFile("killed", ".apk").apply { writeText("x") }
            val job = (queue.enqueue(file, file.name, "a".repeat(64), 1L, false, "test") as EnqueueJobResult.Accepted).job
            val deadline = System.nanoTime() + 3_000_000_000L
            while (queue.getJob(job.jobId)?.status?.isTerminal() != true && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(137, queue.getJob(job.jobId)?.exitCode)
            assertEquals(InstallJobStatus.UNCERTAIN, queue.getJob(job.jobId)?.status)
            assertTrue(queue.isUnresolvedBlocked())
            assertFalse(queue.canAcceptNewJob())
        }
    }

    private fun fakeRootBridge(
        onEnable: () -> Unit = {},
        onInject: () -> Unit = {},
        onRestart: () -> Unit = {},
        onSetOverlay: (String, String) -> RootServiceResponse = { _, _ -> RootServiceResponse(true) }
    ): RootServiceBridge = object : RootServiceBridge {
        override fun ping() = RootServiceResponse(true, data = mapOf("uid" to "0"))
        override fun enableWirelessAdb(): RootServiceResponse {
            onEnable()
            return RootServiceResponse(true, output = "adb_wifi_enabled=1")
        }
        override fun getTlsPortInfo() = RootServiceResponse(true)
        override fun injectAdbKey(pubkeyLine: String): RootServiceResponse {
            onInject()
            return RootServiceResponse(true, output = "injected")
        }
        override fun restartAdbd(): RootServiceResponse {
            onRestart()
            return RootServiceResponse(true)
        }
        override fun getDeviceInfo() = RootServiceResponse(true)
        override fun listThirdPartyPackages() = RootServiceResponse(true)
        override fun inspectOverlay(packageName: String) = RootServiceResponse(true)
        override fun setOverlay(packageName: String, mode: String) = onSetOverlay(packageName, mode)
        override fun grantPermission(packageName: String, permission: String) = RootServiceResponse(true)
        override fun installApk(managedApkPath: String) =
            RootServiceResponse(ok = true, exitCode = 0, output = "Success")
    }
}
