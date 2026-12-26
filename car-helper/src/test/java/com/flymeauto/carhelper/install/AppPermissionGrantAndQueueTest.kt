package com.flymeauto.carhelper.install

import com.flymeauto.carhelper.adb.PrivilegedOpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppPermissionGrantAndQueueTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun grantAllDeclared_coversAllFiveCategories_skipsApi31PlusOnAndroid11_preservesAccessibility_andBlocksHighRisk() {
        val grantedPerms = mutableSetOf("android.permission.CAMERA") // 已通过 -g 授予
        val appOps = mutableMapOf<String, String>()
        val batteryWhitelist = mutableSetOf<String>()
        val secureSettings = mutableMapOf(
            AppPermissionGrantEngine.SETTING_ENABLED_ACCESSIBILITY_SERVICES to "com.existing.tool/com.existing.tool.Svc",
            AppPermissionGrantEngine.SETTING_ACCESSIBILITY_ENABLED to "0",
            AppPermissionGrantEngine.SETTING_ENABLED_NOTIFICATION_LISTENERS to "com.existing.notif/com.existing.notif.Listener"
        )
        val grantedLog = mutableListOf<String>()

        val bridge = object : PermissionCommandBridge {
            override fun getCurrentUser(): String = "0"
            override fun dumpPackage(packageName: String): String =
                "User 0: installed=true\n  runtime permissions:\n" + grantedPerms.joinToString("\n") { "      $it: granted=true" }

            override fun grantRuntimeOrSpecialPermission(packageName: String, permission: String): Pair<Boolean, String> {
                grantedLog.add(permission)
                grantedPerms.add(permission)
                return true to "已授予并回读确认"
            }

            override fun setAndVerifyAppOp(packageName: String, op: String, mode: String): Pair<Boolean, String> {
                appOps[op] = mode
                return true to "已设置 $op=$mode 并回读确认"
            }

            override fun addAndVerifyBatteryWhitelist(packageName: String): Pair<Boolean, String> {
                batteryWhitelist.add(packageName)
                return true to "已加入电池白名单并回读确认"
            }

            override fun getSecureSetting(key: String): String? = secureSettings[key]
            override fun putSecureSetting(key: String, value: String): Boolean {
                secureSettings[key] = value
                return true
            }
        }

        // Android 11 (API 30) 环境下仅存在 API <= 30 权限
        val api30Unavailable = setOf(
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_CONNECT"
        )
        val engine = AppPermissionGrantEngine(
            bridge = bridge,
            apiLevel = 30,
            permissionExistsOnDevice = { it !in api30Unavailable }
        )

        val manifest = ApkManifestInfo(
            packageName = "com.demo.dashcam",
            versionName = "2.6.5",
            versionCode = 374L,
            minSdkVersion = 28,
            targetSdkVersion = 36,
            requestedPermissions = listOf(
                RequestedPermission("android.permission.CAMERA"),
                RequestedPermission("android.permission.RECORD_AUDIO"),
                RequestedPermission("android.permission.READ_MEDIA_VIDEO"),
                RequestedPermission("android.permission.READ_MEDIA_IMAGES"),
                RequestedPermission("android.permission.BLUETOOTH_SCAN"),
                RequestedPermission("android.permission.BLUETOOTH_CONNECT"),
                RequestedPermission("android.permission.SYSTEM_ALERT_WINDOW"),
                RequestedPermission("android.permission.MANAGE_EXTERNAL_STORAGE"),
                RequestedPermission("android.permission.WRITE_SETTINGS"),
                RequestedPermission("android.permission.PACKAGE_USAGE_STATS"),
                RequestedPermission("android.permission.REQUEST_INSTALL_PACKAGES"),
                RequestedPermission("android.permission.POST_NOTIFICATIONS"),
                RequestedPermission("android.permission.SCHEDULE_EXACT_ALARM"),
                RequestedPermission("android.permission.READ_LOGS"),
                RequestedPermission("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"),
                // 破坏性权限即便声明也绝不能授予
                RequestedPermission("android.permission.INSTALL_PACKAGES"),
                RequestedPermission("android.permission.REBOOT")
            ),
            accessibilityServices = listOf("com.demo.dashcam/com.demo.dashcam.KeepAliveAccessibilityService"),
            notificationListenerServices = listOf("com.demo.dashcam/com.demo.dashcam.NotifListener"),
            deviceAdminComponents = listOf("com.demo.dashcam/com.demo.dashcam.AdminReceiver"),
            vpnServices = listOf("com.demo.dashcam/com.demo.dashcam.MyVpnService"),
            inputMethodServices = listOf("com.demo.dashcam/com.demo.dashcam.MyImeService")
        )

        val report = engine.grantAllDeclared(manifest)

        assertEquals(0, report.failedCount)
        assertTrue(report.needsAppRestartHint)
        assertTrue(report.summary.contains("部分特殊权限需重启目标应用生效"))

        // Android 11 不支持的权限安全跳过，不报错
        for (unsupported in api30Unavailable + "android.permission.SCHEDULE_EXACT_ALARM") {
            val item = report.items.firstOrNull { it.name == unsupported }
            assertNotNull("应记录不支持权限 $unsupported", item)
            assertEquals(PermissionGrantStatus.SKIPPED_UNSUPPORTED, item!!.status)
        }

        // 破坏性权限绝不能授予
        assertFalse(grantedLog.contains("android.permission.INSTALL_PACKAGES"))
        assertFalse(grantedLog.contains("android.permission.REBOOT"))

        // 运行时与特殊权限
        assertTrue(grantedPerms.contains("android.permission.RECORD_AUDIO"))
        assertTrue(grantedPerms.contains("android.permission.READ_LOGS"))

        // 高级 appops（API 30 下 POST_NOTIFICATIONS 走 appops POST_NOTIFICATION）
        assertEquals("allow", appOps["SYSTEM_ALERT_WINDOW"])
        assertEquals("allow", appOps["MANAGE_EXTERNAL_STORAGE"])
        assertEquals("allow", appOps["WRITE_SETTINGS"])
        assertEquals("allow", appOps["GET_USAGE_STATS"])
        assertEquals("allow", appOps["REQUEST_INSTALL_PACKAGES"])
        assertEquals("allow", appOps["POST_NOTIFICATION"])

        // 电池优化白名单
        assertTrue(batteryWhitelist.contains("com.demo.dashcam"))

        // 无障碍服务保留原有服务并安全追加 + 打开总开关
        assertEquals(
            "com.existing.tool/com.existing.tool.Svc:com.demo.dashcam/com.demo.dashcam.KeepAliveAccessibilityService",
            secureSettings[AppPermissionGrantEngine.SETTING_ENABLED_ACCESSIBILITY_SERVICES]
        )
        assertEquals("1", secureSettings[AppPermissionGrantEngine.SETTING_ACCESSIBILITY_ENABLED])

        // 通知监听服务保留原有服务并安全追加
        assertEquals(
            "com.existing.notif/com.existing.notif.Listener:com.demo.dashcam/com.demo.dashcam.NotifListener",
            secureSettings[AppPermissionGrantEngine.SETTING_ENABLED_NOTIFICATION_LISTENERS]
        )

        // 高危组件严禁自动启用，必须标 MANUAL_REQUIRED
        assertEquals(3, report.manualCount)
        assertTrue(report.items.filter { it.status == PermissionGrantStatus.MANUAL_REQUIRED }.map { it.name }.containsAll(
            listOf(
                "com.demo.dashcam/com.demo.dashcam.AdminReceiver",
                "com.demo.dashcam/com.demo.dashcam.MyVpnService",
                "com.demo.dashcam/com.demo.dashcam.MyImeService"
            )
        ))
    }

    @Test
    fun binaryManifestParser_distinguishesUsesPermissionFromReceiverDumpProtection() {
        val axml = buildSyntheticAxml(
            packageName = "com.example.cam",
            versionName = "2.6.5",
            versionCode = 374,
            targetSdk = 36,
            usesPermissions = listOf(
                "android.permission.CAMERA",
                "android.permission.READ_LOGS",
                "android.permission.SYSTEM_ALERT_WINDOW"
            ),
            services = listOf(
                ".keepalive.KeepAliveAccessibilityService" to BinaryManifestParser.PERM_BIND_ACCESSIBILITY_SERVICE,
                "com.example.cam.VpnSvc" to BinaryManifestParser.PERM_BIND_VPN_SERVICE
            ),
            receivers = listOf(
                "androidx.work.impl.diagnostics.DiagnosticsReceiver" to "android.permission.DUMP",
                "androidx.profileinstaller.ProfileInstallReceiver" to "android.permission.DUMP",
                ".AdminReceiver" to BinaryManifestParser.PERM_BIND_DEVICE_ADMIN
            )
        )

        val parsed = BinaryManifestParser.parseAxmlBytes(axml)
        assertNotNull(parsed)
        assertEquals("com.example.cam", parsed!!.packageName)
        assertEquals("2.6.5", parsed.versionName)
        assertEquals(374L, parsed.versionCode)
        assertEquals(36, parsed.targetSdkVersion)

        val permNames = parsed.requestedPermissions.map { it.name }
        assertTrue(permNames.contains("android.permission.READ_LOGS"))
        assertTrue(permNames.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertFalse(
            "绝不能把 <receiver android:permission=\"android.permission.DUMP\"> 误当成应用请求的 DUMP 权限",
            permNames.contains("android.permission.DUMP")
        )
        assertEquals(
            listOf("com.example.cam/com.example.cam.keepalive.KeepAliveAccessibilityService"),
            parsed.accessibilityServices
        )
        assertEquals(
            listOf("com.example.cam/com.example.cam.AdminReceiver"),
            parsed.deviceAdminComponents
        )
        assertEquals(
            listOf("com.example.cam/com.example.cam.VpnSvc"),
            parsed.vpnServices
        )
    }

    @Test
    fun installJobManager_runsSerially_skipsGrantWhenFlagFalse_andGrantsWhenFlagTrue() {
        val activeConcurrency = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val grantCalls = AtomicInteger(0)
        val parses = AtomicInteger(0)
        val firstJobStarted = CountDownLatch(1)
        val allowFirstToFinish = CountDownLatch(1)

        val manager = InstallJobManager(
            installRunner = { staged, _ ->
                val cur = activeConcurrency.incrementAndGet()
                maxObservedConcurrency.accumulateAndGet(cur, ::maxOf)
                try {
                    if (staged.name.contains("job1")) {
                        firstJobStarted.countDown()
                        allowFirstToFinish.await(3, TimeUnit.SECONDS)
                    }
                    PrivilegedOpResult(ok = true, via = "adb_shell", exitCode = 0, output = "Success")
                } finally {
                    activeConcurrency.decrementAndGet()
                }
            },
            permissionGranter = { manifest, _ ->
                grantCalls.incrementAndGet()
                PermissionGrantReport(
                    packageName = manifest.packageName,
                    items = listOf(
                        PermissionGrantItem(
                            "android.permission.SYSTEM_ALERT_WINDOW",
                            AppPermissionGrantEngine.CATEGORY_APPOPS,
                            PermissionGrantStatus.GRANTED,
                            "ok"
                        )
                    ),
                    needsAppRestartHint = false,
                    summary = "已授予 1 项"
                )
            },
            manifestParser = {
                parses.incrementAndGet()
                ApkManifestInfo(
                    packageName = "com.demo.app",
                    versionName = "1.0",
                    versionCode = 1L
                )
            }
        )

        manager.use {
            val f1 = File(tmp.root, "l6helper_job1.apk").apply { writeBytes(ByteArray(64)) }
            val f2 = File(tmp.root, "l6helper_job2.apk").apply { writeBytes(ByteArray(64)) }

            val enq1 = manager.enqueue(f1, "a.apk", "a".repeat(64), 64L, grantAllPermissions = false, callerName = "P1")
            assertTrue(enq1 is EnqueueJobResult.Accepted)
            val id1 = (enq1 as EnqueueJobResult.Accepted).job.jobId
            assertTrue(firstJobStarted.await(2, TimeUnit.SECONDS))

            val enq2 = manager.enqueue(f2, "b.apk", "b".repeat(64), 64L, grantAllPermissions = true, callerName = "P1")
            assertTrue(enq2 is EnqueueJobResult.Accepted)
            val id2 = (enq2 as EnqueueJobResult.Accepted).job.jobId
            assertEquals(InstallJobStatus.QUEUED, manager.getJob(id2)!!.status)

            allowFirstToFinish.countDown()

            val snap1 = awaitTerminal(manager, id1)
            val snap2 = awaitTerminal(manager, id2)

            assertEquals(1, maxObservedConcurrency.get())
            assertEquals(InstallJobStatus.SUCCEEDED, snap1.status)
            assertEquals(null, snap1.permissionReport)
            assertTrue(snap1.cleanedUp)
            assertFalse(f1.exists())

            assertEquals(InstallJobStatus.SUCCEEDED, snap2.status)
            assertNotNull(snap2.permissionReport)
            assertEquals(1, snap2.permissionReport!!.grantedCount)
            assertEquals(1, grantCalls.get())
            assertEquals(1, parses.get())
            assertTrue(snap2.cleanedUp)
            assertFalse(f2.exists())
        }
    }

    @Test
    fun installErrorTranslator_explainsKnownPackageManagerFailuresWithoutUninstalling() {
        val code1 = InstallErrorTranslator.extractErrorCode("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]")
        assertEquals("INSTALL_FAILED_UPDATE_INCOMPATIBLE", code1)
        assertTrue(InstallErrorTranslator.explain(code1).contains("签名"))

        val code2 = InstallErrorTranslator.extractErrorCode("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]")
        assertEquals("INSTALL_FAILED_VERSION_DOWNGRADE", code2)
        assertTrue(InstallErrorTranslator.explain(code2).contains("降级"))

        val code3 = InstallErrorTranslator.extractErrorCode("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]")
        assertEquals("INSTALL_FAILED_INSUFFICIENT_STORAGE", code3)
        assertTrue(InstallErrorTranslator.explain(code3).contains("存储空间不足"))
    }

    private fun awaitTerminal(manager: InstallJobManager, jobId: String): InstallJobSnapshot {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val snap = manager.getJob(jobId)
            if (snap != null && snap.status.isTerminal()) return snap
            Thread.sleep(20)
        }
        error("Job $jobId did not reach terminal state in time")
    }

    @Test fun r04_s04_s05_strictLengthsRootAndUnboundedDuplicate() {
        val perm = "android.permission.READ_LOGS"
        for (utf16 in listOf(false, true)) {
            val valid = buildSyntheticAxml("com.demo", "1", 1, 30, listOf(perm, perm), emptyList(), emptyList(),
                utf16, listOf(29, null))
            assertEquals(0, BinaryManifestParser.parseAxmlBytes(valid)!!.requestedPermissions.single().maxSdkVersion)
            val limited = buildSyntheticAxml("com.demo", "1", 1, 30, listOf(perm, perm), emptyList(), emptyList(),
                utf16, listOf(27, 29))
            assertEquals(29, BinaryManifestParser.parseAxmlBytes(limited)!!.requestedPermissions.single().maxSdkVersion)
            val duplicateOffsets = ByteBuffer.wrap(valid.clone()).order(ByteOrder.LITTLE_ENDIAN)
            // Point all entries to one offset. A reused record must not multiply its allocation.
            repeat(duplicateOffsets.getInt(16)) { duplicateOffsets.putInt(36 + 4 * it, 0) }
            assertEquals(null, BinaryManifestParser.parseAxmlBytes(duplicateOffsets.array()))
            fun corrupt(edit: ByteBuffer.() -> Unit) {
                val copy = ByteBuffer.wrap(valid.clone()).order(ByteOrder.LITTLE_ENDIAN)
                copy.edit()
                assertEquals(null, BinaryManifestParser.parseAxmlBytes(copy.array()))
            }
            corrupt { putInt(4, Int.MAX_VALUE) }
            corrupt { putInt(12, Int.MAX_VALUE) }
            corrupt { putInt(16, 200000) }
            corrupt { putInt(36, Int.MAX_VALUE) }
            corrupt { putInt(28, 28) }
            corrupt { putInt(capacity() - 4, 0) }
            corrupt { putShort(capacity() - 24, 0x102) }
            corrupt { putInt(8 + getInt(12) + 36, 0) } // package must have no namespace
            corrupt { putInt(8 + getInt(12) + 96 + 20, getInt(8 + getInt(12) + 20)) } // second manifest
            corrupt {
                val start = 8 + getInt(28)
                if (utf16) putInt(start, -1) else put(start, 2)
            }
            corrupt {
                val start = 8 + getInt(28)
                val len = get(start).toInt()
                put(start + 2 + len * (if (utf16) 2 else 1), 1)
            }
        }
    }

    @Test fun r02_stopOnDifferentInstalledObject() {
        val component = "com.demo/.Service"
        val info = ApkManifestInfo("com.demo", "1", 1, requestedPermissions = listOf(RequestedPermission("p")),
            accessibilityServices = listOf(component), sha256 = "a".repeat(64))
        val services = mapOf(component to BinaryManifestParser.PERM_BIND_ACCESSIBILITY_SERVICE)
        fun matches(pkg: String = "com.demo", code: Long = 1, sha: String = info.sha256,
                    permissions: Set<String> = setOf("p"), registered: Map<String, String> = services) =
            info.matchesInstalled(pkg, code, sha, permissions, registered, 30)
        assertTrue(matches())
        assertFalse(matches(pkg = "com.other"))
        assertFalse(matches(code = 2))
        assertFalse(matches(sha = "b".repeat(64)))
        assertFalse(matches(permissions = emptySet()))
        assertFalse(matches(registered = emptyMap()))
    }

    @Test fun r03_s02_invalidOrLostServicesNeverEnableAccessibility() {
        val key = "enabled_accessibility_services"
        val entry = "com.demo/.Svc\$Inner"
        fun attempt(old: String?, value: String = entry, write: Boolean = true): List<String> {
            val writes = mutableListOf<String>()
            val ok = com.flymeauto.shared.GrantSafety.append("com.demo", value, key,
                { if (writes.isEmpty()) old else entry }, { k, _ -> writes.add(k); write })
            assertFalse(ok)
            return writes
        }
        for (old in listOf(null, "", "error", "com.old/.Svc:", "com.old//Svc")) assertTrue(attempt(old).isEmpty())
        for (bad in listOf("com.demo/.Svc:com.bad/.Svc", "com.other/.Svc", "com.demo//Svc", "com.demo/" + "a".repeat(321)))
            assertTrue(attempt("null", bad).isEmpty())
        assertEquals(listOf(key), attempt("null", write = false))
        assertEquals(listOf(key), attempt("com.old/.Svc"))
    }

    @Test fun s08_uncertainJobBlocksNextDispatch() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        InstallJobManager(installRunner = { _, _ ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            PrivilegedOpResult(false, "root_service_fallback", -1, "", uncertain = true)
        }, permissionGranter = { _, _ -> error("unexpected") }).use { manager ->
            fun enqueue(name: String) = (manager.enqueue(tmp.newFile(name), name, "a".repeat(64), 0, false, "test")
                as EnqueueJobResult.Accepted).job.jobId
            val one = enqueue("one")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val two = enqueue("two")
            release.countDown()
            assertEquals(InstallJobStatus.UNCERTAIN, awaitTerminal(manager, one).status)
            assertEquals(InstallJobStatus.FAILED, awaitTerminal(manager, two).status)
            assertEquals(1, calls.get())
            assertFalse(manager.canAcceptNewJob())
        }
    }

    @Test fun s08_anyUncertainResultFreezesQueueEvenWhenMayStillBeRunningFalse() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        InstallJobManager(installRunner = { _, _ ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            PrivilegedOpResult(
                ok = false,
                via = "root_service_fallback",
                exitCode = 0,
                output = "",
                uncertain = true,
                mayStillBeRunning = false,
                tmpCleanedUp = true
            )
        }, permissionGranter = { _, _ -> error("unexpected") }).use { manager ->
            val sha = "a".repeat(64)
            val one = (manager.enqueue(tmp.newFile("u1.apk"), "u1.apk", sha, 1, false, "test") as EnqueueJobResult.Accepted).job.jobId
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val two = (manager.enqueue(tmp.newFile("u2.apk"), "u2.apk", sha, 1, false, "test") as EnqueueJobResult.Accepted).job.jobId
            release.countDown()
            assertEquals(InstallJobStatus.UNCERTAIN, awaitTerminal(manager, one).status)
            assertEquals(InstallJobStatus.FAILED, awaitTerminal(manager, two).status)
            assertEquals(1, calls.get())
            assertTrue(manager.isUnresolvedBlocked())
            assertFalse(manager.canAcceptNewJob())
            val rejected = manager.enqueue(tmp.newFile("u3.apk"), "u3.apk", sha, 1, false, "test")
            assertTrue(rejected is EnqueueJobResult.Rejected)
            assertEquals(503, (rejected as EnqueueJobResult.Rejected).httpStatus)
        }
    }

    @Test fun dedupEnqueueLogRunsOutsideQueueLock_avoidingAbBaDeadlockWithStopAccepting() {
        val runtimeLock = Any()
        val sha = "c".repeat(64)
        val dedupLogged = AtomicInteger(0)
        val manager = InstallJobManager(
            installRunner = { _, _ -> PrivilegedOpResult(true, "adb_shell", 0, "Success") },
            permissionGranter = { _, _ -> error("unused") },
            log = { msg ->
                if (msg.contains("命中请求去重")) {
                    // Simulate CarHelperRuntime.appendLog / lifecycle lock acquisition inside log callback.
                    // If InstallJobManager still held its queue lock here, concurrent stopAccepting() under runtimeLock would AB/BA deadlock.
                    synchronized(runtimeLock) {
                        dedupLogged.incrementAndGet()
                    }
                }
            }
        )
        manager.use { mgr ->
            val first = tmp.newFile("dedup_seed.apk").apply { writeBytes(ByteArray(16)) }
            val seed = mgr.enqueue(first, "seed.apk", sha, 16L, false, "P", pairingId = "dev_1", authEpoch = 0L, requestId = "req_deadlock_01")
            assertTrue(seed is EnqueueJobResult.Accepted)
            awaitTerminal(mgr, (seed as EnqueueJobResult.Accepted).job.jobId)

            val startGate = CountDownLatch(1)
            val tStop = Thread {
                startGate.await(2, TimeUnit.SECONDS)
                repeat(40) {
                    synchronized(runtimeLock) {
                        mgr.stopAccepting()
                        mgr.resumeAccepting()
                    }
                }
            }
            val tDedup = Thread {
                startGate.await(2, TimeUnit.SECONDS)
                repeat(40) { idx ->
                    val dup = File(tmp.root, "dedup_dup_$idx.apk").apply { writeBytes(ByteArray(16)) }
                    mgr.enqueue(dup, "dup.apk", sha, 16L, false, "P", pairingId = "dev_1", authEpoch = 0L, requestId = "req_deadlock_01")
                }
            }
            tStop.start()
            tDedup.start()
            startGate.countDown()
            tStop.join(5_000)
            tDedup.join(5_000)
            assertFalse("停服线程发生死锁", tStop.isAlive)
            assertFalse("去重入队线程发生死锁", tDedup.isAlive)
            assertTrue("应至少触发一次去重日志回调", dedupLogged.get() > 0)
        }
    }

    @Test fun revokeBetweenSecureWritesNeverEnablesAccessibility() {
        val writes = mutableMapOf<String, String>()
        val bridge = object : PermissionCommandBridge {
            override fun getCurrentUser() = "0"
            override fun dumpPackage(packageName: String) = ""
            override fun grantRuntimeOrSpecialPermission(packageName: String, permission: String) = error("unexpected")
            override fun setAndVerifyAppOp(packageName: String, op: String, mode: String) = error("unexpected")
            override fun addAndVerifyBatteryWhitelist(packageName: String) = error("unexpected")
            override fun getSecureSetting(key: String) = writes[key] ?: "null"
            override fun putSecureSetting(key: String, value: String): Boolean {
                writes[key] = value
                return true
            }
        }
        val engine = AppPermissionGrantEngine(bridge, 30, { true }, checkAuthStillValid = { writes.isEmpty() })
        val failure = runCatching { engine.grantAllDeclared(ApkManifestInfo("com.demo", "1", 1L,
            accessibilityServices = listOf("com.demo/com.demo.Listener"))) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("撤销"))
        assertEquals(setOf("enabled_accessibility_services"), writes.keys)
    }

    @Test fun stopExcludesWorkerClaimAndRejectsLateUploadEvenAfterResume() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        InstallJobManager(installRunner = { _, _ ->
            calls.incrementAndGet()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            PrivilegedOpResult(true, "adb_shell", 0, "Success")
        }, permissionGranter = { _, _ -> error("unexpected") }).use { manager ->
            val sha = "a".repeat(64)
            fun submit(name: String, reservation: String? = null) = manager.enqueue(tmp.newFile(name), name, sha,
                1, false, "test", reservationId = reservation)
            val first = submit("first") as EnqueueJobResult.Accepted
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val pending = submit("pending") as EnqueueJobResult.Accepted
            val upload = manager.tryReserveUpload(1, sha, tmp.root, 0, tmpDir = null,
                spaceProvider = { 1000000L }) as ReserveUploadResult.Reserved
            assertEquals(1, manager.stopAccepting())
            assertFalse(manager.canAcceptNewJob())
            assertTrue((submit("late") as EnqueueJobResult.Rejected).cleanedUp)
            assertTrue(manager.getJob(pending.job.jobId)!!.cleanedUp)
            assertEquals(InstallJobStatus.FAILED, manager.getJob(pending.job.jobId)!!.status)
            manager.resumeAccepting()
            assertTrue((submit("stale", upload.reservation.reservationId) as EnqueueJobResult.Rejected).cleanedUp)
            release.countDown()
            awaitTerminal(manager, first.job.jobId)
            val next = submit("new") as EnqueueJobResult.Accepted
            awaitTerminal(manager, next.job.jobId)
            assertEquals(2, calls.get())
        }
    }

    private fun buildSyntheticAxml(
        packageName: String,
        versionName: String,
        versionCode: Int,
        targetSdk: Int,
        usesPermissions: List<String>,
        services: List<Pair<String, String>>,
        receivers: List<Pair<String, String>>,
        utf16: Boolean = false,
        maxSdk: List<Int?> = emptyList()
    ): ByteArray {
        val strings = mutableListOf<String>()
        fun strIdx(s: String): Int {
            val existing = strings.indexOf(s)
            if (existing >= 0) return existing
            strings.add(s)
            return strings.lastIndex
        }

        // Pre-populate strings and element records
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
        for ((index, p) in usesPermissions.withIndex()) {
            elements.add("uses-permission" to listOfNotNull(AttrSpec("name", strVal = p),
                maxSdk.getOrNull(index)?.let { AttrSpec("maxSdkVersion", intVal = it) }))
        }
        for ((svc, perm) in services) {
            elements.add("service" to listOf(AttrSpec("name", strVal = svc), AttrSpec("permission", strVal = perm)))
        }
        for ((rcv, perm) in receivers) {
            elements.add("receiver" to listOf(AttrSpec("name", strVal = rcv), AttrSpec("permission", strVal = perm)))
        }

        // Register all strings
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

        // Encode StringPool (UTF-8)
        val poolData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for ((idx, s) in strings.withIndex()) {
            offsets[idx] = poolData.size()
            if (utf16) {
                poolData.write(s.length)
                poolData.write(0)
                poolData.write(s.toByteArray(Charsets.UTF_16LE))
                poolData.write(0)
                poolData.write(0)
                continue
            }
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
        spBuf.putInt(if (utf16) 0 else 256) // UTF-8 flag
        spBuf.putInt(stringsStart)
        spBuf.putInt(0)
        offsets.forEach { spBuf.putInt(it) }
        spBuf.put(poolBytes)

        // Encode StartElement chunks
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
            eb.putShort(20) // attrStart relative to +16 -> +36
            eb.putShort(20) // attrSize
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
