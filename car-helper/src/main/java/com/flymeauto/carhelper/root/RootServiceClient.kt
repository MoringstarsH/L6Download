package com.flymeauto.carhelper.root

import android.content.Context
import com.flymeauto.carhelper.adb.AuthRevokedException
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

open class RootServiceClient(
    private val socketName: String = RootServiceProtocol.SOCKET_NAME,
    private val timeoutMs: Int = 30_000,
    private val restartIncompatible: ((RootServiceClient) -> RootServiceResponse)? = null
) : RootServiceBridge {

    // Runtime operations are synchronous. Keep concurrent HTTP requests and queue jobs isolated.
    private val writeAuth = ThreadLocal<Map<String, String>>()

    internal fun <T> withWriteAuth(epoch: Long, file: File, block: () -> T): T {
        val previous = writeAuth.get()
        writeAuth.set(mapOf("expectedAuthEpoch" to epoch.toString(), "authEpochFile" to file.absolutePath))
        return try {
            block()
        } finally {
            if (previous == null) writeAuth.remove() else writeAuth.set(previous)
        }
    }

    private fun write(action: String, params: Map<String, String> = emptyMap()): RootServiceResponse {
        val auth = writeAuth.get() ?: throw AuthRevokedException("缺少授权代次，已拒绝写入")
        val result = request(action, params + auth)
        if (result.data["revoked"] == "true") throw AuthRevokedException()
        return result
    }

    internal fun request(action: String, params: Map<String, String> = emptyMap()): RootServiceResponse {
        if (action in RootServiceProtocol.WRITE_ACTIONS && !RootServiceProtocol.compatible(ping())) {
            val restarted = restartIncompatible?.invoke(this)
            if (restarted == null || !RootServiceProtocol.compatible(restarted)) {
                return RootServiceResponse(false, -1, data = mapOf("dispatched" to "false"),
                    error = "RootService 协议不兼容，已拒绝写入")
            }
        }
        return exchange(action, params)
    }

    internal open fun exchange(action: String, params: Map<String, String>): RootServiceResponse {
        val socket = LocalSocket()
        var dispatched = false
        return try {
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = RootServiceProtocol.timeout(action, timeoutMs)
            val peerUid = try {
                socket.peerCredentials.uid
            } catch (_: Exception) {
                -1
            }
            if (!isTrustedServerPeerUid(peerUid)) {
                return RootServiceResponse(
                    ok = false,
                    exitCode = -1,
                    data = mapOf("dispatched" to "false"),
                    error = "拒绝连接非 root 进程占用的 RootService 套接字 (peerUid=$peerUid)"
                )
            }
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val request = RootServiceProtocol.encodeRequest(action, params)
            dispatched = true
            writer.write(request)
            writer.newLine()
            writer.flush()
            val line = reader.readLine()
                ?: throw java.io.EOFException("RootService 空响应")
            RootServiceProtocol.decodeResponse(line)
        } catch (e: Exception) {
            RootServiceResponse(
                ok = false,
                exitCode = -1,
                data = mapOf("dispatched" to dispatched.toString()),
                error = "连接 RootService 失败: ${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    override fun ping(): RootServiceResponse = request(RootServiceProtocol.ACTION_PING, mapOf(
        "protocolVersion" to RootServiceProtocol.PROTOCOL_VERSION.toString(),
        "buildVersion" to RootServiceProtocol.buildVersion
    ))

    override fun enableWirelessAdb(): RootServiceResponse =
        write(RootServiceProtocol.ACTION_ENABLE_WIRELESS_ADB)

    override fun getTlsPortInfo(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_TLS_PORT_INFO)

    override fun injectAdbKey(pubkeyLine: String): RootServiceResponse =
        write(RootServiceProtocol.ACTION_INJECT_ADB_KEY, mapOf("pubkeyLine" to pubkeyLine))

    override fun restartAdbd(): RootServiceResponse =
        write(RootServiceProtocol.ACTION_RESTART_ADBD)

    override fun getDeviceInfo(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_DEVICE_INFO)

    override fun listThirdPartyPackages(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_LIST_THIRD_PARTY_PACKAGES)

    override fun inspectOverlay(packageName: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_INSPECT_OVERLAY, mapOf("packageName" to packageName))

    override fun setOverlay(packageName: String, mode: String): RootServiceResponse =
        write(
            RootServiceProtocol.ACTION_SET_OVERLAY,
            mapOf("packageName" to packageName, "mode" to mode)
        )

    override fun grantPermission(packageName: String, permission: String): RootServiceResponse =
        write(
            RootServiceProtocol.ACTION_GRANT_PERMISSION,
            mapOf("packageName" to packageName, "permission" to permission)
        )

    override fun installApk(managedApkPath: String): RootServiceResponse =
        installApk(managedApkPath, null, null)

    override fun installApk(
        managedApkPath: String,
        expectedAuthEpoch: Long?,
        authEpochFilePath: String?
    ): RootServiceResponse {
        val params = linkedMapOf("apkPath" to managedApkPath)
        if (expectedAuthEpoch != null && !authEpochFilePath.isNullOrBlank()) {
            params["expectedAuthEpoch"] = expectedAuthEpoch.toString()
            params["authEpochFile"] = authEpochFilePath
        }
        return request(RootServiceProtocol.ACTION_INSTALL_APK, params)
    }

    override fun setAppOp(packageName: String, op: String, mode: String): RootServiceResponse =
        write(
            RootServiceProtocol.ACTION_SET_APPOP,
            mapOf("packageName" to packageName, "op" to op, "mode" to mode)
        )

    override fun getAppOp(packageName: String, op: String): RootServiceResponse =
        request(
            RootServiceProtocol.ACTION_GET_APPOP,
            mapOf("packageName" to packageName, "op" to op)
        )

    override fun dumpPackage(packageName: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_DUMP_PACKAGE, mapOf("packageName" to packageName))

    override fun addBatteryWhitelist(packageName: String): RootServiceResponse =
        write(RootServiceProtocol.ACTION_ADD_BATTERY_WHITELIST, mapOf("packageName" to packageName))

    override fun getBatteryWhitelist(): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_BATTERY_WHITELIST)

    override fun getSecureSetting(key: String): RootServiceResponse =
        request(RootServiceProtocol.ACTION_GET_SECURE_SETTING, mapOf("key" to key))

    override fun putSecureSetting(key: String, value: String): RootServiceResponse =
        write(
            RootServiceProtocol.ACTION_PUT_SECURE_SETTING,
            mapOf("key" to key, "value" to value)
        )

    companion object {
        fun isTrustedServerPeerUid(peerUid: Int): Boolean = peerUid == 0
    }
}

/**
 * 经本机回环 ::1:23 (busybox telnetd) 执行专属目录 starter.sh 拉起 RootServiceMain。
 */
object RootServiceStarter {

    private const val ROOT_SERVICE_MAIN_CLASS = "com.flymeauto.carhelper.root.RootServiceMain"

    fun buildStarterScript(apkPath: String, appUid: Int, logPath: String): String {
        val safeApk = apkPath.replace("\"", "\\\"")
        val safeLog = logPath.replace("\"", "\\\"")
        return buildString {
            appendLine("#!/system/bin/sh")
            appendLine("APK_PATH=\"$safeApk\"")
            appendLine("APP_UID=\"$appUid\"")
            appendLine("LOG_FILE=\"$safeLog\"")
            appendLine("TARGET_CLASS=\"$ROOT_SERVICE_MAIN_CLASS\"")
            appendLine("SOCKET_MARK=\"@${RootServiceProtocol.SOCKET_NAME}\"")
            appendLine("OLD_PIDS=\"\"")
            appendLine("for f in /proc/[0-9]*/cmdline; do")
            appendLine("  [ -r \"\$f\" ] || continue")
            appendLine("  pid=\"\${f#/proc/}\"")
            appendLine("  pid=\"\${pid%/cmdline}\"")
            appendLine("  [ \"\$pid\" = \"\$\$\" ] && continue")
            appendLine("  cmd=\"\$(tr '\\0' ' ' < \"\$f\" 2>/dev/null)\"")
            appendLine("  case \"\$cmd\" in")
            appendLine("    *\"\$TARGET_CLASS\"*) OLD_PIDS=\"\$OLD_PIDS \$pid\" ;;")
            appendLine("  esac")
            appendLine("done")
            appendLine("if [ -n \"\$OLD_PIDS\" ]; then")
            appendLine("  kill \$OLD_PIDS 2>/dev/null || true")
            appendLine("  sleep 0.2 2>/dev/null || sleep 1")
            appendLine("  for pid in \$OLD_PIDS; do")
            appendLine("    [ -d \"/proc/\$pid\" ] && kill -9 \"\$pid\" 2>/dev/null || true")
            appendLine("  done")
            appendLine("fi")
            appendLine("i=0")
            appendLine("while [ \"\$i\" -lt 15 ]; do")
            appendLine("  alive=0")
            appendLine("  for pid in \$OLD_PIDS; do")
            appendLine("    if [ -d \"/proc/\$pid\" ]; then")
            appendLine("      alive=1")
            appendLine("      break")
            appendLine("    fi")
            appendLine("  done")
            appendLine("  sock_busy=0")
            appendLine("  if grep -q \"\$SOCKET_MARK\" /proc/net/unix 2>/dev/null; then")
            appendLine("    sock_busy=1")
            appendLine("  fi")
            appendLine("  [ \"\$alive\" -eq 0 ] && [ \"\$sock_busy\" -eq 0 ] && break")
            appendLine("  if sleep 0.1 2>/dev/null; then")
            appendLine("    i=\$((i + 1))")
            appendLine("  else")
            appendLine("    sleep 1")
            appendLine("    i=\$((i + 10))")
            appendLine("  fi")
            appendLine("done")
            appendLine("CLASSPATH=\"\$APK_PATH\" setsid nohup /system/bin/app_process /system/bin $ROOT_SERVICE_MAIN_CLASS \"\$APP_UID\" >\"\$LOG_FILE\" 2>&1 </dev/null &")
        }
    }

    internal fun readLastNonBlankLine(logFile: File): String? {
        return try {
            if (!logFile.isFile) return null
            logFile.readLines(Charsets.UTF_8)
                .asReversed()
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.take(240)
        } catch (_: Exception) {
            null
        }
    }

    internal fun appendLogTailToError(baseError: String?, logFile: File): String {
        val base = baseError?.takeIf { it.isNotBlank() } ?: "等待 RootService 就绪超时"
        val tail = readLastNonBlankLine(logFile)
        return if (tail.isNullOrBlank()) base else "$base (rootsvc.log: $tail)"
    }

    @Synchronized
    fun ensureStarted(
        context: Context,
        client: RootServiceClient = RootServiceClient(),
        log: (String) -> Unit = {}
    ): RootServiceResponse {
        if (Process.myUid() !in 1 until RootServiceProtocol.PER_USER_RANGE)
            return RootServiceResponse(false, -1, error = "仅允许用户 0 启动助手")
        return ensureCompatible(client::ping, { client.request(RootServiceProtocol.ACTION_SHUTDOWN) },
            { launchCurrent(context, client, log) })
    }

    internal fun ensureCompatible(ping: () -> RootServiceResponse, shutdown: () -> RootServiceResponse,
                                  launch: () -> RootServiceResponse): RootServiceResponse {
        val first = ping()
        if (RootServiceProtocol.compatible(first)) return first
        if (first.ok) {
            val stopped = shutdown()
            if (!stopped.ok && ping().ok) return stopped.copy(error = "旧 RootService 未能安全退出")
            val deadline = System.nanoTime() + 3_000_000_000L
            while (ping().ok) {
                if (System.nanoTime() >= deadline) return RootServiceResponse(false, -1, error = "旧 RootService 仍在线")
                Thread.sleep(100)
            }
        }
        val result = launch()
        return if (!result.ok || RootServiceProtocol.compatible(result)) result
            else result.copy(ok = false, error = "RootService 版本不匹配")
    }

    private fun launchCurrent(context: Context, client: RootServiceClient, log: (String) -> Unit): RootServiceResponse {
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
            val baseMsg = "连接本机 [::1]:23 自举 RootService 失败: ${e.message ?: e.javaClass.simpleName}"
            val msg = appendLogTailToError(baseMsg, logFile)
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
            if (RootServiceProtocol.compatible(lastPing)) {
                log("[RootService] ✅ 自举成功，${lastPing.output}，SELinux=${lastPing.data["selinux"] ?: "未知"}")
                return lastPing
            }
        }
        val finalError = appendLogTailToError(lastPing.error, logFile)
        log("[RootService] ❌ 自举后未能 ping 通: $finalError")
        return lastPing.copy(ok = false, error = finalError)
    }
}
