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
                grantedPerms.joinToString("\n") { "      $it: granted=true" }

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
        val firstJobStarted = CountDownLatch(1)
        val allowFirstToFinish = CountDownLatch(1)

        val manager = InstallJobManager(
            installRunner = { staged ->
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
            permissionGranter = { manifest ->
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
        for (p in usesPermissions) {
            elements.add("uses-permission" to listOf(AttrSpec("name", strVal = p)))
        }
        for ((svc, perm) in services) {
            elements.add("service" to listOf(AttrSpec("name", strVal = svc), AttrSpec("permission", strVal = perm)))
        }
        for ((rcv, perm) in receivers) {
            elements.add("receiver" to listOf(AttrSpec("name", strVal = rcv), AttrSpec("permission", strVal = perm)))
        }

        // Register all strings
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
        spBuf.putInt(1 shl 8) // UTF-8 flag
        spBuf.putInt(stringsStart)
        spBuf.putInt(0)
        offsets.forEach { spBuf.putInt(it) }
        spBuf.put(poolBytes)

        // Encode StartElement chunks
        val body = ByteArrayOutputStream()
        body.write(spBuf.array())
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
                eb.putInt(-1)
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
        }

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
