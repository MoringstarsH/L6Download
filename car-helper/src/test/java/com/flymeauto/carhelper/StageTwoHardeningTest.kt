package com.flymeauto.carhelper

import com.flymeauto.carhelper.adb.AdbKeysState
import com.flymeauto.carhelper.adb.AdbKeysUpdater
import com.flymeauto.carhelper.adb.AndroidAdbPubKeyEncoder
import com.flymeauto.carhelper.adb.LibAdbTlsTransport
import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.adb.OverlaySetOutcome
import com.flymeauto.carhelper.adb.PermissionGrantOutcome
import com.flymeauto.carhelper.adb.PrivilegedOpResult
import com.flymeauto.carhelper.adb.RootServiceState
import com.flymeauto.carhelper.install.ApkManifestInfo
import com.flymeauto.carhelper.install.AppPermissionGrantEngine
import com.flymeauto.carhelper.install.EnqueueJobResult
import com.flymeauto.carhelper.install.InstallJobManager
import com.flymeauto.carhelper.install.InstallJobStatus
import com.flymeauto.carhelper.install.PermissionGrantItem
import com.flymeauto.carhelper.install.PermissionGrantReport
import com.flymeauto.carhelper.install.PermissionGrantStatus
import com.flymeauto.carhelper.install.ReserveUploadResult
import com.flymeauto.carhelper.server.CarAppInfo
import com.flymeauto.carhelper.server.CarDeviceSummary
import com.flymeauto.carhelper.server.CarHelperBackend
import com.flymeauto.carhelper.server.CarHelperHttpServer
import com.flymeauto.carhelper.server.PairAttemptResult
import com.flymeauto.carhelper.server.PairingAuthManager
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
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StageTwoHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun makeBackend(
        androidId: String = "car_android_id_01",
        onInstall: (File) -> PrivilegedOpResult = { PrivilegedOpResult(true, "adb_shell", 0, "Success") },
        onGrantAll: (ApkManifestInfo) -> PermissionGrantReport = { m ->
            PermissionGrantReport(m.packageName, emptyList(), false, "ok")
        }
    ): CarHelperBackend = object : CarHelperBackend {
        override fun getDeviceSummary() = CarDeviceSummary("Geely L6", androidId, "1.1.1", listOf("10.78.95.10"))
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
        override fun listThirdPartyApps(): List<CarAppInfo> = emptyList()
        override fun setOverlay(packageName: String, mode: String) =
            OverlaySetOutcome(true, packageName, "default", mode, true, "adb_shell", "ok")
        override fun grantPermission(packageName: String, permission: String) =
            PermissionGrantOutcome(true, packageName, permission, true, "adb_shell", "ok")
        override fun installApkFile(stagedApkFile: File, checkAuthStillValid: () -> Boolean): PrivilegedOpResult = onInstall(stagedApkFile)
        override fun grantAllDeclaredPermissions(manifest: ApkManifestInfo, checkAuthStillValid: () -> Boolean): PermissionGrantReport = onGrantAll(manifest)
    }

    private fun pairToken(authMgr: PairingAuthManager): Pair<String, String> {
        val code = authMgr.getPairingCodeState().code
        val res = authMgr.attemptPair(code, "Phone", "127.0.0.1") as PairAttemptResult.Success
        return res.record.token to res.record.deviceId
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
            if (requestMethod == "POST" && this.url.path == "/api/v1/install") setRequestProperty("X-Async-Install", "1")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
                setRequestProperty(
                    "Content-Type",
                    if (extraHeaders.containsKey("X-Apk-Sha256")) "application/vnd.android.package-archive" else "application/json"
                )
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
    fun s10_atomicSlotAndDualSpaceReservationRejectsUnknownSpaceAndEnforcesInFlightQuota() {
        val staging = tmp.newFolder("staging_s10")
        InstallJobManager(
            installRunner = { _, _ -> PrivilegedOpResult(true, "adb_shell", 0, "Success") },
            permissionGranter = { _, _ -> error("unused") },
            maxPendingJobs = 2
        ).use { mgr ->
            // Unknown space (usableSpace <= 0) must be rejected with 507
            val unknown = mgr.tryReserveUpload(
                contentLength = 1024L,
                expectedSha256 = "a".repeat(64),
                stagingDir = staging,
                minFreeSpaceMarginBytes = 1024L,
                spaceProvider = { 0L }
            )
            assertTrue(unknown is ReserveUploadResult.Rejected)
            assertEquals(507, (unknown as ReserveUploadResult.Rejected).httpStatus)

            // Same partition requires 2 * (inFlight + contentLength) + margin
            // Usable = 10_000, margin = 2_000 -> available for 2x = 8_000 -> max total inFlight = 4_000
            val r1 = mgr.tryReserveUpload(
                contentLength = 3_000L,
                expectedSha256 = "a".repeat(64),
                stagingDir = staging,
                minFreeSpaceMarginBytes = 2_000L,
                spaceProvider = { 10_000L },
                samePartitionChecker = { _, _ -> true }
            )
            assertTrue(r1 is ReserveUploadResult.Reserved)

            // Second upload of 2_000 needs 2*(3000+2000)+2000 = 12_000 > 10_000 -> rejected 507
            val r2TooBig = mgr.tryReserveUpload(
                contentLength = 2_000L,
                expectedSha256 = "b".repeat(64),
                stagingDir = staging,
                minFreeSpaceMarginBytes = 2_000L,
                spaceProvider = { 10_000L },
                samePartitionChecker = { _, _ -> true }
            )
            assertTrue(r2TooBig is ReserveUploadResult.Rejected)
            assertEquals(507, (r2TooBig as ReserveUploadResult.Rejected).httpStatus)

            // Second upload of 1_000 fits (2*4000+2000 = 10000), consumes 2nd slot
            val r2Ok = mgr.tryReserveUpload(
                contentLength = 1_000L,
                expectedSha256 = "b".repeat(64),
                stagingDir = staging,
                minFreeSpaceMarginBytes = 2_000L,
                spaceProvider = { 10_000L },
                samePartitionChecker = { _, _ -> true }
            )
            assertTrue(r2Ok is ReserveUploadResult.Reserved)

            // Third concurrent upload exceeds maxPendingJobs=2 -> 429 before reading body
            val r3Full = mgr.tryReserveUpload(
                contentLength = 100L,
                expectedSha256 = "c".repeat(64),
                stagingDir = staging,
                minFreeSpaceMarginBytes = 0L,
                spaceProvider = { 100_000_000L }
            )
            assertTrue(r3Full is ReserveUploadResult.Rejected)
            assertEquals(429, (r3Full as ReserveUploadResult.Rejected).httpStatus)

            // Releasing reservation frees slot and quota
            mgr.releaseReservation((r1 as ReserveUploadResult.Reserved).reservation.reservationId)
            mgr.releaseReservation((r2Ok as ReserveUploadResult.Reserved).reservation.reservationId)
            assertEquals(0, mgr.activeReservationCount())
            assertTrue(mgr.canAcceptNewJob())
        }
    }

    @Test
    fun s11_workerExceptionWithUnknownTmpCleanupNeverClaimsCleanedUpTrue() {
        InstallJobManager(
            installRunner = { _, _ -> throw RuntimeException("unexpected crash after tmp copy") },
            permissionGranter = { _, _ -> error("unused") }
        ).use { mgr ->
            val f = tmp.newFile("l6helper_crash.apk").apply { writeBytes(ByteArray(32)) }
            val enq = mgr.enqueue(f, "crash.apk", "a".repeat(64), 32L, false, "P") as EnqueueJobResult.Accepted
            val snap = awaitTerminal(mgr, enq.job.jobId)
            assertEquals(InstallJobStatus.UNCERTAIN, snap.status)
            assertTrue(mgr.isUnresolvedBlocked())
            assertFalse(mgr.canAcceptNewJob())
            assertFalse("staged 文件应被真实删除", f.exists())
            assertFalse("installRunner 抛异常导致 tmp 清理状态未知时绝不能报 cleanedUp=true", snap.cleanedUp)
        }
    }

    @Test
    fun s12_sharedJobManagerSurvivesPortSwitch_preservesUncertainBlock_andCancelsQueuedOnClose() {
        val authMgr = PairingAuthManager(File(tmp.root, "tokens_s12.json"))
        val (token, _) = pairToken(authMgr)
        val staging = tmp.newFolder("staging_s12")
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        val sharedQueue = InstallJobManager(
            installRunner = { file, _ ->
                if (file.name.contains("uncertain") || enteredFirst.count > 0) {
                    enteredFirst.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    PrivilegedOpResult(false, "adb_shell", -1, "", uncertain = true, mayStillBeRunning = true, tmpCleanedUp = false)
                } else {
                    PrivilegedOpResult(true, "adb_shell", 0, "Success")
                }
            },
            permissionGranter = { _, _ -> error("unused") },
            isAuthValid = { pid, ep -> pid.isBlank() || authMgr.isPairingActive(pid, ep) }
        )

        val backend = makeBackend()
        val server1 = CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = backend,
            stagingDir = staging,
            installJobManager = sharedQueue,
            closeJobManagerOnClose = false,
            minFreeSpaceMarginBytes = 0L
        )
        server1.start()
        val apkBytes = ByteArray(1024) { 7 }
        val sha = sha256(apkBytes)
        val resp1 = httpRequest(
            "POST",
            "http://127.0.0.1:${server1.boundPort}/api/v1/install",
            token = token,
            extraHeaders = mapOf("X-Apk-Sha256" to sha, "X-Apk-Filename" to "first.apk"),
            body = apkBytes
        )
        assertEquals(202, resp1.first)
        val jobId1 = JSONObject(resp1.second).getString("jobId")
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))

        // Enqueue a 2nd job while 1st is running
        val resp2 = httpRequest(
            "POST",
            "http://127.0.0.1:${server1.boundPort}/api/v1/install",
            token = token,
            extraHeaders = mapOf("X-Apk-Sha256" to sha, "X-Apk-Filename" to "second.apk"),
            body = apkBytes
        )
        assertEquals(202, resp2.first)
        val jobId2 = JSONObject(resp2.second).getString("jobId")

        // Simulate port switch: close server1 (without closing sharedQueue) and open server2 on new port
        server1.close()
        val server2 = CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = backend,
            stagingDir = staging,
            installJobManager = sharedQueue,
            closeJobManagerOnClose = false,
            minFreeSpaceMarginBytes = 0L
        )
        server2.start()
        try {
            // Query job2 on new port — still tracked!
            val q2 = httpRequest("GET", "http://127.0.0.1:${server2.boundPort}/api/v1/install/jobs/$jobId2", token = token)
            assertEquals(200, q2.first)
            assertEquals("QUEUED", JSONObject(q2.second).getString("status"))

            // Cancel queued jobs (e.g. on service stop) -> cleans staging and keeps terminal receipt
            val cancelledCount = sharedQueue.cancelQueuedJobs("服务停止取消")
            assertEquals(1, cancelledCount)
            val q2After = httpRequest("GET", "http://127.0.0.1:${server2.boundPort}/api/v1/install/jobs/$jobId2", token = token)
            assertEquals(200, q2After.first)
            val q2Json = JSONObject(q2After.second)
            assertEquals("FAILED", q2Json.getString("status"))
            assertTrue(q2Json.getBoolean("cleanedUp"))

            // Release job1 -> UNCERTAIN -> blocks new uploads even on server2!
            releaseFirst.countDown()
            val snap1 = awaitTerminal(sharedQueue, jobId1)
            assertEquals(InstallJobStatus.UNCERTAIN, snap1.status)
            assertTrue(sharedQueue.isUnresolvedBlocked())

            val resp3 = httpRequest(
                "POST",
                "http://127.0.0.1:${server2.boundPort}/api/v1/install",
                token = token,
                extraHeaders = mapOf("X-Apk-Sha256" to sha, "X-Apk-Filename" to "third.apk"),
                body = apkBytes
            )
            assertEquals(503, resp3.first)
        } finally {
            server2.close()
            sharedQueue.close()
        }
    }

    @Test
    fun s13_s14_requestIdDedup_andCapabilitiesExposedInHealthAndStatus() {
        val authMgr = PairingAuthManager(File(tmp.root, "tokens_s13.json"))
        val (token, _) = pairToken(authMgr)
        val staging = tmp.newFolder("staging_s13")
        val installCount = AtomicInteger(0)

        CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = makeBackend(onInstall = {
                installCount.incrementAndGet()
                PrivilegedOpResult(true, "adb_shell", 0, "Success")
            }),
            stagingDir = staging,
            minFreeSpaceMarginBytes = 0L
        ).use { server ->
            server.start()
            val base = "http://127.0.0.1:${server.boundPort}"

            // S14: health and status expose apiVersion & capabilities & serverIdentity
            val healthJson = JSONObject(httpRequest("GET", "$base/api/v1/health").second)
            assertEquals(CarHelperHttpServer.API_VERSION, healthJson.getInt("apiVersion"))
            assertTrue(healthJson.getJSONObject("capabilities").getBoolean("asyncInstall"))
            assertTrue(healthJson.getJSONObject("capabilities").getBoolean("grantAllPermissions"))
            assertTrue(healthJson.getJSONObject("capabilities").getBoolean("requestDedup"))
            assertTrue(healthJson.getString("serverIdentity").isNotBlank())

            val statusJson = JSONObject(httpRequest("GET", "$base/api/v1/status", token = token).second)
            assertEquals(CarHelperHttpServer.API_VERSION, statusJson.getInt("apiVersion"))
            assertTrue(statusJson.getJSONObject("capabilities").getBoolean("asyncInstall"))
            assertEquals("car_android_id_01", statusJson.getString("androidId"))

            // S13: X-Install-Request-Id deduplicates duplicate POST
            val apkBytes = ByteArray(2048) { (it % 127).toByte() }
            val sha = sha256(apkBytes)
            val reqId = "req_dedup_test_001"

            val r1 = httpRequest(
                "POST",
                "$base/api/v1/install",
                token = token,
                extraHeaders = mapOf(
                    "X-Apk-Sha256" to sha,
                    "X-Apk-Filename" to "app.apk",
                    "X-Install-Request-Id" to reqId
                ),
                body = apkBytes
            )
            assertEquals(202, r1.first)
            val jobId1 = JSONObject(r1.second).getString("jobId")

            val r2 = httpRequest(
                "POST",
                "$base/api/v1/install",
                token = token,
                extraHeaders = mapOf(
                    "X-Apk-Sha256" to sha,
                    "X-Apk-Filename" to "app.apk",
                    "X-Install-Request-Id" to reqId
                ),
                body = apkBytes
            )
            assertEquals(202, r2.first)
            assertEquals(jobId1, JSONObject(r2.second).getString("jobId"))

            // Lookup by requestId returns the same job
            val byReq = httpRequest("GET", "$base/api/v1/install/requests/$reqId", token = token)
            assertEquals(200, byReq.first)
            assertEquals(jobId1, JSONObject(byReq.second).getString("jobId"))

            // Same requestId with different SHA -> 409 Conflict
            val otherBytes = ByteArray(2048) { 9 }
            val conflict = httpRequest(
                "POST",
                "$base/api/v1/install",
                token = token,
                extraHeaders = mapOf(
                    "X-Apk-Sha256" to sha256(otherBytes),
                    "X-Apk-Filename" to "other.apk",
                    "X-Install-Request-Id" to reqId
                ),
                body = otherBytes
            )
            assertEquals(409, conflict.first)

            // Wait briefly for job1 to finish and assert install ran only once
            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline) {
                val j = JSONObject(httpRequest("GET", "$base/api/v1/install/jobs/$jobId1", token = token).second)
                if (j.getString("status") == "SUCCEEDED") break
                Thread.sleep(20)
            }
            assertEquals(1, installCount.get())
        }
    }

    @Test
    fun s19_adbKeysUpdaterRejectsAtomicMoveFallback_checksPermExitCodes_andPruneFailures() {
        val target = File(tmp.root, "adb_keys_s19")
        val otherKey1 = "AAAAB3OtherKeyOne1234567890 user1@host"
        val otherKey2 = "AAAAB3OtherKeyTwo1234567890 user2@host"
        target.writeText("$otherKey1\n$otherKey2\n", Charsets.UTF_8)
        val originalText = target.readText()

        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val validKey = AndroidAdbPubKeyEncoder.encodeLine(kpg.generateKeyPair().public as RSAPublicKey, AdbKeysUpdater.KEY_COMMENT)

        // 1. AtomicMoveNotSupportedException must NOT degrade to normal move
        val failAtomic = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = validKey,
            timestampMs = 1001L,
            applyPermissions = {},
            atomicReplacer = { _, _ -> throw AtomicMoveNotSupportedException("a", "b", "unsupported") }
        )
        assertFalse(failAtomic.succeeded)
        assertEquals(originalText, target.readText())

        // 2. Non-zero exit code from chmod/chown/restorecon fails and preserves original
        val failPerm = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = validKey,
            timestampMs = 1002L,
            applyPermissions = { f ->
                AdbKeysUpdater.applyStrictPermissions(f) { cmd ->
                    if (cmd.first().endsWith("restorecon")) 1 to "selinux error" else 0 to ""
                }
            }
        )
        assertFalse(failPerm.succeeded)
        assertEquals(originalText, target.readText())

        // 3. Failed backup prune throws IOException instead of silently swallowing
        val pruneDir = tmp.newFolder("prune_fail")
        for (i in 1..6) {
            File(pruneDir, "adb_keys.bak.${1000 + i}").writeText("bak$i")
        }
        try {
            AdbKeysUpdater.pruneOldBackups(pruneDir, "adb_keys", maxBackups = 5, deleter = { false })
            fail("超额备份删除失败必须抛异常")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("超额备份删除失败"))
        }

        // 4. Successful update preserves all other keys and verifies backup count <= 5
        val okRes = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = validKey,
            timestampMs = 1003L,
            applyPermissions = {}
        )
        assertTrue(okRes.succeeded)
        val lines = target.readLines().filter { it.isNotBlank() }
        assertEquals(listOf(otherKey1, otherKey2, validKey), lines)
    }

    @Test
    fun s20_revocationEpochCancelsQueuedBeforeDispatchAndSkipsGrantAfterInstall() {
        val authMgr = PairingAuthManager(File(tmp.root, "tokens_s20.json"))
        val (token, pairingId) = pairToken(authMgr)
        val epochBefore = authMgr.currentRevocationEpoch()
        assertTrue(authMgr.isPairingActive(pairingId, epochBefore))

        val installCalls = AtomicInteger(0)
        val grantCalls = AtomicInteger(0)
        val enteredInstall = CountDownLatch(1)
        val releaseInstall = CountDownLatch(1)

        InstallJobManager(
            installRunner = { _, _ ->
                installCalls.incrementAndGet()
                enteredInstall.countDown()
                releaseInstall.await(3, TimeUnit.SECONDS)
                PrivilegedOpResult(true, "adb_shell", 0, "Success")
            },
            permissionGranter = { _, _ ->
                grantCalls.incrementAndGet()
                PermissionGrantReport("com.demo", emptyList(), false, "ok")
            },
            manifestParser = { ApkManifestInfo("com.demo", "1.0", 1L) },
            isAuthValid = { pid, ep -> authMgr.isPairingActive(pid, ep) }
        ).use { mgr ->
            val f1 = tmp.newFile("l6helper_s20_1.apk").apply { writeBytes(ByteArray(32)) }
            val f2 = tmp.newFile("l6helper_s20_2.apk").apply { writeBytes(ByteArray(32)) }

            val j1 = (mgr.enqueue(f1, "a.apk", "a".repeat(64), 32L, true, "P", pairingId, epochBefore) as EnqueueJobResult.Accepted).job.jobId
            assertTrue(enteredInstall.await(2, TimeUnit.SECONDS))
            val j2 = (mgr.enqueue(f2, "b.apk", "b".repeat(64), 32L, false, "P", pairingId, epochBefore) as EnqueueJobResult.Accepted).job.jobId

            // Revoke all pairings while job1 is installing and job2 is queued!
            authMgr.revokeAll()
            assertEquals(epochBefore + 1, authMgr.currentRevocationEpoch())
            assertFalse(authMgr.isPairingActive(pairingId, epochBefore))

            releaseInstall.countDown()

            val snap1 = awaitTerminal(mgr, j1)
            val snap2 = awaitTerminal(mgr, j2)

            // Job 1 finished pm install, MUST skip advanced grant due to revocation!
            assertEquals(InstallJobStatus.SUCCEEDED, snap1.status)
            assertEquals(0, grantCalls.get())
            assertNotNull(snap1.permissionReport)
            assertTrue(snap1.permissionReport!!.summary.contains("配对凭证已撤销"))

            // Job 2 MUST be cancelled before dispatch and cleaned up!
            assertEquals(InstallJobStatus.FAILED, snap2.status)
            assertTrue(snap2.message.contains("撤销"))
            assertTrue(snap2.cleanedUp)
            assertFalse(f2.exists())
            assertEquals(1, installCalls.get())
        }
    }

    @Test
    fun s21_permissionGrantEndpointAndEnginePolicyRejectDestructiveAndUndeclaredPerms() {
        assertFalse(AppPermissionGrantEngine.isPermissionAllowedByPolicy("android.permission.INSTALL_PACKAGES"))
        assertFalse(AppPermissionGrantEngine.isPermissionAllowedByPolicy("android.permission.REBOOT"))
        assertFalse(AppPermissionGrantEngine.isPermissionAllowedByPolicy("android.permission.CUSTOM_RANDOM"))
        assertTrue(AppPermissionGrantEngine.isPermissionAllowedByPolicy("android.permission.CAMERA"))
        assertTrue(AppPermissionGrantEngine.isPermissionAllowedByPolicy("android.permission.READ_LOGS"))

        // Non-user 0 rejected
        assertNotNull(
            AppPermissionGrantEngine.validateSinglePermissionGrant(
                permission = "android.permission.CAMERA",
                currentUser = "10",
                declaredPermissions = setOf("android.permission.CAMERA")
            )
        )
        // Undeclared permission rejected
        assertNotNull(
            AppPermissionGrantEngine.validateSinglePermissionGrant(
                permission = "android.permission.READ_LOGS",
                currentUser = "0",
                declaredPermissions = setOf("android.permission.CAMERA")
            )
        )
        // Declared + user 0 + whitelisted -> null (allowed)
        assertNull(
            AppPermissionGrantEngine.validateSinglePermissionGrant(
                permission = "android.permission.READ_LOGS",
                currentUser = "0",
                declaredPermissions = setOf("android.permission.READ_LOGS")
            )
        )

        // HTTP endpoint rejects off-policy permission with 403 before touching backend
        val authMgr = PairingAuthManager(File(tmp.root, "tokens_s21.json"))
        val (token, _) = pairToken(authMgr)
        CarHelperHttpServer(
            port = 0,
            authManager = authMgr,
            backend = makeBackend(),
            stagingDir = tmp.newFolder("staging_s21")
        ).use { server ->
            server.start()
            val resp = httpRequest(
                "POST",
                "http://127.0.0.1:${server.boundPort}/api/v1/permission/grant",
                token = token,
                body = JSONObject()
                    .put("packageName", "com.demo.app")
                    .put("permission", "android.permission.INSTALL_PACKAGES")
                    .toString().toByteArray()
            )
            assertEquals(403, resp.first)
            assertFalse(JSONObject(resp.second).getBoolean("granted"))
        }
    }

    @Test
    fun s22_incrementalMarkerScanIsBoundedAndLinear_andHistoryRespectsByteCap() {
        val marker = "__l6rc_fast1234_"
        val bigNoise = "X".repeat(1_200_000) + "\nDIAG_TAIL_LINE\n\n${marker}0\n"
        val raw = LibAdbTlsTransport.readShellOutput(
            ByteArrayInputStream(bigNoise.toByteArray(Charsets.UTF_8)),
            marker = marker,
            maxBytes = 4096
        )
        assertTrue(raw.contains("输出已截断"))
        assertTrue(raw.contains("DIAG_TAIL_LINE"))
        val parsed = LibAdbTlsTransport.parseMarkedShellResult(raw, marker)
        assertEquals(0, parsed.exitCode)
        assertTrue(parsed.output.contains("DIAG_TAIL_LINE"))
        assertTrue(parsed.output.length <= 4200)

        // Bounded permission report items
        val manyItems = (1..200).map {
            PermissionGrantItem("perm_$it", "RUNTIME", PermissionGrantStatus.GRANTED, "d".repeat(400))
        }
        val bounded = AppPermissionGrantEngine.boundReportItems(manyItems)
        assertEquals(AppPermissionGrantEngine.MAX_REPORT_ITEMS, bounded.size)
        assertTrue(bounded.all { it.detail.length <= AppPermissionGrantEngine.MAX_ITEM_DETAIL_CHARS })

        // Bounded history total bytes
        InstallJobManager(
            installRunner = { _, _ -> PrivilegedOpResult(true, "adb_shell", 0, "Y".repeat(12_000)) },
            permissionGranter = { _, _ -> error("unused") },
            maxHistorySize = 30,
            maxHistoryTotalBytes = 30_000
        ).use { mgr ->
            val ids = mutableListOf<String>()
            repeat(6) { i ->
                val f = tmp.newFile("l6helper_hist_$i.apk").apply { writeBytes(ByteArray(16)) }
                val id = (mgr.enqueue(f, "h$i.apk", "a".repeat(64), 16L, false, "P") as EnqueueJobResult.Accepted).job.jobId
                ids.add(id)
                awaitTerminal(mgr, id)
            }
            // Oldest jobs evicted due to total byte cap even though count (6) < maxHistorySize (30)
            assertNull("超总字节上限时最早的终态历史应被淘汰", mgr.getJob(ids.first()))
            assertNotNull("最新的历史应保留", mgr.getJob(ids.last()))
        }
    }

    @Test
    fun t01_strictFifoOrderAndDynamicQueuedPositionUpdates() {
        val executedOrder = CopyOnWriteArrayList<String>()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)

        InstallJobManager(
            installRunner = { f, _ ->
                executedOrder.add(f.name)
                if (f.name.contains("1")) {
                    firstEntered.countDown()
                    releaseFirst.await(3, TimeUnit.SECONDS)
                } else if (f.name.contains("2")) {
                    secondEntered.countDown()
                    releaseSecond.await(3, TimeUnit.SECONDS)
                }
                PrivilegedOpResult(true, "adb_shell", 0, "Success")
            },
            permissionGranter = { _, _ -> error("unused") }
        ).use { mgr ->
            val f1 = tmp.newFile("l6helper_fifo_1.apk").apply { writeBytes(ByteArray(16)) }
            val f2 = tmp.newFile("l6helper_fifo_2.apk").apply { writeBytes(ByteArray(16)) }
            val f3 = tmp.newFile("l6helper_fifo_3.apk").apply { writeBytes(ByteArray(16)) }

            val j1 = (mgr.enqueue(f1, "1.apk", "a".repeat(64), 16L, false, "P") as EnqueueJobResult.Accepted).job.jobId
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            val j2 = (mgr.enqueue(f2, "2.apk", "b".repeat(64), 16L, false, "P") as EnqueueJobResult.Accepted).job.jobId
            val j3 = (mgr.enqueue(f3, "3.apk", "c".repeat(64), 16L, false, "P") as EnqueueJobResult.Accepted).job.jobId

            assertEquals(1, mgr.getJob(j2)!!.queuedPosition)
            assertEquals(2, mgr.getJob(j3)!!.queuedPosition)

            releaseFirst.countDown()
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            // Dynamic queuedPosition updated for job 3 from 2 -> 1!
            assertEquals(1, mgr.getJob(j3)!!.queuedPosition)

            releaseSecond.countDown()
            awaitTerminal(mgr, j1)
            awaitTerminal(mgr, j2)
            awaitTerminal(mgr, j3)
            assertEquals(listOf("l6helper_fifo_1.apk", "l6helper_fifo_2.apk", "l6helper_fifo_3.apk"), executedOrder)
        }
    }

    private fun awaitTerminal(manager: InstallJobManager, jobId: String): com.flymeauto.carhelper.install.InstallJobSnapshot {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val snap = manager.getJob(jobId)
            if (snap != null && snap.status.isTerminal()) return snap
            Thread.sleep(20)
        }
        error("Job $jobId did not reach terminal state")
    }
}
