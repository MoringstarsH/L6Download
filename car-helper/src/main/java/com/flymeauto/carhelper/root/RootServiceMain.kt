package com.flymeauto.carhelper.root

import com.flymeauto.shared.GrantSafety
import android.net.LocalServerSocket
import android.net.LocalSocket
import com.flymeauto.carhelper.adb.AdbKeysUpdater
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 由 /system/bin/app_process 以 uid=0 运行的车机本机受控 Root 守护进程。
 * - 监听抽象 Unix 域套接字 LocalServerSocket("l6helper_rootsvc")；
 * - 每次连接通过 LocalSocket.getPeerCredentials() 严格校验 peerUid == 0 或用户 0 下同 UID；
 * - 仅响应明确白名单动作（不改 SELinux、不暴露任意远程 Shell）。
 */
object RootServiceMain {

    private val installLock = Any()
    private val running = AtomicBoolean(true)

    @JvmStatic
    fun main(args: Array<String>) {
        val allowedAppUid = args.getOrNull(0)?.toIntOrNull() ?: -1
        if (allowedAppUid <= 0) {
            System.err.println("[RootServiceMain] Invalid allowedAppUid argument")
            return
        }

        val serverSocket = try {
            LocalServerSocket(RootServiceProtocol.SOCKET_NAME)
        } catch (e: Exception) {
            System.err.println("[RootServiceMain] Failed to bind abstract socket: ${e.message}")
            return
        }

        println("[RootServiceMain] Listening on abstract:${RootServiceProtocol.SOCKET_NAME} (allowedAppUid=$allowedAppUid)")
        val pool = Executors.newFixedThreadPool(4)
        try {
            while (running.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
                pool.execute { handleClient(client, allowedAppUid, serverSocket) }
            }
        } finally {
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
            pool.shutdownNow()
        }
    }

    private fun handleClient(client: LocalSocket, allowedAppUid: Int, serverSocket: LocalServerSocket) {
        try {
            client.soTimeout = 30_000
            val peerUid = try {
                client.peerCredentials.uid
            } catch (_: Exception) {
                -1
            }

            if (!RootServiceProtocol.isPeerAllowed(peerUid, allowedAppUid)) {
                System.err.println("[RootServiceMain] Rejected unauthorized peer uid=$peerUid (expected appId=${allowedAppUid % RootServiceProtocol.PER_USER_RANGE})")
                return
            }

            val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(client.outputStream, Charsets.UTF_8))
            val line = reader.readLine() ?: return
            val (action, params) = RootServiceProtocol.decodeRequest(line)
            val response = if (action == RootServiceProtocol.ACTION_INSTALL_APK ||
                action == RootServiceProtocol.ACTION_SHUTDOWN) {
                client.soTimeout = RootServiceProtocol.INSTALL_TIMEOUT_MS
                synchronized(installLock) { dispatchAction(action, params, serverSocket) }
            } else dispatchAction(action, params, serverSocket)
            writer.write(RootServiceProtocol.encodeResponse(response))
            writer.newLine()
            writer.flush()
        } catch (e: Exception) {
            try {
                val writer = BufferedWriter(OutputStreamWriter(client.outputStream, Charsets.UTF_8))
                writer.write(
                    RootServiceProtocol.encodeResponse(
                        RootServiceResponse(ok = false, exitCode = -1, error = e.message ?: e.javaClass.simpleName)
                    )
                )
                writer.newLine()
                writer.flush()
            } catch (_: Exception) {
            }
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    internal fun requireWriteAuth(
        params: Map<String, String>,
        allowPath: (String) -> Boolean = RootServiceProtocol::isValidAuthEpochFilePath
    ) {
        val expected = params["expectedAuthEpoch"]?.toLongOrNull()
        val path = params["authEpochFile"].orEmpty()
        if (expected == null || expected < 0 || !allowPath(path) || readAuthEpoch(File(path)) != expected) {
            throw com.flymeauto.carhelper.adb.AuthRevokedException()
        }
    }

    private fun dispatchAction(
        action: String,
        params: Map<String, String>,
        serverSocket: LocalServerSocket
    ): RootServiceResponse = try {
        if (action in RootServiceProtocol.WRITE_ACTIONS) requireWriteAuth(params)
        executeAction(action, params, serverSocket)
    } catch (e: com.flymeauto.carhelper.adb.AuthRevokedException) {
        RootServiceResponse(false, 401, error = e.message,
            data = mapOf("dispatched" to "false", "revoked" to "true"))
    }

    private fun executeAction(
        action: String,
        params: Map<String, String>,
        serverSocket: LocalServerSocket
    ): RootServiceResponse {
        fun writeExec(command: List<String>): LocalShellResult {
            requireWriteAuth(params)
            return runExec(command)
        }
        return when (action) {
            RootServiceProtocol.ACTION_PING -> {
                val idRes = runExec(listOf("/system/bin/id", "-u"))
                val seRes = runExec(listOf("/system/bin/getenforce"))
                val uid = idRes.output.trim()
                RootServiceResponse(
                    ok = idRes.exitCode == 0 && uid == "0",
                    exitCode = idRes.exitCode,
                    output = "uid=$uid",
                    data = mapOf(
                        "uid" to uid,
                        "selinux" to seRes.output.trim(),
                        "protocolVersion" to RootServiceProtocol.PROTOCOL_VERSION.toString(),
                        "buildVersion" to RootServiceProtocol.buildVersion
                    )
                )
            }

            RootServiceProtocol.ACTION_ENABLE_WIRELESS_ADB -> {
                val logs = mutableListOf<String>()
                val curAdb = runExec(listOf("/system/bin/settings", "--user", "0", "get", "global", "adb_enabled")).output.trim()
                if (curAdb != "1") {
                    val r1 = writeExec(listOf("/system/bin/settings", "--user", "0", "put", "global", "adb_enabled", "1"))
                    logs.add("adb_enabled=1 (rc=${r1.exitCode})")
                }
                val r2 = writeExec(listOf("/system/bin/settings", "--user", "0", "put", "global", "adb_wifi_enabled", "1"))
                logs.add("adb_wifi_enabled=1 (rc=${r2.exitCode})")
                val r3 = writeExec(listOf("/system/bin/setprop", "persist.adb.tls_server.enable", "1"))
                logs.add("persist.adb.tls_server.enable=1 (rc=${r3.exitCode})")
                val ok = r2.exitCode == 0 && r3.exitCode == 0
                RootServiceResponse(
                    ok = ok,
                    exitCode = if (ok) 0 else 1,
                    output = logs.joinToString("; ")
                )
            }

            RootServiceProtocol.ACTION_GET_TLS_PORT_INFO -> {
                val propRes = runExec(listOf("/system/bin/getprop", "service.adb.tls.port"))
                val tcp4 = readFileSafe("/proc/net/tcp")
                val tcp6 = readFileSafe("/proc/net/tcp6")
                RootServiceResponse(
                    ok = true,
                    exitCode = 0,
                    output = propRes.output.trim(),
                    data = mapOf(
                        "propPort" to propRes.output.trim(),
                        "procTcp4" to tcp4,
                        "procTcp6" to tcp6
                    )
                )
            }

            RootServiceProtocol.ACTION_INJECT_ADB_KEY -> {
                val pubkeyLine = params["pubkeyLine"].orEmpty()
                val res = AdbKeysUpdater.updateAtomically(
                    targetFile = File(AdbKeysUpdater.DEFAULT_ADB_KEYS_PATH),
                    pubkeyLine = pubkeyLine,
                    beforeWrite = { requireWriteAuth(params) },
                    applyPermissions = { file ->
                        AdbKeysUpdater.applyStrictPermissions(file) { command ->
                            val result = writeExec(command)
                            result.exitCode to result.output
                        }
                    }
                )
                RootServiceResponse(
                    ok = res.succeeded,
                    exitCode = if (res.succeeded) 0 else 1,
                    output = res.message,
                    error = if (res.succeeded) null else res.message,
                    data = mapOf(
                        "backupPath" to (res.backupPath ?: ""),
                        "removedOldEntries" to res.removedOldEntries.toString(),
                        "verifiedReadback" to res.verifiedReadback.toString()
                    )
                )
            }

            RootServiceProtocol.ACTION_RESTART_ADBD -> {
                val pidRes = runExec(listOf("/system/bin/pidof", "adbd"))
                val pids = pidRes.output.trim().split(Regex("""\s+""")).filter { it.all { ch -> ch.isDigit() } && it.isNotEmpty() }
                val res = if (pids.isNotEmpty()) {
                    writeExec(listOf("/system/bin/kill", "-9") + pids)
                } else {
                    writeExec(listOf("/system/bin/setprop", "ctl.restart", "adbd"))
                }
                RootServiceResponse(
                    ok = res.exitCode == 0,
                    exitCode = res.exitCode,
                    output = if (pids.isNotEmpty()) "killed adbd pids=${pids.joinToString(",")}" else res.output
                )
            }

            RootServiceProtocol.ACTION_GET_DEVICE_INFO -> {
                val androidId = runExec(listOf("/system/bin/settings", "--user", "0", "get", "secure", "android_id")).output.trim()
                val currentUser = currentUserId()
                val model = runExec(listOf("/system/bin/getprop", "ro.product.model")).output.trim()
                RootServiceResponse(
                    ok = true,
                    exitCode = 0,
                    data = mapOf(
                        "androidId" to androidId,
                        "currentUser" to currentUser,
                        "model" to model
                    )
                )
            }

            RootServiceProtocol.ACTION_LIST_THIRD_PARTY_PACKAGES -> {
                val res = runExec(listOf("/system/bin/pm", "list", "packages", "-3", "-U", "--user", "0"))
                RootServiceResponse(
                    ok = res.exitCode == 0,
                    exitCode = res.exitCode,
                    output = res.output
                )
            }

            RootServiceProtocol.ACTION_INSPECT_OVERLAY -> {
                val pkg = params["packageName"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "非法包名")
                }
                val opRes = runExec(listOf("/system/bin/appops", "get", "--user", "0", pkg, "SYSTEM_ALERT_WINDOW"))
                val dumpRes = runExec(listOf("/system/bin/dumpsys", "package", pkg))
                val declares = dumpRes.output.contains("android.permission.SYSTEM_ALERT_WINDOW")
                RootServiceResponse(
                    ok = opRes.exitCode == 0,
                    exitCode = opRes.exitCode,
                    output = opRes.output,
                    data = mapOf(
                        "appops" to opRes.output,
                        "declaresOverlay" to declares.toString()
                    )
                )
            }

            RootServiceProtocol.ACTION_SET_OVERLAY -> {
                val pkg = params["packageName"].orEmpty()
                val mode = params["mode"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidOverlayMode(mode)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "包名或模式参数无效")
                }
                val curUser = currentUserId()
                if (curUser != "0") {
                    return RootServiceResponse(ok = false, exitCode = 3, error = "当前用户为 $curUser，仅允许操作用户 0")
                }
                val before = runExec(listOf("/system/bin/appops", "get", "--user", "0", pkg, "SYSTEM_ALERT_WINDOW")).output.trim()
                val setRes = writeExec(listOf("/system/bin/appops", "set", "--user", "0", pkg, "SYSTEM_ALERT_WINDOW", mode))
                val after = runExec(listOf("/system/bin/appops", "get", "--user", "0", pkg, "SYSTEM_ALERT_WINDOW")).output.trim()
                RootServiceResponse(
                    ok = setRes.exitCode == 0,
                    exitCode = setRes.exitCode,
                    output = setRes.output,
                    error = if (setRes.exitCode == 0) null else "appops set 退出码 ${setRes.exitCode}: ${setRes.output}",
                    data = mapOf(
                        "beforeRaw" to before,
                        "afterRaw" to after
                    )
                )
            }

            RootServiceProtocol.ACTION_GRANT_PERMISSION -> {
                val pkg = params["packageName"].orEmpty()
                val perm = params["permission"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidPermissionName(perm)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "包名或权限名参数无效")
                }
                val curUser = currentUserId()
                if (curUser != "0") {
                    return RootServiceResponse(ok = false, exitCode = 3, error = "当前用户为 $curUser，仅允许操作用户 0")
                }
                val grantRes = writeExec(listOf("/system/bin/pm", "grant", "--user", "0", pkg, perm))
                val dumpRes = runExec(listOf("/system/bin/dumpsys", "package", pkg))
                val granted = dumpRes.exitCode == 0 && GrantSafety.granted(dumpRes.output, perm)
                RootServiceResponse(
                    ok = grantRes.exitCode == 0 && granted,
                    exitCode = grantRes.exitCode,
                    output = grantRes.output,
                    error = if (grantRes.exitCode == 0 && granted) null else "授权或回读未通过: ${grantRes.output}",
                    data = mapOf("granted" to granted.toString())
                )
            }

            RootServiceProtocol.ACTION_INSTALL_APK -> handleInstallApk(params)

            RootServiceProtocol.ACTION_SET_APPOP -> {
                val pkg = params["packageName"].orEmpty()
                val op = params["op"].orEmpty()
                val mode = params["mode"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg) ||
                    !RootServiceProtocol.isValidAppOp(op) ||
                    !RootServiceProtocol.isValidOverlayMode(mode)
                ) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "appops 参数无效")
                }
                val curUser = currentUserId()
                if (curUser != "0") {
                    return RootServiceResponse(ok = false, exitCode = 3, error = "当前用户为 $curUser，仅允许操作用户 0")
                }
                val setRes = writeExec(listOf("/system/bin/appops", "set", "--user", "0", pkg, op, mode))
                val after = runExec(listOf("/system/bin/appops", "get", "--user", "0", pkg, op)).output.trim()
                RootServiceResponse(
                    ok = setRes.exitCode == 0,
                    exitCode = setRes.exitCode,
                    output = setRes.output,
                    error = if (setRes.exitCode == 0) null else "appops set 退出码 ${setRes.exitCode}: ${setRes.output}",
                    data = mapOf("afterRaw" to after)
                )
            }

            RootServiceProtocol.ACTION_GET_APPOP -> {
                val pkg = params["packageName"].orEmpty()
                val op = params["op"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidAppOp(op)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "appops 查询参数无效")
                }
                val res = runExec(listOf("/system/bin/appops", "get", "--user", "0", pkg, op))
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_DUMP_PACKAGE -> {
                val pkg = params["packageName"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "非法包名")
                }
                val res = runExec(listOf("/system/bin/dumpsys", "package", pkg))
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_ADD_BATTERY_WHITELIST -> {
                val pkg = params["packageName"].orEmpty()
                if (!RootServiceProtocol.isValidPackageName(pkg)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "非法包名")
                }
                var res = writeExec(listOf("/system/bin/cmd", "deviceidle", "whitelist", "+$pkg"))
                if (res.exitCode != 0) {
                    res = writeExec(listOf("/system/bin/dumpsys", "deviceidle", "whitelist", "+$pkg"))
                }
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_GET_BATTERY_WHITELIST -> {
                val res = runExec(listOf("/system/bin/dumpsys", "deviceidle", "whitelist"))
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_GET_SECURE_SETTING -> {
                val key = params["key"].orEmpty()
                if (!RootServiceProtocol.isValidSecureSettingKey(key)) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "不允许读取该设置键")
                }
                val res = runExec(listOf("/system/bin/settings", "--user", "0", "get", "secure", key))
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_PUT_SECURE_SETTING -> {
                val key = params["key"].orEmpty()
                val value = params["value"].orEmpty()
                if (!RootServiceProtocol.isValidSecureSettingKey(key) ||
                    !RootServiceProtocol.isValidSecureSettingValue(key, value)
                ) {
                    return RootServiceResponse(ok = false, exitCode = 2, error = "不允许写入该设置键值")
                }
                val res = writeExec(listOf("/system/bin/settings", "--user", "0", "put", "secure", key, value))
                RootServiceResponse(ok = res.exitCode == 0, exitCode = res.exitCode, output = res.output)
            }

            RootServiceProtocol.ACTION_SHUTDOWN -> {
                running.set(false)
                try {
                    serverSocket.close()
                } catch (_: Exception) {
                }
                RootServiceResponse(ok = true, exitCode = 0, output = "shutting down")
            }

            else -> RootServiceResponse(ok = false, exitCode = 404, error = "不支持的操作: $action")
        }
    }

    internal fun handleInstallApk(
        params: Map<String, String>,
        exec: (List<String>) -> LocalShellResult = ::runExec,
        allowApkPath: (String) -> Boolean = RootServiceProtocol::isValidManagedApkPath,
        allowAuthEpochFile: (String) -> Boolean = RootServiceProtocol::isValidAuthEpochFilePath,
        tmpDirPath: String = "/data/local/tmp"
    ): RootServiceResponse {
        val apkPath = params["apkPath"].orEmpty()
        if (!allowApkPath(apkPath)) {
            return RootServiceResponse(ok = false, data = mapOf("dispatched" to "false"), exitCode = 2, error = "APK 路径不在受控目录范围内")
        }
        val apkFile = File(apkPath)
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return RootServiceResponse(ok = false, data = mapOf("dispatched" to "false"), exitCode = 2, error = "临时 APK 文件不存在或为空")
        }
        val normalizedTmpDir = tmpDirPath.trimEnd('/')
        val tmpTarget = if (apkPath.startsWith("$normalizedTmpDir/")) {
            apkPath
        } else {
            "$normalizedTmpDir/${apkFile.name}"
        }
        val needsCopy = tmpTarget != apkPath
        var tmpCleaned = !needsCopy
        try {
            if (needsCopy) {
                // Remove a partial copy left by a pre-dispatch ADB disconnect.
                exec(listOf("/system/bin/rm", "-f", tmpTarget))
                val cpRes = exec(listOf("/system/bin/cp", apkPath, tmpTarget))
                if (cpRes.exitCode != 0) {
                    exec(listOf("/system/bin/rm", "-f", tmpTarget))
                    val cleaned = !File(tmpTarget).exists()
                    return RootServiceResponse(
                        ok = false,
                        data = mapOf("dispatched" to "false", "tmpCleanedUp" to cleaned.toString()),
                        exitCode = cpRes.exitCode,
                        error = "复制到 /data/local/tmp 失败: ${cpRes.output}"
                    )
                }
                exec(listOf("/system/bin/chmod", "0644", tmpTarget))
            }

            // S20: 复制 staging 到 tmp 完成之后、真正执行 pm install 之前再做一次最终撤销代次确认
            val expectedEpochStr = params["expectedAuthEpoch"].orEmpty()
            val authEpochFile = params["authEpochFile"].orEmpty()
            if (expectedEpochStr.isNotEmpty() || authEpochFile.isNotEmpty()) {
                val expectedEpoch = expectedEpochStr.toLongOrNull()
                if (expectedEpoch == null || expectedEpoch < 0L || !allowAuthEpochFile(authEpochFile)) {
                    if (needsCopy) {
                        exec(listOf("/system/bin/rm", "-f", tmpTarget))
                        tmpCleaned = !File(tmpTarget).exists()
                    }
                    return RootServiceResponse(
                        ok = false,
                        exitCode = 401,
                        data = mapOf("dispatched" to "false", "tmpCleanedUp" to tmpCleaned.toString()),
                        error = "授权代次参数无效，已中止安装并清理临时文件"
                    )
                }
                val currentEpoch = readAuthEpoch(File(authEpochFile))
                if (currentEpoch == null || currentEpoch != expectedEpoch) {
                    if (needsCopy) {
                        exec(listOf("/system/bin/rm", "-f", tmpTarget))
                        tmpCleaned = !File(tmpTarget).exists()
                    }
                    return RootServiceResponse(
                        ok = false,
                        exitCode = 401,
                        data = mapOf(
                            "dispatched" to "false",
                            "tmpCleanedUp" to tmpCleaned.toString(),
                            "revoked" to "true"
                        ),
                        error = "配对凭证已撤销（代次变更），已在派发 pm install 前中止安装并清理临时文件"
                    )
                }
            }

            // Flyme Auto 关键字防拦截形式，统一带 -g 仅授予基础运行时权限
            val bypassCmd = "a=in; b=stall; /system/bin/pm \${a}\${b} --user 0 -r -t -g \"$tmpTarget\" 2>&1"
            val installRes = exec(listOf("/system/bin/sh", "-c", bypassCmd))
            if (needsCopy) {
                exec(listOf("/system/bin/rm", "-f", tmpTarget))
                tmpCleaned = !File(tmpTarget).exists()
            }
            return buildInstallResponse(installRes, tmpCleaned)
        } finally {
            if (needsCopy && File(tmpTarget).exists()) {
                exec(listOf("/system/bin/rm", "-f", tmpTarget))
            }
        }
    }

    internal fun buildInstallResponse(installRes: LocalShellResult, tmpCleaned: Boolean): RootServiceResponse {
        val hasFailure = RootServiceProtocol.INSTALL_FAILURE.containsMatchIn(installRes.output)
        val hasSuccess = RootServiceProtocol.INSTALL_SUCCESS.containsMatchIn(installRes.output)
        val ok = installRes.exitCode == 0 && hasSuccess && !hasFailure
        val conclusive = installRes.exitCode >= 0 && (ok || hasFailure)
        val uncertain = !conclusive
        return RootServiceResponse(
            ok = ok,
            exitCode = installRes.exitCode,
            output = installRes.output,
            data = mapOf(
                "tmpCleanedUp" to tmpCleaned.toString(),
                "dispatched" to "true",
                "finished" to conclusive.toString(),
                "uncertain" to uncertain.toString()
            )
        )
    }

    internal fun readAuthEpoch(file: File): Long? {
        return try {
            if (!file.isFile) return null
            file.readText(Charsets.UTF_8).trim().toLongOrNull()?.takeIf { it >= 0L }
        } catch (_: Exception) {
            null
        }
    }

    private fun currentUserId(): String {
        val result = runExec(listOf("/system/bin/am", "get-current-user"))
        return if (result.exitCode == 0) result.output.trim() else ""
    }

    private fun readFileSafe(path: String): String {
        return try {
            File(path).readText(Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private const val MAX_EXEC_OUTPUT_BYTES = 512 * 1024

    private fun runExec(cmd: List<String>): LocalShellResult {
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.use { inp -> readBoundedTail(inp, MAX_EXEC_OUTPUT_BYTES) }
            val rc = proc.waitFor()
            LocalShellResult(rc, out.trim())
        } catch (e: Exception) {
            LocalShellResult(-1, e.message ?: e.javaClass.simpleName)
        }
    }

    internal fun readBoundedTail(inp: java.io.InputStream, maxBytes: Int): String {
        val ring = ByteArray(maxBytes.coerceAtLeast(1024))
        var writePos = 0
        var size = 0
        var truncated = false
        val buf = ByteArray(4096)
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            if (n == 0) continue
            if (n >= ring.size) {
                truncated = true
                System.arraycopy(buf, n - ring.size, ring, 0, ring.size)
                writePos = 0
                size = ring.size
            } else {
                if (size + n > ring.size) truncated = true
                val first = minOf(n, ring.size - writePos)
                System.arraycopy(buf, 0, ring, writePos, first)
                writePos = (writePos + first) % ring.size
                val second = n - first
                if (second > 0) {
                    System.arraycopy(buf, first, ring, 0, second)
                    writePos = second
                }
                size = minOf(ring.size, size + n)
            }
        }
        if (size == 0) return ""
        val text = if (!truncated) {
            String(ring, 0, size, Charsets.UTF_8)
        } else {
            val ordered = ByteArray(size)
            val firstLen = ring.size - writePos
            System.arraycopy(ring, writePos, ordered, 0, firstLen)
            if (writePos > 0) System.arraycopy(ring, 0, ordered, firstLen, writePos)
            "[输出已截断，仅保留最后 $size 字节]\n" + String(ordered, Charsets.UTF_8)
        }
        return text
    }
}
