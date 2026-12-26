package com.flymeauto.carhelper.server

import com.flymeauto.carhelper.adb.AdbKeysState
import com.flymeauto.carhelper.adb.AuthRevokedException
import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.adb.OverlaySetOutcome
import com.flymeauto.carhelper.adb.PermissionGrantOutcome
import com.flymeauto.carhelper.adb.PrivilegedOpResult
import com.flymeauto.carhelper.adb.RootServiceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class CarHelperHttpServerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Test
    fun enforcesPairingBearerAuth_andHandlesAllControlledEndpoints() {
        val installCount = AtomicInteger(0)
        var currentOverlay = "default"

        val authMgr = PairingAuthManager(File(tmp.root, "tokens.json"))
        val backend = object : CarHelperBackend {
            override fun getDeviceSummary() = CarDeviceSummary("Geely L6", "0123456789abcdef", "1.0.0", listOf("10.78.95.10"))
            override fun getAdbStatus() = LocalAdbShellStatus(
                rootServiceState = RootServiceState.CONNECTED,
                rootServiceUid = 0,
                adbConnected = true,
                tlsPort = 40707,
                hasPersistentKey = true,
                adbKeysState = AdbKeysState.INJECTED,
                adbShellUid = 0,
                stage = "已连接 (uid=0)"
            )
            override fun ensureAdbShell() = getAdbStatus()
            override fun listThirdPartyApps() = listOf(
                CarAppInfo("com.example.nav", "高德车机版", "7.5.0", 750L, 10123, true, currentOverlay)
            )
            override fun setOverlay(packageName: String, mode: String): OverlaySetOutcome {
                val before = currentOverlay
                currentOverlay = mode
                return OverlaySetOutcome(true, packageName, before, currentOverlay, true, "adb_shell", "ok")
            }
            override fun grantPermission(packageName: String, permission: String) =
                PermissionGrantOutcome(true, packageName, permission, true, "adb_shell", "ok")
            override fun installApkFile(stagedApkFile: File, checkAuthStillValid: () -> Boolean): PrivilegedOpResult {
                installCount.incrementAndGet()
                assertTrue(stagedApkFile.exists())
                return PrivilegedOpResult(true, "adb_shell", 0, "Success")
            }
        }

        val staging = File(tmp.root, "staging")
        CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = backend,
            stagingDir = staging,
            allowLoopback = true
        ).use { server ->
            server.start()
            val base = "http://127.0.0.1:${server.boundPort}"

            // 1. /health open without token and explicitly exposes ok == true
            val health = httpRequest("GET", "$base/api/v1/health")
            assertEquals(200, health.first)
            val healthJson = JSONObject(health.second)
            assertTrue(healthJson.getBoolean("ok"))
            assertEquals("l6helper", healthJson.getString("service"))

            // 2. /status blocked without token
            assertEquals(401, httpRequest("GET", "$base/api/v1/status").first)

            // 3. /pair with 6-digit code issues Bearer token
            val code = authMgr.getPairingCodeState().code
            val pairResp = httpRequest(
                "POST",
                "$base/api/v1/pair",
                body = JSONObject().put("code", code).put("deviceName", "TestPhone").toString().toByteArray()
            )
            assertEquals(200, pairResp.first)
            val token = JSONObject(pairResp.second).getString("token")
            assertEquals(64, token.length)

            // 4. /status with token succeeds
            val stResp = httpRequest("GET", "$base/api/v1/status", token = token)
            assertEquals(200, stResp.first)
            val stJson = JSONObject(stResp.second)
            assertEquals(40707, stJson.getJSONObject("adbShell").getInt("tlsPort"))
            assertEquals(0, stJson.getJSONObject("adbShell").getInt("uid"))

            // 5. /apps & /overlay/set
            val appsResp = httpRequest("GET", "$base/api/v1/apps", token = token)
            assertEquals(200, appsResp.first)
            assertEquals(1, JSONObject(appsResp.second).getJSONArray("apps").length())

            val setResp = httpRequest(
                "POST",
                "$base/api/v1/overlay/set",
                token = token,
                body = JSONObject().put("packageName", "com.example.nav").put("mode", "allow").toString().toByteArray()
            )
            assertEquals(200, setResp.first)
            assertEquals("allow", JSONObject(setResp.second).getString("afterMode"))

            // 6. /permission/grant
            val permResp = httpRequest(
                "POST",
                "$base/api/v1/permission/grant",
                token = token,
                body = JSONObject()
                    .put("packageName", "com.example.nav")
                    .put("permission", "android.permission.ACCESS_FINE_LOCATION")
                    .toString().toByteArray()
            )
            assertEquals(200, permResp.first)
            assertTrue(JSONObject(permResp.second).getBoolean("granted"))

            // 7. /install rejects SHA-256 mismatch without calling pm install
            val apkBytes = ByteArray(12_345) { (it % 251).toByte() }
            val legacy = httpRequest("POST", "$base/api/v1/install", token = token, body = apkBytes,
                extraHeaders = mapOf("X-Apk-Sha256" to sha256(apkBytes)))
            assertEquals(426, legacy.first)
            assertFalse(JSONObject(legacy.second).getBoolean("ok"))
            assertTrue(JSONObject(legacy.second).getString("error").contains("1.7.1"))
            assertEquals(0, installCount.get())

            val badInstall = httpRequest(
                "POST",
                "$base/api/v1/install",
                token = token,
                extraHeaders = mapOf("X-Async-Install" to "1", "X-Apk-Sha256" to "f".repeat(64), "X-Apk-Filename" to "bad.apk"),
                body = apkBytes
            )
            assertEquals(400, badInstall.first)
            assertEquals(0, installCount.get())

            // 8. /install accepts matching SHA-256, returns HTTP 202 with jobId, polls to SUCCEEDED and cleans up
            val goodInstall = httpRequest(
                "POST",
                "$base/api/v1/install",
                token = token,
                extraHeaders = mapOf(
                    "X-Apk-Sha256" to sha256(apkBytes),
                    "X-Async-Install" to "1",
                    "X-Apk-Filename" to "good.apk",
                    "X-Grant-All-Permissions" to "false"
                ),
                body = apkBytes
            )
            assertEquals(202, goodInstall.first)
            val enqueuedJson = JSONObject(goodInstall.second)
            val jobId = enqueuedJson.getString("jobId")
            assertTrue(jobId.startsWith("job_"))

            // Job query endpoint enforces Bearer auth
            assertEquals(401, httpRequest("GET", "$base/api/v1/install/jobs/$jobId").first)

            var jobJson: JSONObject? = null
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val poll = httpRequest("GET", "$base/api/v1/install/jobs/$jobId", token = token)
                assertEquals(200, poll.first)
                val obj = JSONObject(poll.second)
                val st = obj.getString("status")
                if (st == "SUCCEEDED" || st == "FAILED" || st == "UNCERTAIN") {
                    jobJson = obj
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("安装作业应在超时内达到终态", jobJson != null)
            assertEquals("SUCCEEDED", jobJson!!.getString("status"))
            assertEquals(1, installCount.get())
            assertTrue(jobJson.getBoolean("cleanedUp"))
            assertTrue(staging.listFiles().orEmpty().isEmpty())

            // 9. Revoking all immediately invalidates token
            authMgr.revokeAll()
            assertEquals(401, httpRequest("GET", "$base/api/v1/status", token = token).first)
            assertFalse(JSONObject(httpRequest("GET", "$base/api/v1/status", token = token).second).optBoolean("ok", false))
        }
    }

    private fun httpRequest(
        method: String,
        url: String,
        token: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 5000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", if (extraHeaders.containsKey("X-Apk-Sha256")) "application/vnd.android.package-archive" else "application/json")
            }
        }
        if (body != null) {
            conn.outputStream.use { it.write(body) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to resp
    }

    @Test
    fun s20_standaloneWriteEndpointsReturn401WhenRevokedBeforeWrite() {
        val authMgr = PairingAuthManager(File(tmp.root, "tokens_s20_writes.json"))
        val writeExecuted = AtomicInteger(0)

        val backend = object : CarHelperBackend {
            override fun getDeviceSummary() = CarDeviceSummary("Geely L6", "0123456789abcdef", "1.1.1", listOf("10.78.95.10"))
            override fun getAdbStatus() = LocalAdbShellStatus(adbConnected = true, adbShellUid = 0, stage = "ok")
            override fun ensureAdbShell() = getAdbStatus()
            override fun ensureAdbShell(checkAuthStillValid: () -> Boolean): LocalAdbShellStatus {
                // Simulate concurrent revoke before privileged write executes
                authMgr.revokeAll()
                if (!checkAuthStillValid()) throw AuthRevokedException("配对凭证已撤销，已停止初始化本机 ADB")
                writeExecuted.incrementAndGet()
                return getAdbStatus()
            }
            override fun listThirdPartyApps(): List<CarAppInfo> = emptyList()
            override fun setOverlay(packageName: String, mode: String) =
                OverlaySetOutcome(true, packageName, "default", mode, true, "adb_shell", "ok")
            override fun setOverlay(packageName: String, mode: String, checkAuthStillValid: () -> Boolean): OverlaySetOutcome {
                authMgr.revokeAll()
                if (!checkAuthStillValid()) throw AuthRevokedException("配对凭证已撤销，已停止悬浮窗设置")
                writeExecuted.incrementAndGet()
                return setOverlay(packageName, mode)
            }
            override fun grantPermission(packageName: String, permission: String) =
                PermissionGrantOutcome(true, packageName, permission, true, "adb_shell", "ok")
            override fun grantPermission(packageName: String, permission: String, checkAuthStillValid: () -> Boolean): PermissionGrantOutcome {
                authMgr.revokeAll()
                if (!checkAuthStillValid()) throw AuthRevokedException("配对凭证已撤销，已停止权限授予")
                writeExecuted.incrementAndGet()
                return grantPermission(packageName, permission)
            }
            override fun installApkFile(stagedApkFile: File, checkAuthStillValid: () -> Boolean) =
                PrivilegedOpResult(true, "adb_shell", 0, "Success")
        }

        CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = backend,
            stagingDir = tmp.newFolder("staging_s20_writes"),
            allowLoopback = true
        ).use { server ->
            server.start()
            val base = "http://127.0.0.1:${server.boundPort}"
            fun freshToken(): String {
                val code = authMgr.getPairingCodeState().code
                val resp = httpRequest(
                    "POST",
                    "$base/api/v1/pair",
                    body = JSONObject().put("code", code).put("deviceName", "Phone").toString().toByteArray()
                )
                assertEquals(200, resp.first)
                return JSONObject(resp.second).getString("token")
            }

            // 1. /api/v1/overlay/set
            val t1 = freshToken()
            val overlayResp = httpRequest(
                "POST",
                "$base/api/v1/overlay/set",
                token = t1,
                body = JSONObject().put("packageName", "com.example.nav").put("mode", "allow").toString().toByteArray()
            )
            assertEquals(401, overlayResp.first)

            // 2. /api/v1/permission/grant
            val t2 = freshToken()
            val grantResp = httpRequest(
                "POST",
                "$base/api/v1/permission/grant",
                token = t2,
                body = JSONObject()
                    .put("packageName", "com.example.nav")
                    .put("permission", "android.permission.ACCESS_FINE_LOCATION")
                    .toString().toByteArray()
            )
            assertEquals(401, grantResp.first)

            // 3. /api/v1/adb-shell/ensure
            val t3 = freshToken()
            val ensureResp = httpRequest(
                "POST",
                "$base/api/v1/adb-shell/ensure",
                token = t3,
                body = JSONObject().toString().toByteArray()
            )
            assertEquals(401, ensureResp.first)

            assertEquals("凭证撤销后独立写入接口绝不能执行写入", 0, writeExecuted.get())
        }
    }
}
