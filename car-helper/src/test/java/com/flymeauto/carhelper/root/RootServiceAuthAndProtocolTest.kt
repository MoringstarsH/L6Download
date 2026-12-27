package com.flymeauto.carhelper.root

import com.flymeauto.carhelper.server.PairAttemptResult
import com.flymeauto.carhelper.server.PairingAuthManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootServiceAuthAndProtocolTest {
    @Test fun standaloneWritesCarryOriginalEpochAndRejectRevokedResponse() {
        val epoch = tmp.newFile("paired_tokens.revocation_epoch").apply { writeText("7") }
        val writes = mutableSetOf<String>()
        val client = object : RootServiceClient() {
            override fun exchange(action: String, params: Map<String, String>): RootServiceResponse {
                if (action == RootServiceProtocol.ACTION_PING) return RootServiceResponse(true, data = params)
                assertEquals("7", params["expectedAuthEpoch"])
                assertEquals(epoch.absolutePath, params["authEpochFile"])
                writes.add(action)
                return try {
                    RootServiceMain.requireWriteAuth(params) { it == epoch.absolutePath }
                    RootServiceResponse(true)
                } catch (_: com.flymeauto.carhelper.adb.AuthRevokedException) {
                    RootServiceResponse(false, 401, data = mapOf("revoked" to "true"))
                }
            }
        }
        client.withWriteAuth(7, epoch) {
            client.enableWirelessAdb()
            client.injectAdbKey("key")
            client.restartAdbd()
            client.setOverlay("com.test", "allow")
            client.grantPermission("com.test", "android.permission.CAMERA")
            client.setAppOp("com.test", "CAMERA", "allow")
            client.addBatteryWhitelist("com.test")
            client.putSecureSetting("accessibility_enabled", "1")
            assertEquals(RootServiceProtocol.WRITE_ACTIONS - RootServiceProtocol.ACTION_INSTALL_APK, writes)
            epoch.writeText("8")
            org.junit.Assert.assertThrows(com.flymeauto.carhelper.adb.AuthRevokedException::class.java) {
                client.enableWirelessAdb()
            }
        }
        org.junit.Assert.assertThrows(com.flymeauto.carhelper.adb.AuthRevokedException::class.java) {
            client.restartAdbd()
        }
    }

    @Test fun revokeBetweenKeyPreparationAndReplacementStopsWrite() {
        val epoch = tmp.newFile("paired_tokens.revocation_epoch").apply { writeText("7") }
        val params = mapOf("expectedAuthEpoch" to "7", "authEpochFile" to epoch.absolutePath)
        val target = tmp.newFile("adb_keys").apply { writeText("old") }
        org.junit.Assert.assertThrows(com.flymeauto.carhelper.adb.AuthRevokedException::class.java) {
            com.flymeauto.carhelper.adb.AdbKeysUpdater.updateAtomically(
                target, "A".repeat(400) + " l6helper@adb",
                applyPermissions = { epoch.writeText("8") },
                beforeWrite = { RootServiceMain.requireWriteAuth(params) { it == epoch.absolutePath } }
            )
        }
        assertEquals("old", target.readText())
        org.junit.Assert.assertThrows(com.flymeauto.carhelper.adb.AuthRevokedException::class.java) {
            RootServiceMain.requireWriteAuth(emptyMap())
        }
    }

    @Test fun s08_timeoutAndMissingVerdict() {
        assertTrue(RootServiceProtocol.timeout("install_apk", 30000) > 900000)
        assertEquals(30000, RootServiceProtocol.timeout("ping", 30000))
        assertTrue(RootServiceProtocol.installUncertain(RootServiceResponse(false, -1, error = "EOF")))
        assertTrue(RootServiceProtocol.installUncertain(RootServiceResponse(true)))
        assertFalse(RootServiceProtocol.installUncertain(RootServiceResponse(true, output = "Success")))
        assertFalse(RootServiceProtocol.installUncertain(RootServiceResponse(false, 1, "Failure [X]")))
    }

    @Test fun s18_legacyOrStaleBuildRequiresReplacement() {
        val ping = RootServiceResponse(true, data = mapOf("protocolVersion" to RootServiceProtocol.PROTOCOL_VERSION.toString(),
            "buildVersion" to RootServiceProtocol.buildVersion))
        assertTrue(RootServiceProtocol.compatible(ping))
        assertEquals(3, RootServiceProtocol.PROTOCOL_VERSION)
        val old = ping.copy(data = ping.data + ("protocolVersion" to "2"))
        assertFalse(RootServiceProtocol.compatible(old))
        var online = true
        val events = mutableListOf<String>()
        val restarted = RootServiceStarter.ensureCompatible({ old.copy(ok = online) }, {
            events.add("shutdown")
            online = false
            RootServiceResponse(true)
        }, { events.add("launch"); ping })
        assertEquals(ping, restarted)
        assertEquals(listOf("shutdown", "launch"), events)
        assertEquals(ping, RootServiceStarter.ensureCompatible({ ping }, { error("unexpected") }, { error("unexpected") }))
        assertFalse(RootServiceProtocol.compatible(RootServiceResponse(true)))
        assertFalse(RootServiceProtocol.compatible(ping.copy(data = ping.data + ("buildVersion" to "old"))))
        assertFalse(RootServiceProtocol.compatible(ping.copy(data = ping.data + ("protocolVersion" to "1"))))
    }


    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun peerUidValidationAllowsRootAndExactUserZeroUidOnly() {
        val appUidUser0 = 10123
        val appUidUser10 = 1010123
        val otherAppUid = 10124

        assertTrue(RootServiceProtocol.isPeerAllowed(0, appUidUser0))
        assertTrue(RootServiceProtocol.isPeerAllowed(appUidUser0, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(appUidUser10, appUidUser0))

        assertFalse(RootServiceProtocol.isPeerAllowed(otherAppUid, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(2000, appUidUser0))
        assertFalse(RootServiceProtocol.isPeerAllowed(-1, appUidUser0))

        // P1-01: 客户端连上 @l6helper_rootsvc 后必须校验对端服务端为 uid == 0
        assertTrue(RootServiceClient.isTrustedServerPeerUid(0))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(2000))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(10123))
        assertFalse(RootServiceClient.isTrustedServerPeerUid(-1))
    }

    @Test
    fun inputValidatorsRejectInjectionAndTraversal() {
        assertTrue(RootServiceProtocol.isValidPackageName("com.example.carapp"))
        assertFalse(RootServiceProtocol.isValidPackageName("com.example.carapp; id"))
        assertFalse(RootServiceProtocol.isValidPackageName("singleword"))

        assertTrue(RootServiceProtocol.isValidOverlayMode("allow"))
        assertTrue(RootServiceProtocol.isValidOverlayMode("default"))
        assertFalse(RootServiceProtocol.isValidOverlayMode("ignore"))

        assertTrue(RootServiceProtocol.isValidPermissionName("android.permission.ACCESS_FINE_LOCATION"))
        assertFalse(RootServiceProtocol.isValidPermissionName("android.permission.FOO && rm -rf /"))

        assertTrue(RootServiceProtocol.isValidManagedApkPath("/data/local/tmp/l6helper_abc12345.apk"))
        assertTrue(RootServiceProtocol.isValidManagedApkPath("/data/user/0/com.flymeauto.carhelper/cache/staging/l6helper_abc12345.apk"))
        assertFalse(RootServiceProtocol.isValidManagedApkPath("/data/local/tmp/../system/app.apk"))
        assertFalse(RootServiceProtocol.isValidManagedApkPath("/sdcard/other.apk"))
    }

    @Test
    fun starterScriptUsesAppProcessAndRootServiceMain() {
        val script = RootServiceStarter.buildStarterScript(
            apkPath = "/data/app/com.flymeauto.carhelper/base.apk",
            appUid = 10123,
            logPath = "/data/user/0/com.flymeauto.carhelper/no_backup/rootsvc.log"
        )
        assertTrue(script.contains("setsid nohup /system/bin/app_process /system/bin com.flymeauto.carhelper.root.RootServiceMain"))
        assertTrue(script.contains("APP_UID=\"10123\""))
        assertEquals("::1", LocalLoopbackTelnetClient.IPV6_LOOPBACK_HOST)
        assertEquals(23, LocalLoopbackTelnetClient.DEFAULT_TELNET_PORT)
    }

    @Test
    fun starterScriptCleansOldRootServiceAndWaitsForSocketReleaseBeforeLaunch() {
        val script = RootServiceStarter.buildStarterScript(
            apkPath = "/data/app/com.flymeauto.carhelper/base.apk",
            appUid = 10123,
            logPath = "/data/user/0/com.flymeauto.carhelper/no_backup/rootsvc.log"
        )
        val scanIdx = script.indexOf("/proc/[0-9]*/cmdline")
        val selfSkipIdx = script.indexOf("\"\$\$\"")
        val killIdx = script.indexOf("kill \$OLD_PIDS")
        val kill9Idx = script.indexOf("kill -9")
        val unixSockIdx = script.indexOf("/proc/net/unix")
        val sockMarkIdx = script.indexOf("@${RootServiceProtocol.SOCKET_NAME}")
        val launchIdx = script.indexOf("setsid nohup /system/bin/app_process")

        assertTrue("starter.sh 应遍历 /proc/[0-9]*/cmdline", scanIdx > 0)
        assertTrue("starter.sh 应跳过自身 PID $$", selfSkipIdx > scanIdx)
        assertTrue("starter.sh 应先温和 kill 旧进程", killIdx > selfSkipIdx)
        assertTrue("starter.sh 应在旧进程未退出时 kill -9", kill9Idx > killIdx)
        assertTrue("starter.sh 应等待 @l6helper_rootsvc 从 /proc/net/unix 释放", unixSockIdx > kill9Idx && sockMarkIdx > 0)
        assertTrue("starter.sh 应在清理并等待释放后再拉起新 app_process", launchIdx > unixSockIdx)
    }

    @Test
    fun appendLogTailToErrorIncludesLastNonBlankLogLine() {
        val logFile = File(tmp.root, "rootsvc.log")
        assertEquals("等待 RootService 就绪超时", RootServiceStarter.appendLogTailToError("等待 RootService 就绪超时", logFile))

        logFile.writeText(
            "[RootServiceMain] Starting...\n[RootServiceMain] Failed to bind abstract socket: Address already in use\n   \n",
            Charsets.UTF_8
        )
        val enriched = RootServiceStarter.appendLogTailToError("等待 RootService 就绪超时", logFile)
        assertTrue(enriched.contains("等待 RootService 就绪超时"))
        assertTrue(enriched.contains("rootsvc.log: [RootServiceMain] Failed to bind abstract socket: Address already in use"))
    }

    @Test
    fun s08_rootServiceInconclusiveOutputMarksFinishedFalseAndUncertainTrue() {
        val emptyZero = RootServiceMain.buildInstallResponse(LocalShellResult(0, ""), tmpCleaned = true)
        assertFalse(emptyZero.ok)
        assertEquals("true", emptyZero.data["dispatched"])
        assertEquals("false", emptyZero.data["finished"])
        assertEquals("true", emptyZero.data["uncertain"])
        assertTrue(RootServiceProtocol.installUncertain(emptyZero))

        val killedNonZero = RootServiceMain.buildInstallResponse(LocalShellResult(137, "Killed"), tmpCleaned = true)
        assertFalse(killedNonZero.ok)
        assertEquals("false", killedNonZero.data["finished"])
        assertEquals("true", killedNonZero.data["uncertain"])
        assertTrue(RootServiceProtocol.installUncertain(killedNonZero))

        val explicitSuccess = RootServiceMain.buildInstallResponse(LocalShellResult(0, "Success"), tmpCleaned = true)
        assertTrue(explicitSuccess.ok)
        assertEquals("true", explicitSuccess.data["finished"])
        assertEquals("false", explicitSuccess.data["uncertain"])
        assertFalse(RootServiceProtocol.installUncertain(explicitSuccess))

        val explicitFailure = RootServiceMain.buildInstallResponse(
            LocalShellResult(1, "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"),
            tmpCleaned = true
        )
        assertFalse(explicitFailure.ok)
        assertEquals("true", explicitFailure.data["finished"])
        assertEquals("false", explicitFailure.data["uncertain"])
        assertFalse(RootServiceProtocol.installUncertain(explicitFailure))
    }

    @Test
    fun s20_rootInstallChecksAuthEpochAfterCopyAndAbortsBeforePmInstall() {
        assertTrue(RootServiceProtocol.isValidAuthEpochFilePath("/data/user/0/com.flymeauto.carhelper/no_backup/paired_tokens.revocation_epoch"))
        assertTrue(RootServiceProtocol.isValidAuthEpochFilePath("/data/data/com.flymeauto.carhelper/no_backup/paired_tokens.revocation_epoch"))
        assertFalse(RootServiceProtocol.isValidAuthEpochFilePath("/data/user/0/com.flymeauto.carhelper/no_backup/../paired_tokens.revocation_epoch"))
        assertFalse(RootServiceProtocol.isValidAuthEpochFilePath("/data/local/tmp/paired_tokens.revocation_epoch"))

        val authDir = tmp.newFolder("auth_s20")
        val authMgr = PairingAuthManager(File(authDir, "paired_tokens.json"))
        val code = authMgr.getPairingCodeState().code
        assertTrue(authMgr.attemptPair(code, "Phone", "127.0.0.1") is PairAttemptResult.Success)
        val epochBefore = authMgr.currentRevocationEpoch()

        val stagingDir = tmp.newFolder("staging_s20")
        val fakeTmpDir = tmp.newFolder("tmp_s20")
        val stagedApk = File(stagingDir, "l6helper_root_s20.apk").apply { writeBytes(ByteArray(64) { 3 }) }
        val tmpApk = File(fakeTmpDir, stagedApk.name)
        val executedCmds = mutableListOf<List<String>>()

        // 1. Revoke right after cp finishes, before pm install -> MUST abort, delete tmp, never run pm install!
        val aborted = RootServiceMain.handleInstallApk(
            params = mapOf(
                "apkPath" to stagedApk.absolutePath,
                "expectedAuthEpoch" to epochBefore.toString(),
                "authEpochFile" to authMgr.revocationEpochFile.absolutePath
            ),
            exec = { cmd ->
                executedCmds.add(cmd)
                when (cmd.firstOrNull()) {
                    "/system/bin/rm" -> {
                        File(cmd.last()).delete()
                        LocalShellResult(0, "")
                    }
                    "/system/bin/cp" -> {
                        File(cmd[1]).copyTo(File(cmd[2]), overwrite = true)
                        // Simulate user pressing "Revoke All" while APK copy was finishing
                        authMgr.revokeAll()
                        LocalShellResult(0, "")
                    }
                    "/system/bin/chmod" -> LocalShellResult(0, "")
                    else -> LocalShellResult(0, "Success")
                }
            },
            allowApkPath = { true },
            allowAuthEpochFile = { true },
            tmpDirPath = fakeTmpDir.absolutePath
        )

        assertFalse(aborted.ok)
        assertEquals(401, aborted.exitCode)
        assertEquals("false", aborted.data["dispatched"])
        assertEquals("true", aborted.data["tmpCleanedUp"])
        assertEquals("true", aborted.data["revoked"])
        assertFalse("未派发前中止不应判为 UNCERTAIN", RootServiceProtocol.installUncertain(aborted))
        assertFalse("撤销中止后 tmp 文件必须被真实删除", tmpApk.exists())
        assertFalse("撤销后绝不能执行 pm install", executedCmds.any { it.firstOrNull() == "/system/bin/sh" })

        // 2. When epoch matches, pm install proceeds normally
        val epochNow = authMgr.currentRevocationEpoch()
        executedCmds.clear()
        val succeeded = RootServiceMain.handleInstallApk(
            params = mapOf(
                "apkPath" to stagedApk.absolutePath,
                "expectedAuthEpoch" to epochNow.toString(),
                "authEpochFile" to authMgr.revocationEpochFile.absolutePath
            ),
            exec = { cmd ->
                executedCmds.add(cmd)
                when (cmd.firstOrNull()) {
                    "/system/bin/rm" -> {
                        File(cmd.last()).delete()
                        LocalShellResult(0, "")
                    }
                    "/system/bin/cp" -> {
                        File(cmd[1]).copyTo(File(cmd[2]), overwrite = true)
                        LocalShellResult(0, "")
                    }
                    "/system/bin/chmod" -> LocalShellResult(0, "")
                    else -> LocalShellResult(0, "Success")
                }
            },
            allowApkPath = { true },
            allowAuthEpochFile = { true },
            tmpDirPath = fakeTmpDir.absolutePath
        )

        assertTrue(succeeded.ok)
        assertEquals("true", succeeded.data["dispatched"])
        assertEquals("true", succeeded.data["finished"])
        assertEquals("false", succeeded.data["uncertain"])
        assertTrue(executedCmds.any { it.firstOrNull() == "/system/bin/sh" })
        assertFalse(tmpApk.exists())
    }
}
