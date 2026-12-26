package com.flymeauto.apkinstaller

import android.content.Context
import android.net.Uri
import dadb.Dadb
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.source
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ConnectionMode {
    CAR_HELPER,
    ADB,
    TELNET_HTTP
}

enum class InstallStage {
    CONNECT,
    TRANSFER,
    VERIFY,
    INSTALL,
    CLEANUP
}

enum class InstallOutcome {
    SUCCESS,
    FAILED,
    UNCERTAIN,
    CANCELLED
}

data class InstallConfig(
    val mode: ConnectionMode,
    val carIp: String,
    val carPort: Int,
    val phoneIp: String,
    val httpPort: Int,
    val apkUri: Uri?,
    val apkName: String,
    val apkSize: Long,
    val userId: String,
    val cleanupAfterInstall: Boolean,
    val preferredIface: String? = null,
    val phoneIpManuallyEdited: Boolean = false,
    val apkFile: File? = null,
    val snapshotSha: String? = null,
    val grantAllPermissions: Boolean = false,
    val apkPermissionProfile: ApkPermissionProfile? = null,
    val helperPairing: CarHelperPairing? = null,
    val helperStatus: CarHelperStatus? = null,
    val onUnauthorized: (() -> Unit)? = null,
    val onProgressStatus: ((String) -> Unit)? = null
)

data class InstallExecutionResult(
    val outcome: InstallOutcome,
    val stage: InstallStage,
    val message: String,
    val remotePath: String?,
    val installInvoked: Boolean,
    val cleanupAttempted: Boolean = false,
    val cleanupSucceeded: Boolean? = null,
    val permissionReport: PermissionGrantReportSummary? = null
)

interface AdbTransferClient : Closeable {
    fun push(source: Source, remotePath: String, mode: Int, lastModifiedMs: Long)
    fun shell(command: String): ShellResult
}

interface HttpServerHandle : Closeable {
    val accessToken: String
    val boundAddressDescription: String
    fun start()
    fun buildTargetUrl(phoneHost: String): String
    fun buildRedactedUrl(phoneHost: String): String
    fun getTargetTransferRecord(): TargetTransferRecord?
    fun invalidateToken()
}

private class RealAdbTransferClient(private val dadb: Dadb) : AdbTransferClient {
    override fun push(source: Source, remotePath: String, mode: Int, lastModifiedMs: Long) {
        dadb.push(source, remotePath, mode, lastModifiedMs)
    }

    override fun shell(command: String): ShellResult {
        val resp = dadb.shell(command)
        return ShellResult(resp.exitCode, resp.allOutput.trim())
    }

    override fun close() {
        dadb.close()
    }
}

private class RealHttpServerHandle(private val delegate: LocalApkHttpServer) : HttpServerHandle {
    override val accessToken: String get() = delegate.accessToken
    override val boundAddressDescription: String get() = delegate.boundAddressDescription
    override fun start() = delegate.start()
    override fun buildTargetUrl(phoneHost: String): String = delegate.buildTargetUrl(phoneHost)
    override fun buildRedactedUrl(phoneHost: String): String = delegate.buildRedactedUrl(phoneHost)
    override fun getTargetTransferRecord(): TargetTransferRecord? = delegate.getTargetTransferRecord()
    override fun invalidateToken() = delegate.invalidateToken()
    override fun close() = delegate.close()
}

/**
 * 负责双模式（ADB 无线 / Telnet+HTTP）推送 APK 以及 Flyme Auto 专属防拦截安装校验逻辑。
 * - 严格门禁：传输失败、字节不一致、摘要不一致或校验命令不可信时，绝对不进入安装阶段；
 * - 按任务隔离车机临时路径（/data/local/tmp/l6dl_<taskId>.apk）；
 * - 传完立即停服并销毁临时凭证，所有日志与回显自动脱敏；
 * - 安装命令已发出后若断线，标记结果未确认并保留临时文件，不自动重试。
 */
class CarInstallerEngine internal constructor(
    private val openApkStream: (InstallConfig) -> InputStream?,
    private val adbFactory: (host: String, port: Int, log: (String) -> Unit) -> AdbTransferClient,
    private val telnetFactory: (host: String, port: Int) -> TelnetTransport,
    private val httpServerFactory: (
        config: InstallConfig,
        bindHost: String,
        allowedRemoteHost: String,
        log: (String) -> Unit,
        onError: (String) -> Unit
    ) -> HttpServerHandle,
    private val localIpResolver: (targetHost: String, preferredIface: String?) -> Pair<String?, String>,
    private val log: (String) -> Unit,
    private val isCancelled: () -> Boolean = { false },
    private val onResourceOpened: (Closeable) -> Unit = {},
    private val onResourceClosed: (Closeable) -> Unit = {},
    private val onSecretRegistered: (String) -> Unit = {},
    private val onSecretUnregistered: (String) -> Unit = {},
    private val carHelperClient: CarHelperClient = CarHelperClient()
) {
    constructor(
        context: Context,
        log: (String) -> Unit,
        isCancelled: () -> Boolean = { false },
        onResourceOpened: (Closeable) -> Unit = {},
        onResourceClosed: (Closeable) -> Unit = {},
        onSecretRegistered: (String) -> Unit = {},
        onSecretUnregistered: (String) -> Unit = {}
    ) : this(
        openApkStream = { cfg ->
            when {
                cfg.apkFile != null -> FileInputStream(cfg.apkFile)
                cfg.apkUri != null -> context.contentResolver.openInputStream(cfg.apkUri)
                else -> throw IllegalStateException("未选择本地 APK 文件")
            }
        },
        adbFactory = { host, port, logger ->
            val keyPair = AdbIdentityStore.loadOrGenerateCarAdbKeyPair(context, logger)
            RealAdbTransferClient(Dadb.create(host, port, keyPair))
        },
        telnetFactory = { host, port -> TelnetClient(host, port) },
        httpServerFactory = { cfg, bindHost, allowedRemoteHost, logger, onError ->
            val server = when {
                cfg.apkFile != null -> LocalApkHttpServer(
                    openApkStream = { FileInputStream(cfg.apkFile) },
                    apkSize = cfg.apkSize,
                    port = cfg.httpPort,
                    bindHost = bindHost,
                    allowedRemoteHost = allowedRemoteHost,
                    allowSameIpv6Prefix64 = true,
                    log = logger,
                    onTargetTransferError = onError
                )
                cfg.apkUri != null -> LocalApkHttpServer(
                    context = context,
                    apkUri = cfg.apkUri,
                    apkSize = cfg.apkSize,
                    port = cfg.httpPort,
                    bindHost = bindHost,
                    allowedRemoteHost = allowedRemoteHost,
                    allowSameIpv6Prefix64 = true,
                    log = logger,
                    onTargetTransferError = onError
                )
                else -> throw IllegalStateException("未选择本地 APK 文件")
            }
            RealHttpServerHandle(server)
        },
        localIpResolver = { targetHost, preferredIface ->
            LocalApkHttpServer.detectLocalIpForTarget(
                targetHost = targetHost,
                preferredIface = preferredIface,
                preferIpv6 = LocalApkHttpServer.isIpv6(targetHost)
            )
        },
        log = log,
        isCancelled = isCancelled,
        onResourceOpened = onResourceOpened,
        onResourceClosed = onResourceClosed,
        onSecretRegistered = onSecretRegistered,
        onSecretUnregistered = onSecretUnregistered
    )

    fun execute(config: InstallConfig): InstallExecutionResult {
        if (config.userId.trim().ifBlank { "0" } != "0" || config.carPort !in 1..65535)
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, "仅允许用户 0 和有效端口", null, false)
        val cleanCarHost = LocalApkHttpServer.normalizeHost(config.carIp)
        if (cleanCarHost.isBlank()) {
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.CONNECT,
                message = "目标车机地址为空，禁止发起连接。",
                remotePath = null,
                installInvoked = false
            )
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(8).lowercase()
        val remoteApkPath = "/data/local/tmp/l6dl_${taskId}.apk"
        val carDisplay = "${LocalApkHttpServer.formatHostForUrl(cleanCarHost)}:${config.carPort}"
        val ipVer = if (LocalApkHttpServer.isIpv6(cleanCarHost)) "IPv6" else "IPv4"

        val modeLabel = when (config.mode) {
            ConnectionMode.CAR_HELPER -> "车机插件 L6Helper（免远程 ADB）"
            ConnectionMode.ADB -> "无线 ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet + HTTP 传包"
        }
        log("========================================")
        log("开始任务 #$taskId | 模式: $modeLabel ($ipVer)")
        log("目标车机: $carDisplay")
        log("所选 APK: ${config.apkName} (${formatSize(config.apkSize)})")
        if (config.mode != ConnectionMode.CAR_HELPER) {
            log("本次临时路径: $remoteApkPath")
        }
        if (config.userId.isNotBlank()) {
            log("指定 --user: ${config.userId}")
        }

        val normalizedConfig = config.copy(carIp = cleanCarHost)
        return when (normalizedConfig.mode) {
            ConnectionMode.CAR_HELPER -> runCarHelperFlow(normalizedConfig)
            ConnectionMode.ADB -> runAdbFlow(normalizedConfig, remoteApkPath)
            ConnectionMode.TELNET_HTTP -> runTelnetHttpFlow(normalizedConfig, remoteApkPath)
        }
    }

    private fun runCarHelperFlow(config: InstallConfig): InstallExecutionResult {
        // S01: 移除无 pairing 的裸 token 路径，强制使用已绑定目标与身份的 CarHelperPairing
        val pairing = config.helperPairing
        if (pairing == null || pairing.token.trim().length < 32) {
            val msg = "尚未与车机插件完成配对，请先在「更多能力 → 车机插件（L6Helper）」输入 6 位配对码完成绑定。"
            log("[插件] ❌ $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.CONNECT,
                message = msg,
                remotePath = null,
                installInvoked = false
            )
        }
        if (!pairing.matchesTarget(config.carIp, config.carPort)) {
            val msg = "目标地址已变更（已配对 ${pairing.host}:${pairing.port}，当前 ${config.carIp}:${config.carPort}），已禁止携带旧凭证发送请求，请重新配对。"
            log("[插件] 🚫 $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.CONNECT,
                message = "目标地址已变更，请重新配对",
                remotePath = null,
                installInvoked = false
            )
        }

        // S14: 若已知车机插件能力集过旧，明确提示先升级插件
        val knownStatus = config.helperStatus
        if (knownStatus != null) {
            if (!knownStatus.capabilities.asyncInstall ||
                (config.grantAllPermissions && !knownStatus.capabilities.grantAllPermissions)
            ) {
                val msg = "当前车机插件版本过旧（v${knownStatus.pluginVersion}），不支持异步安装队列或全量权限授予，请先前往「车机插件」一键升级至新版 L6Helper。"
                log("[插件] ⚠️ $msg")
                return InstallExecutionResult(
                    outcome = InstallOutcome.FAILED,
                    stage = InstallStage.CONNECT,
                    message = msg,
                    remotePath = null,
                    installInvoked = false
                )
            }
        }

        val token = pairing.token.trim()
        onSecretRegistered(token)
        try {
            checkNotCancelled()
            val res = carHelperClient.installApk(
                rawHost = config.carIp,
                port = config.carPort,
                pairing = pairing,
                apkName = config.apkName,
                openStream = { openApkStream(config) },
                expectedSha256 = config.snapshotSha,
                grantAllPermissions = config.grantAllPermissions,
                isCancelled = isCancelled,
                log = log,
                onStageUpdate = { stageText -> config.onProgressStatus?.invoke(stageText) },
                onConnectionOpened = onResourceOpened,
                onConnectionClosed = onResourceClosed,
                onUnauthorized = config.onUnauthorized
            )
            if (res.output.isNotBlank()) {
                res.output.lines().forEach { line ->
                    if (line.isNotBlank()) log("[车机] $line")
                }
            }
            res.permissionReport?.let { report ->
                log("[权限] 车机赋权汇总：${report.summary}")
                for (item in report.items) {
                    log("  - [${item.category}] ${item.name}: ${item.status} (${item.detail})")
                }
            }
            return when {
                res.ok -> {
                    val permSuffix = res.permissionReport?.let { "；权限：${it.summary}" }
                        ?: "（默认仅授予基础运行时权限 -g）"
                    log("[插件] ✅ 安装成功（通道=${res.via}，SHA-256 校验通过，临时文件已清理=${res.cleanedUp}）$permSuffix")
                    InstallExecutionResult(
                        outcome = InstallOutcome.SUCCESS,
                        stage = InstallStage.INSTALL,
                        message = "车机插件安装成功（via ${res.via.ifBlank { "adb_shell" }}）$permSuffix",
                        remotePath = null,
                        installInvoked = true,
                        cleanupAttempted = true,
                        cleanupSucceeded = res.cleanedUp,
                        permissionReport = res.permissionReport
                    )
                }
                res.uncertain || res.outcome == "UNCERTAIN" -> {
                    val detail = res.error.ifBlank { "车机安装任务已入队但结果未确认，请在车机核实" }
                    log("[插件] ⚠️ $detail")
                    InstallExecutionResult(
                        outcome = InstallOutcome.UNCERTAIN,
                        stage = InstallStage.INSTALL,
                        message = detail,
                        remotePath = null,
                        installInvoked = true,
                        cleanupAttempted = false,
                        cleanupSucceeded = null,
                        permissionReport = res.permissionReport
                    )
                }
                else -> {
                    val detail = res.error.ifBlank {
                        InstallErrorTranslator.explain(res.installErrorCode, res.output, res.exitCode)
                    }
                    log("[插件] ❌ 安装失败: $detail")
                    InstallExecutionResult(
                        outcome = InstallOutcome.FAILED,
                        stage = InstallStage.INSTALL,
                        message = "车机插件安装失败: $detail",
                        remotePath = null,
                        installInvoked = res.exitCode != -1 || !res.jobId.isNullOrBlank(),
                        cleanupAttempted = true,
                        cleanupSucceeded = res.cleanedUp,
                        permissionReport = res.permissionReport
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: CarHelperIdentityMismatchException) {
            config.onUnauthorized?.invoke()
            val msg = e.message ?: "车机设备身份不匹配，已拒绝发送或继续使用旧配对凭证，请重新配对。"
            log("[插件] 🚫 $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.CONNECT,
                message = msg,
                remotePath = null,
                installInvoked = false
            )
        } catch (e: CarHelperApiException) {
            if (e.statusCode == 401) {
                config.onUnauthorized?.invoke()
            }
            val msg = if (e.statusCode == 401) {
                "车机配对凭证已失效 (HTTP 401)，请前往「车机插件」重新输入 6 位配对码。"
            } else {
                "车机插件拒绝或返回异常 (HTTP ${e.statusCode}): ${e.message}"
            }
            log("[插件] ❌ $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = if (e.statusCode == 401 || e.statusCode == 403) InstallStage.CONNECT else InstallStage.TRANSFER,
                message = msg,
                remotePath = null,
                installInvoked = false
            )
        } catch (e: Exception) {
            val msg = "车机插件传输或安装异常: ${e.message ?: e.javaClass.simpleName}"
            log("[插件] ❌ $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.TRANSFER,
                message = msg,
                remotePath = null,
                installInvoked = false
            )
        } finally {
            onSecretUnregistered(token)
        }
    }

    private fun runAdbFlow(config: InstallConfig, remoteApkPath: String): InstallExecutionResult {
        val displayAddr = "${LocalApkHttpServer.formatHostForUrl(config.carIp)}:${config.carPort}"
        log("[ADB] 正在连接控制通道 $displayAddr ...")
        log("[ADB] 提示：若车机首次连接弹出 ADB 授权框，请在车机屏幕上点击允许。")

        val adb: AdbTransferClient = try {
            checkNotCancelled()
            adbFactory(config.carIp, config.carPort, log).also { onResourceOpened(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "ADB 控制连接失败: ${e.message ?: e.javaClass.simpleName}"
            log("[ADB] ❌ $msg")
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
        }

        try {
            log("[ADB] ✅ 控制连接与认证成功")
            val runShell: (String) -> ShellResult = { cmd ->
                val resp = adb.shell(cmd)
                val combined = resp.output.trim()
                if (combined.isNotEmpty()) {
                    combined.lines().forEach { line -> log("[车机] $line") }
                }
                ShellResult(resp.exitCode, combined)
            }

            // 清理同路径残留（按任务隔离，只清理本次路径）
            runShell("rm -f \"$remoteApkPath\"")

            log("[ADB] 正在通过 ADB sync 推送 APK 至 $remoteApkPath ...")
            val inputStream = try {
                openApkStream(config)
            } catch (e: Exception) {
                val msg = "无法读取所选 APK 文件流: ${e.message ?: e.javaClass.simpleName}"
                log("[ADB] ❌ $msg")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.TRANSFER, msg, remoteApkPath, installInvoked = false)
            } ?: run {
                val msg = "无法读取所选 APK 文件流（返回为空）"
                log("[ADB] ❌ $msg")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.TRANSFER, msg, remoteApkPath, installInvoked = false)
            }

            var totalBytes = 0L
            var eofReached = false
            val digest = MessageDigest.getInstance("SHA-256")

            try {
                inputStream.use { rawStream ->
                    onResourceOpened(rawStream)
                    try {
                        val rawSource = rawStream.source()
                        var nextLogAt = 2L * 1024 * 1024
                        val progressSource = object : ForwardingSource(rawSource) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                checkNotCancelled()
                                val read = super.read(sink, byteCount)
                                if (read == -1L) {
                                    eofReached = true
                                } else if (read > 0L) {
                                    val tmp = Buffer()
                                    sink.copyTo(tmp, sink.size - read, read)
                                    digest.update(tmp.readByteArray())
                                    totalBytes += read
                                    if (totalBytes >= nextLogAt) {
                                        val mb = totalBytes / (1024.0 * 1024.0)
                                        if (config.apkSize > 0) {
                                            val pct = (totalBytes * 100 / config.apkSize).coerceAtMost(100)
                                            log("[ADB] 推送进度: ${"%.1f".format(mb)} MB ($pct%)")
                                        } else {
                                            log("[ADB] 已推送: ${"%.1f".format(mb)} MB")
                                        }
                                        nextLogAt += 2L * 1024 * 1024
                                    }
                                }
                                return read
                            }
                        }

                        adb.push(progressSource, remoteApkPath, 420, System.currentTimeMillis())
                    } finally {
                        onResourceClosed(rawStream)
                    }
                }
            } catch (ce: CancellationException) {
                val cleanupRes = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "任务已取消")
                throw ce.also {
                    log("[取消] ADB 推送已中止（清理结果: ${formatCleanupStatus(cleanupRes)}）")
                }
            } catch (e: Exception) {
                val msg = "ADB 推送传输失败（阶段: TRANSFER，已写入 $totalBytes 字节）: ${e.message ?: e.javaClass.simpleName}"
                log("[ADB] ❌ $msg，已中止安装路径（未调用安装命令）")
                val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "传输失败")
                return InstallExecutionResult(
                    outcome = InstallOutcome.FAILED,
                    stage = InstallStage.TRANSFER,
                    message = msg,
                    remotePath = remoteApkPath,
                    installInvoked = false,
                    cleanupAttempted = config.cleanupAfterInstall,
                    cleanupSucceeded = cleanupOk
                )
            }

            val localSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            log("[ADB] 推送完成，共读取 $totalBytes 字节 (${formatSize(totalBytes)})，EOF=$eofReached")

            return verifyAndInstallOnCar(
                config = config,
                remoteApkPath = remoteApkPath,
                transferredBytes = totalBytes,
                eofReached = eofReached,
                localSha256 = localSha256,
                runShell = runShell
            )
        } finally {
            onResourceClosed(adb)
            try {
                adb.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun runTelnetHttpFlow(config: InstallConfig, remoteApkPath: String): InstallExecutionResult {
        // T04: 在 trim / 去括号前检查用户原始 phoneIp 输入，拒绝单边括号与首尾控制字符
        val rawPhoneIp = if (config.phoneIp.isNotEmpty()) {
            if (!LocalApkHttpServer.isValidNumericIpLiteral(config.phoneIp)) {
                val msg = "手机回传地址格式非法（仅允许纯数字 IPv4/IPv6，禁止单边括号、控制字符与特殊符号）：${config.phoneIp}"
                log("[网络] ❌ $msg")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
            }
            LocalApkHttpServer.normalizeHost(config.phoneIp)
        } else {
            val (detected, reason) = localIpResolver(config.carIp, config.preferredIface)
            if (!detected.isNullOrBlank()) {
                log("[网络] 自动选定本机回传地址: $detected（来源: $reason）")
            }
            detected.orEmpty()
        }

        if (rawPhoneIp.isBlank()) {
            val msg = "未能识别手机本机 IP，请点击「刷新IP」或手动填写手机 IPv6/IPv4 地址。"
            log("[网络] ❌ $msg")
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
        }
        if (!LocalApkHttpServer.isValidNumericIpLiteral(rawPhoneIp)) {
            val msg = "手机回传地址格式非法（仅允许纯数字 IPv4/IPv6，禁止控制字符与特殊符号）：$rawPhoneIp"
            log("[网络] ❌ $msg")
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
        }

        val httpWorkerError = AtomicReference<String?>(null)
        val server = httpServerFactory(
            config,
            rawPhoneIp,
            config.carIp,
            log
        ) { err ->
            httpWorkerError.set(err)
        }

        onSecretRegistered(server.accessToken)
        onResourceOpened(server)

        var telnet: TelnetTransport? = null
        try {
            checkNotCancelled()
            try {
                server.start()
            } catch (e: Exception) {
                val msg = "启动本地临时 HTTP 服务失败: ${e.message ?: e.javaClass.simpleName}"
                log("[HTTP] ❌ $msg")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
            }

            val realApkUrl = server.buildTargetUrl(rawPhoneIp)
            val redactedUrl = server.buildRedactedUrl(rawPhoneIp)
            log("[HTTP] 本地服务已就绪，监听 ${server.boundAddressDescription}，路径: $redactedUrl")

            val carDisplay = "${LocalApkHttpServer.formatHostForUrl(config.carIp)}:${config.carPort}"
            log("[Telnet] 正在连接控制通道 $carDisplay ...")
            val tc = try {
                checkNotCancelled()
                telnetFactory(config.carIp, config.carPort).also {
                    telnet = it
                    onResourceOpened(it)
                    it.connect { banner ->
                        log("[Telnet] ✅ 控制连接成功，车机响应:\n$banner")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val msg = "Telnet 控制连接失败: ${e.message ?: e.javaClass.simpleName}"
                log("[Telnet] ❌ $msg")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.CONNECT, msg, remoteApkPath, installInvoked = false)
            }

            val runRedactedShell: (String) -> ShellResult = { cmd ->
                tc.exec(cmd, timeoutMs = 300_000) { line ->
                    log("[车机] ${LogBuffer.redactUrlToken(line, server.accessToken)}")
                }
            }

            log("[Telnet] 通知车机拉取 APK: $redactedUrl")
            val downloadCmd = buildString {
                append("rm -f \"$remoteApkPath\"; ")
                append("if command -v curl >/dev/null 2>&1; then ")
                append("curl -g -fSL -o \"$remoteApkPath\" \"$realApkUrl\" 2>&1; ")
                append("elif command -v wget >/dev/null 2>&1; then ")
                append("wget -O \"$remoteApkPath\" \"$realApkUrl\" 2>&1; ")
                append("elif command -v busybox >/dev/null 2>&1; then ")
                append("busybox wget -O \"$remoteApkPath\" \"$realApkUrl\" 2>&1; ")
                append("else echo \"ERROR: 车机未找到 curl 或 wget\"; exit 127; fi")
            }

            val dlResult = try {
                checkNotCancelled()
                runRedactedShell(downloadCmd)
            } catch (ce: CancellationException) {
                closeServerQuietly(server)
                throw ce
            } catch (e: Exception) {
                closeServerQuietly(server)
                val safeErr = LogBuffer.redactUrlToken(e.message ?: e.javaClass.simpleName, server.accessToken)
                val msg = "车机拉取 APK 阶段异常（阶段: TRANSFER）: $safeErr"
                log("[Telnet] ❌ $msg，已中止安装路径（未调用安装命令）")
                return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.TRANSFER, msg, remoteApkPath, installInvoked = false)
            } finally {
                // 传完（或下载命令结束）立即停服并销毁凭证，无需等到安装结束
                closeServerQuietly(server)
                log("[HTTP] 临时 HTTP 服务已停止，访问凭证已失效")
            }

            val transferRecord = server.getTargetTransferRecord()
            log("[Telnet] 下载指令退出码: ${dlResult.exitCode}")
            if (transferRecord != null) {
                log("[HTTP] 文件回传状态: ${if (transferRecord.succeeded) "✅ 成功" else "❌ 失败"}（发送 ${transferRecord.bytesSent} 字节，EOF=${transferRecord.eofReached}）")
            } else {
                log("[HTTP] 文件回传状态: ❌ 未收到车机合法目标 GET 请求")
            }

            // 01 核心门禁：下载退出码非零 或 HTTP 文件回传失败 -> 立即中止，绝不进入校验/安装
            if (dlResult.exitCode != 0) {
                val safeTail = LogBuffer.redactUrlToken(dlResult.output.trim().takeLast(300), server.accessToken)
                val msg = "下载失败（阶段: TRANSFER，退出码: ${dlResult.exitCode}）" +
                    (if (safeTail.isNotBlank()) "，车机输出: $safeTail" else "") +
                    (httpWorkerError.get()?.let { "；HTTP 侧异常: $it" }.orEmpty())
                log("[传输失败] ❌ $msg，已中止安装（安装调用次数 = 0）")
                val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runRedactedShell, reason = "下载失败")
                return InstallExecutionResult(
                    outcome = InstallOutcome.FAILED,
                    stage = InstallStage.TRANSFER,
                    message = msg,
                    remotePath = remoteApkPath,
                    installInvoked = false,
                    cleanupAttempted = config.cleanupAfterInstall,
                    cleanupSucceeded = cleanupOk
                )
            }

            if (transferRecord == null || !transferRecord.succeeded || !transferRecord.eofReached) {
                val reason = transferRecord?.errorMessage ?: httpWorkerError.get() ?: "未完成合法目标 GET 文件发送"
                val msg = "HTTP 文件回传未完整结束（阶段: TRANSFER）: $reason"
                log("[传输失败] ❌ $msg，已中止安装（安装调用次数 = 0）")
                val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runRedactedShell, reason = "HTTP 回传不完整")
                return InstallExecutionResult(
                    outcome = InstallOutcome.FAILED,
                    stage = InstallStage.TRANSFER,
                    message = msg,
                    remotePath = remoteApkPath,
                    installInvoked = false,
                    cleanupAttempted = config.cleanupAfterInstall,
                    cleanupSucceeded = cleanupOk
                )
            }

            return verifyAndInstallOnCar(
                config = config,
                remoteApkPath = remoteApkPath,
                transferredBytes = transferRecord.bytesSent,
                eofReached = transferRecord.eofReached,
                localSha256 = transferRecord.sha256Hex,
                runShell = runRedactedShell
            )
        } finally {
            closeServerQuietly(server)
            telnet?.let { tc ->
                onResourceClosed(tc)
                try {
                    tc.close()
                } catch (_: Exception) {
                }
            }
            onSecretUnregistered(server.accessToken)
        }
    }

    /**
     * 严格完整性校验 + Flyme Auto 防拦截安装 + 独立清理结果回报。
     * 注意：文件传输完整仅说明字节/摘要一致，不代表 APK 自身签名或兼容性一定可安装。
     */
    private fun installedMatches(pkg: String, sha: String, shell: (String) -> ShellResult): Boolean {
        if (!Regex("""[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+""").matches(pkg)) return false
        val result = shell("pm path --user 0 $pkg")
        val path = result.output.trim().removePrefix("package:")
        if (result.exitCode != 0 || !Regex("""/data/app/[a-zA-Z0-9._~=/+-]+/base\.apk""").matches(path)) return false
        val hash = shell("sha256sum '$path'")
        return hash.exitCode == 0 && hash.output.trim().substringBefore(' ') == sha
    }

    internal fun verifyAndInstallOnCar(
        config: InstallConfig,
        remoteApkPath: String,
        transferredBytes: Long,
        eofReached: Boolean,
        localSha256: String?,
        runShell: (String) -> ShellResult
    ): InstallExecutionResult {
        checkNotCancelled()

        // 1. 源流与本地传输计数校验（不再依赖 100KB 固定下限）
        if (!eofReached || transferredBytes <= 0L || (config.snapshotSha != null && config.snapshotSha != localSha256)) {
            val msg = "传输校验失败：本地文件流未完整读取或为空（transferredBytes=$transferredBytes, eof=$eofReached）"
            log("[校验] ❌ $msg，已中止安装")
            val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "本地流不完整")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.VERIFY,
                message = msg,
                remotePath = remoteApkPath,
                installInvoked = false,
                cleanupAttempted = config.cleanupAfterInstall,
                cleanupSucceeded = cleanupOk
            )
        }

        if (config.apkSize > 0L && transferredBytes != config.apkSize) {
            val msg = "传输校验失败：实际传输字节数 ($transferredBytes) 与源文件大小 (${config.apkSize}) 不一致"
            log("[校验] ❌ $msg，已中止安装")
            val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "传输字节数不一致")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.VERIFY,
                message = msg,
                remotePath = remoteApkPath,
                installInvoked = false,
                cleanupAttempted = config.cleanupAfterInstall,
                cleanupSucceeded = cleanupOk
            )
        }

        // 2. 车机端精确大小校验（使用唯一哨兵键，先核对退出码）
        val sizeTag = "l6sz_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        log("[校验] 正在核对车机端 $remoteApkPath 文件大小 ...")
        val checkCmd = "if [ -f \"$remoteApkPath\" ]; then s=\$(wc -c < \"$remoteApkPath\" 2>/dev/null | tr -d '[:space:]'); echo \"${sizeTag}=\${s}\"; else echo \"${sizeTag}=MISSING\"; fi"
        val checkRes = try {
            runShell(checkCmd)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "车机大小校验命令执行异常: ${e.message ?: e.javaClass.simpleName}"
            log("[校验] ❌ $msg，已中止安装")
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.VERIFY, msg, remoteApkPath, installInvoked = false)
        }

        val remoteBytes = parseStrictRemoteSize(checkRes, sizeTag)
        if (remoteBytes == null || remoteBytes <= 0L) {
            val msg = "车机端大小校验不可信或文件缺失（退出码=${checkRes.exitCode}，解析结果=${remoteBytes ?: "无效/缺失"}）"
            log("[校验] ❌ $msg，已中止安装")
            val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "车机大小校验失败")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.VERIFY,
                message = msg,
                remotePath = remoteApkPath,
                installInvoked = false,
                cleanupAttempted = config.cleanupAfterInstall,
                cleanupSucceeded = cleanupOk
            )
        }

        log("[校验] 车机端文件大小: $remoteBytes 字节 (${formatSize(remoteBytes)})")
        val expectedBytes = if (config.apkSize > 0L) config.apkSize else transferredBytes
        if (remoteBytes != expectedBytes) {
            val msg = "文件完整性校验失败：车机端大小 ($remoteBytes 字节) 与预期 ($expectedBytes 字节) 不一致，疑似截断"
            log("[校验] ❌ $msg，已中止安装")
            val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "车机文件大小不一致")
            return InstallExecutionResult(
                outcome = InstallOutcome.FAILED,
                stage = InstallStage.VERIFY,
                message = msg,
                remotePath = remoteApkPath,
                installInvoked = false,
                cleanupAttempted = config.cleanupAfterInstall,
                cleanupSucceeded = cleanupOk
            )
        }

        // 3. 若本地已算出 SHA-256，尝试车机端 sha256sum 摘要比对
        var shaVerified = false
        if (!localSha256.isNullOrBlank()) {
            val shaTag = "l6sha_${UUID.randomUUID().toString().replace("-", "").take(6)}"
            val shaCmd = "if command -v sha256sum >/dev/null 2>&1; then h=\$(sha256sum \"$remoteApkPath\" 2>/dev/null | awk '{print \$1}'); echo \"${shaTag}=\${h}\"; " +
                "elif command -v busybox >/dev/null 2>&1 && busybox sha256sum \"$remoteApkPath\" >/dev/null 2>&1; then h=\$(busybox sha256sum \"$remoteApkPath\" 2>/dev/null | awk '{print \$1}'); echo \"${shaTag}=\${h}\"; " +
                "else echo \"${shaTag}=UNAVAILABLE\"; fi"
            val shaRes = try {
                runShell(shaCmd)
            } catch (_: Exception) {
                null
            }

            if (shaRes != null && shaRes.exitCode == 0) {
                val parsedSha = parseStrictRemoteSha256(shaRes.output, shaTag)
                when {
                    parsedSha == "UNAVAILABLE" || parsedSha == null -> {
                        log("[校验] 车机未提供可用 sha256sum，已采用“源大小 + 本次传输计数 + 车机文件大小”一致性校验（仅证明传输完整，不保证 APK 本身可安装）。")
                    }
                    parsedSha.equals(localSha256, ignoreCase = true) -> {
                        shaVerified = true
                        log("[校验] ✅ 大小与 SHA-256 摘要双重校验通过（传输完整；接下来交由车机系统校验 APK 签名并安装）。")
                    }
                    else -> {
                        val msg = "SHA-256 摘要不一致！本地=${localSha256.take(12)}...，车机=${parsedSha.take(12)}..."
                        log("[校验] ❌ $msg，已中止安装")
                        val cleanupOk = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "SHA-256 不一致")
                        return InstallExecutionResult(
                            outcome = InstallOutcome.FAILED,
                            stage = InstallStage.VERIFY,
                            message = msg,
                            remotePath = remoteApkPath,
                            installInvoked = false,
                            cleanupAttempted = config.cleanupAfterInstall,
                            cleanupSucceeded = cleanupOk
                        )
                    }
                }
            } else {
                log("[校验] 车机摘要命令不可用，已采用“源大小 + 本次传输计数 + 车机文件大小”一致性校验（仅证明传输完整，不保证 APK 本身可安装）。")
            }
        }

        if (!shaVerified) {
            val sizeMode = if (config.apkSize > 0L) "源大小=${config.apkSize}" else "源大小未知(已确认读至EOF)"
            log("[校验] ✅ 传输大小校验通过（$sizeMode，本次传输=$transferredBytes，车机=$remoteBytes）")
        }

        // 4. 执行 Flyme Auto 绕过关键字拦截安装（统一带 -g 授予基础运行时权限）
        checkNotCancelled()
        val effectiveUser = "0"
        if (config.userId.trim().ifBlank { "0" } != effectiveUser)
            return InstallExecutionResult(InstallOutcome.FAILED, InstallStage.VERIFY, "仅允许用户 0", remoteApkPath, false)
        val bypassCmd = "a=in; b=stall; /system/bin/pm \${a}\${b} --user $effectiveUser -r -t -g \"$remoteApkPath\" 2>&1"

        log("[安装] 执行 Flyme Auto 绕过命令:")
        log(">> $bypassCmd")

        val installCommandSent = AtomicBoolean(true)
        val installRes = try {
            runShell(bypassCmd)
        } catch (ce: CancellationException) {
            log("[结果] ⚠️ 安装命令已发出后任务被取消，车机端可能仍在后台安装，结果未确认，已保留临时文件 $remoteApkPath（不自动重试）。")
            return InstallExecutionResult(
                outcome = InstallOutcome.UNCERTAIN,
                stage = InstallStage.INSTALL,
                message = "安装命令已发出后任务被取消，结果未确认，已保留临时文件。",
                remotePath = remoteApkPath,
                installInvoked = true,
                cleanupAttempted = false,
                cleanupSucceeded = null
            )
        } catch (e: Exception) {
            val msg = if (installCommandSent.get()) {
                "安装命令已发出但连接中断（${e.message ?: e.javaClass.simpleName}），结果未确认，请直接在车机端检查，不自动重试；已保留 $remoteApkPath 以防车机仍在读取。"
            } else {
                "安装执行失败: ${e.message ?: e.javaClass.simpleName}"
            }
            log("[结果] ⚠️ $msg")
            return InstallExecutionResult(
                outcome = InstallOutcome.UNCERTAIN,
                stage = InstallStage.INSTALL,
                message = msg,
                remotePath = remoteApkPath,
                installInvoked = true,
                cleanupAttempted = false,
                cleanupSucceeded = null
            )
        }

        log("[安装] 命令退出码: ${installRes.exitCode}")
        val verdict = evaluatePmInstallResult(installRes)
        val failExplanation = if (verdict == InstallOutcome.FAILED) {
            InstallErrorTranslator.explain(null, installRes.output, installRes.exitCode)
        } else {
            null
        }
        when (verdict) {
            InstallOutcome.SUCCESS -> log("[结果] ✅ 安装成功（退出码 0 且车机明确返回 Success）。")
            InstallOutcome.UNCERTAIN -> log("[结果] ⚠️ 安装结果未确认（退出码为 0，但未检测到明确的 Success/Failure 响应，请在车机端核实）。")
            InstallOutcome.FAILED -> log("[结果] ❌ $failExplanation")
            InstallOutcome.CANCELLED -> log("[结果] 任务已取消。")
        }

        // 4.5 & 5 (S07): 安装成功后权限授予若断线/异常/取消，必须保留“安装已成功”事实、单独记录赋权中断，并在 finally 中完成并核实临时包清理
        var permissionReport: PermissionGrantReportSummary? = null
        var cleanupAttempted = false
        var cleanupSucceeded: Boolean? = null
        try {
            if (verdict == InstallOutcome.SUCCESS && config.grantAllPermissions) {
                val profile = config.apkPermissionProfile
                try {
                    if (profile != null && config.snapshotSha != null &&
                        installedMatches(profile.packageName, config.snapshotSha, runShell)
                    ) {
                        log("[权限] 开始按 APK 清单 (${profile.packageName}) 逐项授予声明权限并回读校验 ...")
                        config.onProgressStatus?.invoke("正在赋予应用权限并回读...")
                        permissionReport = RemotePermissionGrantRunner.grantAllDeclared(
                            profile = profile,
                            userId = effectiveUser,
                            runShell = runShell,
                            log = log
                        )
                        for (item in permissionReport.items) {
                            log("  - [${item.category}] ${item.name}: ${item.status} (${item.detail})")
                        }
                    } else {
                        log("[权限] ⚠️ 清单缺失或系统安装包摘要核对失败，跳过高级权限自动授予（基础运行时权限已通过 -g 授予）。")
                        permissionReport = PermissionGrantReportSummary(
                            packageName = profile?.packageName.orEmpty(),
                            grantedCount = 0,
                            skippedCount = 0,
                            manualCount = 0,
                            failedCount = 1,
                            needsAppRestartHint = false,
                            summary = "安装已完成，但清单缺失或系统安装包摘要核对失败，已跳过高级权限授予",
                            items = listOf(
                                PermissionGrantReportItem(
                                    name = profile?.packageName.orEmpty().ifBlank { "verify" },
                                    category = "VERIFY",
                                    status = "FAILED",
                                    detail = "清单缺失或系统安装包摘要核对失败，已跳过高级权限授予"
                                )
                            )
                        )
                    }
                } catch (ce: CancellationException) {
                    val detail = "安装已成功，但权限授予阶段被取消（部分高级权限可能未生效）"
                    log("[权限] ⚠️ $detail")
                    permissionReport = PermissionGrantReportSummary(
                        packageName = profile?.packageName.orEmpty(),
                        grantedCount = 0,
                        skippedCount = 0,
                        manualCount = 0,
                        failedCount = 1,
                        needsAppRestartHint = false,
                        summary = detail,
                        items = listOf(
                            PermissionGrantReportItem(
                                name = profile?.packageName.orEmpty().ifBlank { "grant" },
                                category = "GRANT_INTERRUPTED",
                                status = "FAILED",
                                detail = detail
                            )
                        )
                    )
                } catch (e: Exception) {
                    val detail = "安装已成功，但权限授予阶段中断或失败: ${e.message ?: e.javaClass.simpleName}"
                    log("[权限] ⚠️ $detail")
                    permissionReport = PermissionGrantReportSummary(
                        packageName = profile?.packageName.orEmpty(),
                        grantedCount = 0,
                        skippedCount = 0,
                        manualCount = 0,
                        failedCount = 1,
                        needsAppRestartHint = false,
                        summary = detail,
                        items = listOf(
                            PermissionGrantReportItem(
                                name = profile?.packageName.orEmpty().ifBlank { "grant" },
                                category = "GRANT_INTERRUPTED",
                                status = "FAILED",
                                detail = detail
                            )
                        )
                    )
                }
            }
        } finally {
            if (config.cleanupAfterInstall) {
                if (verdict == InstallOutcome.UNCERTAIN) {
                    log("[清理] 安装结果未确认，为防止车机仍在读取临时文件，已保留 $remoteApkPath。")
                } else {
                    cleanupAttempted = true
                    cleanupSucceeded = attemptSafeCleanup(config, remoteApkPath, runShell, reason = "安装后清理")
                }
            }
        }

        val summaryMsg = when (verdict) {
            InstallOutcome.SUCCESS -> buildString {
                append("安装成功")
                if (permissionReport != null) {
                    append("；权限：${permissionReport.summary}")
                }
                if (cleanupAttempted && cleanupSucceeded == false) {
                    append("（但临时文件清理失败）")
                }
            }
            InstallOutcome.UNCERTAIN -> "安装结果未确认，请检查车机端"
            InstallOutcome.FAILED -> failExplanation ?: "车机安装失败（退出码 ${installRes.exitCode}）"
            InstallOutcome.CANCELLED -> "任务已取消"
        }

        return InstallExecutionResult(
            outcome = verdict,
            stage = InstallStage.INSTALL,
            message = summaryMsg,
            remotePath = remoteApkPath,
            installInvoked = true,
            cleanupAttempted = cleanupAttempted,
            cleanupSucceeded = cleanupSucceeded,
            permissionReport = permissionReport
        )
    }

    private fun attemptSafeCleanup(
        config: InstallConfig,
        remoteApkPath: String,
        runShell: (String) -> ShellResult,
        reason: String
    ): Boolean? {
        if (!config.cleanupAfterInstall) return null
        return try {
            log("[清理] ($reason) 正在删除本次临时文件 $remoteApkPath ...")
            val res = runShell("rm -f \"$remoteApkPath\" && [ ! -e \"$remoteApkPath\" ]")
            val ok = res.exitCode == 0
            if (ok) {
                log("[清理] ✅ 临时文件清理成功")
            } else {
                log("[清理] ⚠️ 临时文件清理失败（退出码 ${res.exitCode}），路径: $remoteApkPath")
            }
            ok
        } catch (e: Exception) {
            log("[清理] ⚠️ 临时文件清理异常: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun closeServerQuietly(server: HttpServerHandle) {
        server.invalidateToken()
        onResourceClosed(server)
        try {
            server.close()
        } catch (_: Exception) {
        }
    }

    private fun checkNotCancelled() {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("任务已由用户取消")
        }
    }

    private fun formatCleanupStatus(ok: Boolean?): String = when (ok) {
        true -> "已清理"
        false -> "清理失败"
        null -> "未执行清理"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "未知大小"
        return when {
            bytes >= 1024L * 1024L -> "${"%.2f".format(bytes / (1024.0 * 1024.0))} MB"
            bytes >= 1024L -> "${"%.1f".format(bytes / 1024.0)} KB"
            else -> "$bytes B"
        }
    }

    companion object {
        /**
         * 严格解析车机端大小校验结果：
         * 1. 校验命令退出码必须为 0；
         * 2. 只接受明确带有本次随机哨兵键 `tag=<纯数字>` 的行，避免误读提示符、命令回显或错误信息中的数字；
         * 3. 若出现多个不同数值或 `MISSING` 或非正整数，一律判为不可信（返回 null）。
         */
        fun parseStrictRemoteSize(result: ShellResult, sizeTag: String): Long? {
            if (result.exitCode != 0) return null
            val pattern = Regex("""(?:^|\s)${Regex.escape(sizeTag)}=(\d+|MISSING)(?:\s|$)""")
            val matches = pattern.findAll(result.output).toList()
            if (matches.isEmpty()) return null
            val values = matches.map { it.groupValues[1] }.distinct()
            if (values.size != 1) return null
            val v = values.first()
            if (v == "MISSING") return null
            return v.toLongOrNull()?.takeIf { it > 0L }
        }

        fun parseStrictRemoteSha256(output: String, shaTag: String): String? {
            val pattern = Regex("""(?:^|\s)${Regex.escape(shaTag)}=([0-9a-fA-F]{64}|UNAVAILABLE)(?:\s|$)""")
            val matches = pattern.findAll(output).map { it.groupValues[1] }.distinct().toList()
            if (matches.size != 1) return null
            return matches.first()
        }

        /**
         * 结合退出码与 pm 明确输出判定安装结果：
         * - 退出码非 0 或包含 Failure -> FAILED（即使输出中混有 Success 字样）；
         * - 退出码 0 且包含独立 Success 响应且不含 Failure -> SUCCESS；
         * - 退出码 0 但缺乏明确 Success/Failure 响应 -> UNCERTAIN。
         */
        fun evaluatePmInstallResult(res: ShellResult): InstallOutcome {
            val hasFailure = Regex("""(?im)(^|\s)Failure\b""").containsMatchIn(res.output)
            val hasSuccess = Regex("""(?im)^\s*Success\s*$""").containsMatchIn(res.output)
            return when {
                res.exitCode != 0 || hasFailure -> InstallOutcome.FAILED
                hasSuccess -> InstallOutcome.SUCCESS
                else -> InstallOutcome.UNCERTAIN
            }
        }
    }
}
