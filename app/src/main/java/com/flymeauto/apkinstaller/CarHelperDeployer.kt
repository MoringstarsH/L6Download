package com.flymeauto.apkinstaller

import android.net.Uri
import java.io.Closeable
import java.util.concurrent.CancellationException

sealed class PluginDeployState {
    object Idle : PluginDeployState()
    object Preparing : PluginDeployState()
    object Installing : PluginDeployState()
    object Launching : PluginDeployState()
    data class Completed(val versionName: String, val launched: Boolean) : PluginDeployState()
    data class Failed(val reason: String) : PluginDeployState()
}

data class PluginDeployRequest(
    val carIp: String,
    val telnetPort: Int,
    val phoneIp: String,
    val httpPort: Int,
    val preferredIface: String? = null,
    val phoneIpManuallyEdited: Boolean = false,
    val externalApkUri: Uri? = null,
    val externalApkMeta: ApkPackageMeta? = null
)

data class PluginDeployResult(
    val succeeded: Boolean,
    val installedVersion: String?,
    val launched: Boolean,
    val message: String
)

/**
 * 编排「一键部署车机插件」全自动三步闭环：
 * 1. 准备内置插件包（校验元数据与 SHA-256，解压至私有缓存并用完即删）；
 * 2. 推送并安装至车机（user 0，安装后自动清理临时文件）；
 * 3. 安装成功后自动执行 `am start -n com.flymeauto.carhelper/.MainActivity` 拉起车机端配对界面。
 */
class CarHelperDeployer(
    private val embeddedProvider: EmbeddedCarHelperProvider,
    private val installExecutor: (InstallConfig) -> InstallExecutionResult,
    private val telnetFactory: (host: String, port: Int) -> TelnetTransport,
    private val registerResource: (Closeable) -> Unit = {},
    private val unregisterResource: (Closeable) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    private val onStateChanged: (PluginDeployState) -> Unit = {}
) {

    fun deploy(request: PluginDeployRequest): PluginDeployResult {
        val cleanHost = LocalApkHttpServer.normalizeHost(request.carIp)
        if (cleanHost.isBlank()) {
            val reason = "请先在首页选择或填写车机地址"
            onStateChanged(PluginDeployState.Failed(reason))
            return PluginDeployResult(false, null, false, reason)
        }

        val isExternal = request.externalApkUri != null && request.externalApkMeta != null
        var prepared: PreparedEmbeddedApk? = null
        try {
            if (isCancelled()) throw CancellationException("部署已取消")
            onStateChanged(PluginDeployState.Preparing)

            val installConfig: InstallConfig
            val versionName: String
            if (isExternal) {
                val meta = requireNotNull(request.externalApkMeta)
                if (meta.packageName != ApkMetadataInspector.CAR_HELPER_PACKAGE) {
                    val reason = "所选外部文件不是 L6Helper 车机插件"
                    onStateChanged(PluginDeployState.Failed(reason))
                    return PluginDeployResult(false, null, false, reason)
                }
                versionName = meta.versionName
                log("[插件部署] 准备外部插件包：L6Helper v${meta.versionName} (${meta.displayName})")
                installConfig = InstallConfig(
                    mode = ConnectionMode.TELNET_HTTP,
                    carIp = cleanHost,
                    carPort = request.telnetPort,
                    phoneIp = request.phoneIp,
                    httpPort = request.httpPort,
                    apkUri = request.externalApkUri,
                    snapshotSha = meta.snapshotSha,
                    apkName = meta.displayName,
                    apkSize = meta.sizeBytes,
                    userId = "0",
                    cleanupAfterInstall = true,
                    preferredIface = request.preferredIface,
                    phoneIpManuallyEdited = request.phoneIpManuallyEdited
                )
            } else {
                log("[插件部署] 1/3 正在准备内置车机插件并校验完整性 ...")
                prepared = embeddedProvider.prepareApkFile().also { registerResource(it) }
                versionName = prepared.meta.versionName
                log(
                    "[插件部署] 内置插件就绪：L6Helper v${prepared.meta.versionName} " +
                        "(code=${prepared.meta.versionCode}, ${prepared.meta.sizeBytes} 字节)"
                )
                installConfig = InstallConfig(
                    mode = ConnectionMode.TELNET_HTTP,
                    carIp = cleanHost,
                    carPort = request.telnetPort,
                    phoneIp = request.phoneIp,
                    httpPort = request.httpPort,
                    apkUri = null,
                    apkFile = prepared.file,
                    apkName = "l6helper-v${prepared.meta.versionName}.apk",
                    apkSize = prepared.meta.sizeBytes,
                    userId = "0",
                    cleanupAfterInstall = true,
                    preferredIface = request.preferredIface,
                    phoneIpManuallyEdited = request.phoneIpManuallyEdited
                )
            }

            if (isCancelled()) throw CancellationException("部署已取消")
            onStateChanged(PluginDeployState.Installing)
            log("[插件部署] 2/3 正在推送安装 L6Helper v$versionName 至车机 ...")

            val installRes = installExecutor(installConfig)
            if (isCancelled()) throw CancellationException("部署已取消")
            if (installRes.outcome != InstallOutcome.SUCCESS) {
                val reason = installRes.message.ifBlank { "车机安装未成功" }
                log("[插件部署] 安装未成功：$reason")
                onStateChanged(PluginDeployState.Failed(reason))
                return PluginDeployResult(false, versionName, false, reason)
            }

            if (isCancelled()) throw CancellationException("部署已取消")
            onStateChanged(PluginDeployState.Launching)
            log("[插件部署] 3/3 安装完成，正在清理旧守护进程并拉起新版配对界面 ...")

            // 仅在新版安装成功后、拉起新版前清理旧 RootServiceMain（配合 starter.sh 双保险，避免传输/验签失败时误杀旧服务）
            cleanupOldRootServiceSilently(cleanHost, request.telnetPort)
            if (isCancelled()) throw CancellationException("部署已取消")

            val launched = launchCarHelperActivity(cleanHost, request.telnetPort)
            onStateChanged(PluginDeployState.Completed(versionName, launched))
            val msg = if (launched) {
                "部署成功，已在车机打开 L6Helper v$versionName，请输入屏幕上的 6 位配对码"
            } else {
                "L6Helper v$versionName 已安装完成，若车机未自动弹出界面请点「打开车机端界面」"
            }
            log("[插件部署] $msg")
            return PluginDeployResult(true, versionName, launched, msg)
        } catch (ce: CancellationException) {
            onStateChanged(PluginDeployState.Idle)
            throw ce
        } catch (e: Throwable) {
            val reason = e.message ?: e.javaClass.simpleName
            log("[插件部署] 部署失败：$reason")
            onStateChanged(PluginDeployState.Failed(reason))
            return PluginDeployResult(false, null, false, reason)
        } finally {
            prepared?.let {
                unregisterResource(it)
                it.close()
            }
        }
    }

    private fun cleanupOldRootServiceSilently(cleanHost: String, telnetPort: Int) {
        var telnet: TelnetTransport? = null
        try {
            telnet = telnetFactory(cleanHost, telnetPort).also { registerResource(it) }
            telnet.connect {}
            telnet.exec(CLEANUP_OLD_ROOT_SERVICE_CMD, timeoutMs = 8_000)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // 无旧进程或预清理异常时静默忽略，不阻断后续安装
        } finally {
            telnet?.let {
                unregisterResource(it)
                try {
                    it.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun launchCarHelperActivity(cleanHost: String, telnetPort: Int): Boolean {
        val telnet = telnetFactory(cleanHost, telnetPort).also { registerResource(it) }
        return try {
            telnet.connect {}
            val cmd = "am start -n ${ApkMetadataInspector.CAR_HELPER_MAIN_ACTIVITY}"
            log("[插件拉起] >> $cmd")
            val res = telnet.exec(cmd, timeoutMs = 10_000) { line ->
                if (line.isNotBlank()) log("[车机] $line")
            }
            res.exitCode == 0 && !res.output.contains("Error:", ignoreCase = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            log("[插件拉起] 自动拉起异常：${e.message ?: e.javaClass.simpleName}")
            false
        } finally {
            unregisterResource(telnet)
            try {
                telnet.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        internal const val CLEANUP_OLD_ROOT_SERVICE_CMD =
            "for f in /proc/[0-9]*/cmdline; do [ -r \"\$f\" ] || continue; " +
                "p=\"\${f#/proc/}\"; p=\"\${p%/cmdline}\"; [ \"\$p\" = \"\$\$\" ] && continue; " +
                "case \"\$(tr '\\0' ' ' < \"\$f\" 2>/dev/null)\" in " +
                "*com.flymeauto.carhelper.root.RootServiceMain*) " +
                "kill \"\$p\" 2>/dev/null; sleep 0.2 2>/dev/null; kill -9 \"\$p\" 2>/dev/null ;; " +
                "esac; done; true"
    }
}
