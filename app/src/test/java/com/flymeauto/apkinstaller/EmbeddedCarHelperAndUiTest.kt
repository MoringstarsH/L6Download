package com.flymeauto.apkinstaller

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
import java.security.MessageDigest

class EmbeddedCarHelperAndUiTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildMetaJson(
        packageName: String = ApkMetadataInspector.CAR_HELPER_PACKAGE,
        versionName: String = "1.0.1",
        versionCode: Long = 2L,
        sha256: String,
        sizeBytes: Long
    ): String = """
        {
          "packageName": "$packageName",
          "versionName": "$versionName",
          "versionCode": $versionCode,
          "sha256": "$sha256",
          "sizeBytes": $sizeBytes
        }
    """.trimIndent()

    @Test
    fun embeddedProviderExtractsVerifiesAndCleansUpTempApk() {
        val fakeApk = ByteArray(4096) { (it * 31 % 251).toByte() }
        val metaJson = buildMetaJson(sha256 = sha256(fakeApk), sizeBytes = fakeApk.size.toLong())

        val cacheDir = tmp.newFolder("cache")
        val stale = File(cacheDir, "embedded_l6helper_old123.apk").apply { writeText("stale") }
        assertTrue(stale.exists())

        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(metaJson.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException("Unexpected asset: $path")
                }
            },
            cacheDirProvider = { cacheDir }
        )

        val meta = provider.readMeta()
        assertEquals("com.flymeauto.carhelper", meta.packageName)
        assertEquals("1.0.1", meta.versionName)
        assertEquals(2L, meta.versionCode)

        val prepared = provider.prepareApkFile()
        assertFalse("准备前应清理残留缓存包", stale.exists())
        assertTrue(prepared.file.exists())
        assertEquals(fakeApk.size.toLong(), prepared.file.length())
        assertEquals(sha256(fakeApk), sha256(prepared.file.readBytes()))

        prepared.close()
        assertFalse("关闭后应自动清理私有缓存 APK", prepared.file.exists())
    }

    @Test
    fun embeddedProviderRejectsCorruptedHashAndDeletesTempFile() {
        val fakeApk = ByteArray(1024) { 7 }
        val wrongHash = "0".repeat(64)
        val metaJson = buildMetaJson(sha256 = wrongHash, sizeBytes = fakeApk.size.toLong())
        val cacheDir = tmp.newFolder("cache_bad_hash")

        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(metaJson.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException(path)
                }
            },
            cacheDirProvider = { cacheDir }
        )

        try {
            provider.prepareApkFile()
            fail("摘要不匹配时应抛异常")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("摘要校验失败"))
        }
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    @Test
    fun embeddedProviderRejectsInvalidPackageOrSizeMismatch() {
        val fakeApk = ByteArray(512) { 3 }
        val wrongPkgMeta = buildMetaJson(
            packageName = "com.example.wrong",
            sha256 = sha256(fakeApk),
            sizeBytes = fakeApk.size.toLong()
        )
        try {
            EmbeddedCarHelperProvider.parseAndValidateMeta(wrongPkgMeta)
            fail("非法包名应被拒绝")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("包名"))
        }

        val wrongSizeMeta = buildMetaJson(sha256 = sha256(fakeApk), sizeBytes = 9999L)
        val cacheDir = tmp.newFolder("cache_bad_size")
        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(wrongSizeMeta.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException(path)
                }
            },
            cacheDirProvider = { cacheDir }
        )
        try {
            provider.prepareApkFile()
            fail("大小不一致应被拒绝")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("大小校验失败"))
        }
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    @Test
    fun oneClickDeployerRunsThreeStepsAndAutoLaunchesCarHelper() {
        val fakeApk = ByteArray(2048) { (it % 127).toByte() }
        val metaJson = buildMetaJson(versionName = "1.0.1", versionCode = 2L, sha256 = sha256(fakeApk), sizeBytes = fakeApk.size.toLong())
        val cacheDir = tmp.newFolder("deploy_ok")
        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(metaJson.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException(path)
                }
            },
            cacheDirProvider = { cacheDir }
        )

        val states = mutableListOf<PluginDeployState>()
        val launchedCommands = mutableListOf<String>()
        val events = mutableListOf<String>()
        var capturedFile: File? = null

        val fakeTelnet = object : TelnetTransport {
            override fun connect(onBanner: (String) -> Unit) = Unit
            override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult {
                launchedCommands.add(command)
                events.add(if (command == CarHelperDeployer.CLEANUP_OLD_ROOT_SERVICE_CMD) "cleanup" else "launch")
                return ShellResult(0, "Starting: Intent { cmp=com.flymeauto.carhelper/.MainActivity }")
            }
            override fun close() = Unit
        }

        val deployer = CarHelperDeployer(
            embeddedProvider = provider,
            installExecutor = { cfg ->
                events.add("install")
                capturedFile = cfg.apkFile
                assertNotNull("一键部署应直接传入内置解压后的 File", cfg.apkFile)
                assertTrue(cfg.apkFile!!.exists())
                assertEquals(ConnectionMode.TELNET_HTTP, cfg.mode)
                assertEquals("0", cfg.userId)
                assertTrue(cfg.cleanupAfterInstall)
                InstallExecutionResult(
                    outcome = InstallOutcome.SUCCESS,
                    stage = InstallStage.INSTALL,
                    message = "安装成功",
                    remotePath = "/data/local/tmp/l6dl_test.apk",
                    installInvoked = true
                )
            },
            telnetFactory = { _, _ -> fakeTelnet },
            onStateChanged = { states.add(it) }
        )

        val result = deployer.deploy(
            PluginDeployRequest(
                carIp = "10.78.95.173",
                telnetPort = 23,
                phoneIp = "10.78.95.1",
                httpPort = 8088
            )
        )

        assertTrue(result.succeeded)
        assertTrue(result.launched)
        assertEquals("1.0.1", result.installedVersion)
        assertEquals(
            listOf(
                PluginDeployState.Preparing,
                PluginDeployState.Installing,
                PluginDeployState.Launching,
                PluginDeployState.Completed("1.0.1", true)
            ),
            states
        )
        assertEquals(
            listOf(
                CarHelperDeployer.CLEANUP_OLD_ROOT_SERVICE_CMD,
                "am start -n com.flymeauto.carhelper/.MainActivity"
            ),
            launchedCommands
        )
        assertEquals(
            "P1-02: 应先完成安装成功，再清理旧 RootServiceMain，最后拉起新版界面",
            listOf("install", "cleanup", "launch"),
            events
        )
        assertNotNull(capturedFile)
        assertFalse("部署完成后私有缓存 APK 必须立即清理", capturedFile!!.exists())
    }

    @Test
    fun oneClickDeployerStopsBeforeLaunchWhenInstallFails() {
        val fakeApk = ByteArray(1024) { 1 }
        val metaJson = buildMetaJson(sha256 = sha256(fakeApk), sizeBytes = fakeApk.size.toLong())
        val cacheDir = tmp.newFolder("deploy_fail")
        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(metaJson.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException(path)
                }
            },
            cacheDirProvider = { cacheDir }
        )

        val states = mutableListOf<PluginDeployState>()
        val executedCommands = mutableListOf<String>()
        val fakeTelnet = object : TelnetTransport {
            override fun connect(onBanner: (String) -> Unit) = Unit
            override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult {
                executedCommands.add(command)
                return ShellResult(0, "")
            }
            override fun close() = Unit
        }
        val deployer = CarHelperDeployer(
            embeddedProvider = provider,
            installExecutor = {
                InstallExecutionResult(
                    outcome = InstallOutcome.FAILED,
                    stage = InstallStage.TRANSFER,
                    message = "连接超时",
                    remotePath = null,
                    installInvoked = false
                )
            },
            telnetFactory = { _, _ -> fakeTelnet },
            onStateChanged = { states.add(it) }
        )

        val result = deployer.deploy(
            PluginDeployRequest(
                carIp = "10.78.95.173",
                telnetPort = 23,
                phoneIp = "10.78.95.1",
                httpPort = 8088
            )
        )

        assertFalse(result.succeeded)
        assertTrue(
            "P1-02: 传输/安装失败时不得提前杀旧 RootServiceMain 也不得调用 am start",
            executedCommands.isEmpty()
        )
        assertEquals(PluginDeployState.Preparing, states[0])
        assertEquals(PluginDeployState.Installing, states[1])
        assertTrue(states[2] is PluginDeployState.Failed)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    @Test
    fun oneClickDeployerIgnoresPreCleanupTelnetErrorAndStillSucceeds() {
        val fakeApk = ByteArray(1024) { 5 }
        val metaJson = buildMetaJson(versionName = "1.0.2", versionCode = 3L, sha256 = sha256(fakeApk), sizeBytes = fakeApk.size.toLong())
        val cacheDir = tmp.newFolder("deploy_cleanup_err")
        val provider = EmbeddedCarHelperProvider(
            openAsset = { path ->
                when (path) {
                    EmbeddedCarHelperProvider.ASSET_META_PATH -> ByteArrayInputStream(metaJson.toByteArray(Charsets.UTF_8))
                    EmbeddedCarHelperProvider.ASSET_APK_PATH -> ByteArrayInputStream(fakeApk)
                    else -> throw IllegalArgumentException(path)
                }
            },
            cacheDirProvider = { cacheDir }
        )

        var telnetCalls = 0
        val deployer = CarHelperDeployer(
            embeddedProvider = provider,
            installExecutor = {
                InstallExecutionResult(
                    outcome = InstallOutcome.SUCCESS,
                    stage = InstallStage.INSTALL,
                    message = "安装成功",
                    remotePath = "/data/local/tmp/l6dl_test.apk",
                    installInvoked = true
                )
            },
            telnetFactory = { _, _ ->
                telnetCalls++
                if (telnetCalls == 1) {
                    error("pre-cleanup transient telnet error")
                }
                object : TelnetTransport {
                    override fun connect(onBanner: (String) -> Unit) = Unit
                    override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult =
                        ShellResult(0, "Starting: Intent { cmp=com.flymeauto.carhelper/.MainActivity }")
                    override fun close() = Unit
                }
            }
        )

        val result = deployer.deploy(
            PluginDeployRequest(
                carIp = "10.78.95.173",
                telnetPort = 23,
                phoneIp = "10.78.95.1",
                httpPort = 8088
            )
        )

        assertTrue(result.succeeded)
        assertTrue(result.launched)
        assertEquals(2, telnetCalls)
    }

    @Test
    fun uiFormatterProducesHumanFriendlyCopyWithZeroJargonAndSmartUpgradeLabels() {
        // 1. Version comparison & smart upgrade label
        assertTrue(CarHelperUiFormatter.compareVersions("1.0.2", "1.0.1") > 0)
        assertEquals(0, CarHelperUiFormatter.compareVersions("v1.0.1", "1.0.1"))
        assertTrue(CarHelperUiFormatter.shouldOfferUpgrade("1.0.2", "1.0.1"))
        assertFalse(CarHelperUiFormatter.shouldOfferUpgrade("1.0.1", "1.0.1"))
        assertEquals(
            "一键升级车机插件（v1.0.2）",
            CarHelperUiFormatter.primaryDeployButtonLabel("1.0.2", "1.0.1", isPaired = true)
        )
        assertEquals(
            "一键部署车机插件",
            CarHelperUiFormatter.primaryDeployButtonLabel("1.0.1", null, isPaired = false)
        )

        // 2. Entry & Overview states
        val undeployed = CarHelperUiFormatter.formatEntry(null, null, awaitingPair = false)
        assertEquals("未部署", undeployed.badgeText)
        assertEquals(CarHelperBadgeTone.UNDEPLOYED, undeployed.badgeTone)

        val pending = CarHelperUiFormatter.formatEntry(null, null, awaitingPair = true)
        assertEquals("待配对", pending.badgeText)
        assertEquals(CarHelperBadgeTone.PENDING_PAIR, pending.badgeTone)

        val pairing = CarHelperPairing("10.78.95.173", 18623, "a".repeat(64), "dev_abc123", 1700000000L)
        val status = CarHelperStatus(
            model = "银河 L6",
            androidId = "id123",
            pluginVersion = "1.0.0",
            port = 18623,
            lanAddresses = listOf("10.78.95.173"),
            pairedCount = 1,
            rootServiceState = "CONNECTED",
            rootServiceUid = 0,
            adbConnected = true,
            tlsPort = 40707,
            hasPersistentKey = true,
            adbKeysState = "INJECTED",
            adbShellUid = 0,
            adbStage = "已连接",
            adbLastError = ""
        )

        val connectedEntry = CarHelperUiFormatter.formatEntry(pairing, status, awaitingPair = false)
        assertEquals("已连接", connectedEntry.badgeText)
        assertEquals(CarHelperBadgeTone.CONNECTED, connectedEntry.badgeTone)

        val overview = CarHelperUiFormatter.formatOverview(
            pairing = pairing,
            status = status,
            statusError = null,
            carHost = "10.78.95.173",
            embeddedVersion = "1.0.1",
            awaitingPair = false
        )
        assertEquals("已就绪 (Root)", overview.adbSummary)
        assertEquals("一键升级车机插件（v1.0.1）", overview.deployButtonLabel)
        assertNotNull(overview.upgradeNotice)
        assertEquals("10.78.95.173", overview.addressSummary)

        val progressTexts = listOfNotNull(
            CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Preparing),
            CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Installing),
            CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Launching),
            CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Completed("1.0.1", true)),
            CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Failed("网络不可达")),
            CarHelperUiFormatter.formatDeployHint("1.0.1"),
            CarHelperUiFormatter.formatHomeChannelHint(pairing, status),
            CarHelperUiFormatter.formatHomeChannelHint(null, null),
            undeployed.subtitle,
            pending.subtitle,
            connectedEntry.subtitle,
            overview.versionSummary,
            overview.adbSummary,
            overview.addressSummary,
            overview.upgradeNotice,
            overview.deployButtonLabel
        )
        assertNull(CarHelperUiFormatter.formatDeployProgress(PluginDeployState.Idle))

        val forbiddenTokens = listOf("deviceId", "Bearer", "Token", "Telnet+HTTP", "HTTP")
        for (text in progressTexts) {
            for (forbidden in forbiddenTokens) {
                assertFalse(
                    "界面文案不应透出底层技术黑话 '$forbidden'，实际内容: $text",
                    text.contains(forbidden, ignoreCase = true)
                )
            }
        }
    }
}
