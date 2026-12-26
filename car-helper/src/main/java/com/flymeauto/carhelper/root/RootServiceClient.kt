package com.flymeauto.carhelper.root

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

class RootServiceClient(
    private val socketName: String = RootServiceProtocol.SOCKET_NAME,
    private val timeoutMs: Int = 30_000
) : RootServiceBridge {

    fun request(action: String, params: Map<String, String> = emptyMap()): RootServiceResponse {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = timeoutMs
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            writer.write(RootServiceProtocol.encodeRequest(action, params))
            writer.newLine()
            writer.flush()
            val line = reader.readLine()
                ?: return RootServiceResponse(ok = false, exitCode = -1, error = "RootService 空响应")
            RootServiceProtocol.decodeResponse(line)
        } catch (e: Exception) {
            RootServiceResponse(
                ok = false,
                exitCode = -1,
                error = "连接 RootService 失败: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    override fun ping(): RootServiceResponse = request(RootServiceProtocol.ACTION_PING)

    override fun enableWirelessAdb(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_ENABLE_WIRELESS_ADB)

    override fun getTlsPortInfo(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_TLS_PORT_INFO)

    override fun injectAdbKey(pubkeyLine: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_INJECT_ADB_KEY, mapOf("pubkeyLine" to pubkeyLine))

    override fun restartAdbd(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_RESTART_ADBD)

    override fun getDeviceInfo(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_DEVICE_INFO)

    override fun listThirdPartyPackages(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_LIST_THIRD_PARTY_PACKAGES)

    override fun inspectOverlay(packageName: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_INSPECT_OVERLAY, mapOf("packageName" to packageName))

    override fun setOverlay(packageName: String, mode: String): RootServiceResponse =
        request(
            RootServiceProtocol.ACTION_SET_OVERLAY,
            mapOf("packageName" to packageName, "mode" to mode)
        )

    override fun grantPermission(packageName: String, permission: String): RootServiceResponse =
        request(
            RootServiceProtocol.ACTION_GRANT_PERMISSION,
            mapOf("packageName" to packageName, "permission" to permission)
        )

    override fun installApk(managedApkPath: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_INSTALL_APK, mapOf("apkPath" to managedApkPath))
}

/**
 * 经本机回环 ::1:23 (busybox telnetd) 执行专属目录 starter.sh 拉起 RootServiceMain。
 */
object RootServiceStarter {

    fun buildStarterScript(apkPath: String, appUid: Int, logPath: String): String {
        val safeApk = apkPath.replace("\"", "\\\"")
        val safeLog = logPath.replace("\"", "\\\"")
        return buildString {
            appendLine("#!/system/bin/sh")
            appendLine("APK_PATH=\"$safeApk\"")
            appendLine("APP_UID=\"$appUid\"")
            appendLine("LOG_FILE=\"$safeLog\"")
            appendLine("CLASSPATH=\"\$APK_PATH\" setsid nohup /system/bin/app_process /system/bin com.flymeauto.carhelper.root.RootServiceMain \"\$APP_UID\" >\"\$LOG_FILE\" 2>&1 </dev/null &")
        }
    }

    fun ensureStarted(
        context: Context,
        client: RootServiceClient = RootServiceClient(),
        log: (String) -> Unit = {}
    ): RootServiceResponse {
        val firstPing = client.ping()
        if (firstPing.ok) {
            log("[RootService] 已在线 (${firstPing.output})")
            return firstPing
        }

        val appCtx = context.applicationContext
        val apkPath = appCtx.applicationInfo.sourceDir
        val appUid = Process.myUid()
        val dir = appCtx.noBackupFilesDir
        val starterFile = File(dir, "starter.sh")
        val logFile = File(dir, "rootsvc.log")

        val script = buildStarterScript(apkPath, appUid, logFile.absolutePath)
        starterFile.writeText(script, Charsets.UTF_8)
        starterFile.setReadable(false, false)
        starterFile.setReadable(true, true)
        starterFile.setWritable(false, false)
        starterFile.setWritable(true, true)
        starterFile.setExecutable(false, false)
        starterFile.setExecutable(true, true)

        log("[RootService] 通过本机回环 [::1]:23 自举拉起守护进程 (appUid=$appUid)...")
        try {
            LocalLoopbackTelnetClient(
                port = LocalLoopbackTelnetClient.DEFAULT_TELNET_PORT,
                connectTimeoutMs = 5_000
            ).use { telnet ->
                telnet.connect { banner ->
                    if (banner.isNotBlank()) {
                        log("[RootService] ::1:23 响应: ${banner.lines().firstOrNull().orEmpty()}")
                    }
                }
                val idCheck = telnet.exec("id -u", timeoutMs = 5_000)
                log("[RootService] ::1:23 身份: uid=${idCheck.output.trim()}")
                val startRes = telnet.exec("sh \"${starterFile.absolutePath}\"", timeoutMs = 8_000)
                if (startRes.exitCode != 0) {
                    log("[RootService] starter.sh 返回码=${startRes.exitCode} ${startRes.output}")
                }
            }
        } catch (e: Exception) {
            val msg = "连接本机 [::1]:23 自举 RootService 失败: ${e.message ?: e.javaClass.simpleName}"
            log("[RootService] ❌ $msg")
            return RootServiceResponse(ok = false, exitCode = -1, error = msg)
        }

        val deadline = System.currentTimeMillis() + 6_000L
        var lastPing = RootServiceResponse(ok = false, exitCode = -1, error = "等待 RootService 就绪超时")
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            lastPing = client.ping()
            if (lastPing.ok) {
                log("[RootService] ✅ 自举成功，${lastPing.output}，SELinux=${lastPing.data["selinux"] ?: "未知"}")
                return lastPing
            }
        }
        log("[RootService] ❌ 自举后未能 ping 通: ${lastPing.error}")
        return lastPing
    }
}
