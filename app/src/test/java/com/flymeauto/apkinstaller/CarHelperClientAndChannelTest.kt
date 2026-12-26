package com.flymeauto.apkinstaller

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class CarHelperClientAndChannelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun apkMetadataValidationAcceptsOnlyCarHelperPackage() {
        val valid = ApkMetadataInspector.validateCarHelperMeta(
            ApkPackageMeta("com.flymeauto.carhelper", "1.0.0", 1L, "car-helper-debug.apk", 2_000_000L)
        )
        assertTrue(valid is CarHelperApkValidation.Valid)

        val wrongPkg = ApkMetadataInspector.validateCarHelperMeta(
            ApkPackageMeta("com.other.app", "2.0.0", 2L, "other.apk", 1_000_000L)
        )
        assertTrue(wrongPkg is CarHelperApkValidation.Invalid)

        val missing = ApkMetadataInspector.validateCarHelperMeta(null)
        assertTrue(missing is CarHelperApkValidation.Invalid)
    }

    @Test
    fun carHelperStorePersistsAndClearsPairingInNoBackupFile() {
        val storeFile = File(tmp.root, CarHelperStore.FILE_NAME)
        val store = CarHelperStore(storeFile)
        assertNull(store.load())

        val token = "a".repeat(64)
        store.save(CarHelperPairing("10.78.95.10", 18623, token, "dev_1234", 1700000000L))
        val loaded = store.load()
        assertNotNull(loaded)
        assertEquals("10.78.95.10", loaded!!.host)
        assertEquals(18623, loaded.port)
        assertEquals(token, loaded.token)

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun overlayTargetChannelNameCoversAllThreeModes() {
        assertEquals("车机插件", OverlayTarget(ConnectionMode.CAR_HELPER, "10.78.95.10", 18623).channelName)
        assertEquals("Telnet", OverlayTarget(ConnectionMode.TELNET_HTTP, "10.78.95.10", 23).channelName)
        assertEquals("ADB", OverlayTarget(ConnectionMode.ADB, "10.78.95.10", 5555).channelName)
    }

    @Test
    fun carHelperClientAndEngineExecuteFullWorkflowAgainstMockServer() {
        val issuedToken = "0123456789abcdef".repeat(4)
        val apkBytes = ByteArray(18_000) { (it % 241).toByte() }
        val expectedSha = sha256(apkBytes)
        var receivedSha = ""
        var receivedBytes = 0

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val keepServing = AtomicBoolean(true)
            val serverThread = thread {
                while (keepServing.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sock.use { client ->
                        val inp = client.getInputStream()
                        val out = client.getOutputStream()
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
                        val bodyBuf = ByteArrayOutputStream()
                        var rem = len
                        val tmpBuf = ByteArray(4096)
                        while (rem > 0) {
                            val n = inp.read(tmpBuf, 0, minOf(tmpBuf.size, rem))
                            if (n <= 0) break
                            bodyBuf.write(tmpBuf, 0, n)
                            rem -= n
                        }
                        val bodyBytes = bodyBuf.toByteArray()

                        val (code, json) = when {
                            method == "GET" && path == "/api/v1/health" ->
                                200 to JSONObject().put("ok", true).put("serverIdentity", CarHelperPairing.computeServerIdentity("abc123")).put("service", "l6helper").put("protocolVersion", 1).put("pluginVersion", "1.0.0")

                            method == "POST" && path == "/api/v1/pair" ->
                                200 to JSONObject().put("androidId", "abc123").put("token", issuedToken).put("deviceId", "dev_01").put("protocolVersion", 1)

                            headers["authorization"] != "Bearer $issuedToken" ->
                                401 to JSONObject().put("error", "Unauthorized")

                            method == "GET" && path == "/api/v1/status" || (method == "POST" && path == "/api/v1/adb-shell/ensure") ->
                                200 to JSONObject()
                                    .put("capabilities", JSONObject().put("asyncInstall", true))
                                    .put("model", "Geely L6")
                                    .put("androidId", "abc123")
                                    .put("pluginVersion", "1.0.0")
                                    .put("port", port)
                                    .put("lanAddresses", JSONArray().put("10.78.95.10"))
                                    .put("pairedCount", 1)
                                    .put("rootService", JSONObject().put("state", "CONNECTED").put("uid", 0))
                                    .put(
                                        "adbShell",
                                        JSONObject()
                                            .put("connected", true)
                                            .put("tlsPort", 40707)
                                            .put("hasPersistentKey", true)
                                            .put("adbKeysState", "INJECTED")
                                            .put("uid", 0)
                                            .put("stage", "已连接 (uid=0)")
                                            .put("lastError", "")
                                    )

                            method == "GET" && path == "/api/v1/apps" ->
                                200 to JSONObject().put(
                                    "apps",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("packageName", "com.demo.music")
                                            .put("label", "音乐")
                                            .put("versionName", "3.1")
                                            .put("versionCode", 31)
                                            .put("uid", 10125)
                                            .put("declaresOverlay", true)
                                            .put("overlayMode", "default")
                                    )
                                )

                            method == "POST" && path == "/api/v1/overlay/set" ->
                                200 to JSONObject()
                                    .put("ok", true)
                                    .put("packageName", "com.demo.music")
                                    .put("beforeMode", "default")
                                    .put("afterMode", "allow")
                                    .put("verified", true)
                                    .put("via", "adb_shell")
                                    .put("message", "ok")

                            method == "POST" && path == "/api/v1/install" -> {
                                receivedSha = headers["x-apk-sha256"].orEmpty()
                                receivedBytes = bodyBytes.size
                                val actual = sha256(bodyBytes)
                                if (actual == receivedSha) {
                                    200 to JSONObject()
                                        .put("ok", true)
                                        .put("outcome", "SUCCESS")
                                        .put("exitCode", 0)
                                        .put("output", "Success")
                                        .put("via", "adb_shell")
                                        .put("sha256", actual)
                                        .put("bytesReceived", bodyBytes.size)
                                        .put("cleanedUp", true)
                                } else {
                                    400 to JSONObject().put("ok", false).put("error", "SHA mismatch")
                                }
                            }

                            else -> 404 to JSONObject().put("error", "Not Found")
                        }
                        val payload = json.toString().toByteArray(Charsets.UTF_8)
                        val respHeader = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        out.write(respHeader.toByteArray(Charsets.ISO_8859_1))
                        out.write(payload)
                        out.flush()
                    }
                }
            }

            try {
                val client = CarHelperClient()
                val health = client.health("127.0.0.1", port)
                assertEquals("l6helper", health.service)

                val pair = client.pair("127.0.0.1", port, "123456")
                assertEquals(issuedToken, pair.token)
                val pairing = CarHelperPairing("127.0.0.1", port, pair.token, pair.deviceId, 1000L, pair.androidId)

                val status = client.ensureAdbShell("127.0.0.1", port, pairing)
                assertTrue(status.adbConnected)
                assertEquals(40707, status.tlsPort)
                assertEquals(0, status.adbShellUid)

                val apps = client.listApps("127.0.0.1", port, pairing)
                assertEquals(1, apps.size)
                assertEquals("com.demo.music", apps[0].packageName)

                val overlay = client.setOverlay("127.0.0.1", port, pairing, "com.demo.music", allow = true)
                assertTrue(overlay.ok && overlay.verified)
                assertEquals("allow", overlay.afterMode)

                // Test CarInstallerEngine via ConnectionMode.CAR_HELPER
                val logs = mutableListOf<String>()
                val engine = CarInstallerEngine(
                    openApkStream = { ByteArrayInputStream(apkBytes) },
                    adbFactory = { _, _, _ -> error("not used") },
                    telnetFactory = { _, _ -> error("not used") },
                    httpServerFactory = { _, _, _, _, _ -> error("not used") },
                    localIpResolver = { _, _ -> null to "" },
                    log = { logs.add(it) },
                    carHelperClient = client
                )
                val installRes = engine.execute(
                    InstallConfig(
                        mode = ConnectionMode.CAR_HELPER,
                        carIp = "127.0.0.1",
                        carPort = port,
                        phoneIp = "",
                        httpPort = 8088,
                        apkUri = null,
                        apkName = "demo.apk",
                        apkSize = apkBytes.size.toLong(),
                        userId = "0",
                        cleanupAfterInstall = true,
                        helperPairing = pairing
                    )
                )
                assertEquals(InstallOutcome.SUCCESS, installRes.outcome)
                assertTrue(installRes.installInvoked)
                assertEquals(expectedSha, receivedSha)
                assertEquals(apkBytes.size, receivedBytes)
                assertTrue("日志中不能泄露 Bearer Token", logs.none { it.contains(issuedToken) })

                // Missing pairing rejected before network call
                val noPairingRes = engine.execute(
                    InstallConfig(
                        mode = ConnectionMode.CAR_HELPER,
                        carIp = "127.0.0.1",
                        carPort = port,
                        phoneIp = "",
                        httpPort = 8088,
                        apkUri = null,
                        apkName = "demo.apk",
                        apkSize = apkBytes.size.toLong(),
                        userId = "0",
                        cleanupAfterInstall = true,
                        helperPairing = null
                    )
                )
                assertEquals(InstallOutcome.FAILED, noPairingRes.outcome)
                assertFalse(noPairingRes.installInvoked)
            } finally {
                keepServing.set(false)
                ss.close()
                serverThread.join(1500)
            }
        }
    }

    private fun readHttpLine(inp: java.io.InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
