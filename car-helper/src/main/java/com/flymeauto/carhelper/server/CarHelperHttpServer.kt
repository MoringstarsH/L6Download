package com.flymeauto.carhelper.server

import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.adb.OverlaySetOutcome
import com.flymeauto.carhelper.adb.PermissionGrantOutcome
import com.flymeauto.carhelper.adb.PrivilegedOpResult
import com.flymeauto.carhelper.install.ApkManifestInfo
import com.flymeauto.carhelper.install.EnqueueJobResult
import com.flymeauto.carhelper.install.InstallJobManager
import com.flymeauto.carhelper.install.PermissionGrantReport
import com.flymeauto.carhelper.root.RootServiceProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class CarAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val uid: Int,
    val declaresOverlay: Boolean,
    val overlayMode: String
)

data class CarDeviceSummary(
    val model: String,
    val androidId: String,
    val pluginVersion: String,
    val lanAddresses: List<String>
)

interface CarHelperBackend {
    fun getDeviceSummary(): CarDeviceSummary
    fun getAdbStatus(): LocalAdbShellStatus
    fun ensureAdbShell(): LocalAdbShellStatus
    fun listThirdPartyApps(): List<CarAppInfo>
    fun setOverlay(packageName: String, mode: String): OverlaySetOutcome
    fun grantPermission(packageName: String, permission: String): PermissionGrantOutcome
    fun installApkFile(stagedApkFile: File): PrivilegedOpResult
    fun grantAllDeclaredPermissions(manifest: ApkManifestInfo): PermissionGrantReport =
        PermissionGrantReport(
            packageName = manifest.packageName,
            items = emptyList(),
            needsAppRestartHint = false,
            summary = "未启用扩展赋权引擎"
        )
}

/**
 * 车机端受控局域网 HTTP/JSON API 服务（默认端口 18623）：
 * - 强制来源 IP 校验（仅私网 IPv4 或与本机同 /64 IPv6，绝不向公网 IPv6 裸奔）；
 * - 除 /api/v1/health、/api/v1/pair 外，所有接口强制校验 256-bit Bearer Token；
 * - 绝不暴露任意远程 Shell，仅提供白名单 API；
 * - /api/v1/install 流式接收 APK 并强制 SHA-256 校验，通过后安装并清理临时文件。
 */
class CarHelperHttpServer(
    private val port: Int = DEFAULT_PORT,
    private val authManager: PairingAuthManager,
    private val backend: CarHelperBackend,
    private val stagingDir: File,
    private val localIpv6PrefixesProvider: () -> Set<String> = { LanAccessGuard.detectLocalIpv6Prefixes64() },
    private val allowLoopback: Boolean = true,
    private val onPairedStateChanged: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val minFreeSpaceMarginBytes: Long = DEFAULT_MIN_FREE_SPACE_MARGIN_BYTES,
    private val installJobManager: InstallJobManager = InstallJobManager(
        installRunner = { staged -> backend.installApkFile(staged) },
        permissionGranter = { manifest -> backend.grantAllDeclaredPermissions(manifest) },
        log = log
    )
) : Closeable {

    @Volatile
    var boundPort: Int = port
        private set

    @Volatile
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val activeSockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val limiter = Semaphore(MAX_CONCURRENT_CLIENTS)
    private var pool: ExecutorService? = null
    private var acceptThread: Thread? = null

    fun isRunning(): Boolean = running.get()

    fun start() {
        check(!closed.get()) { "CarHelperHttpServer 已关闭，无法重复启动" }
        val ss = createDualStackServerSocket(port)
        serverSocket = ss
        boundPort = ss.localPort
        running.set(true)

        val exec = Executors.newFixedThreadPool(MAX_CONCURRENT_CLIENTS) { r ->
            Thread(r, "L6HelperApiWorker").apply { isDaemon = true }
        }
        pool = exec

        acceptThread = Thread({
            while (running.get() && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (e: IOException) {
                    if (running.get()) log("[API] accept 异常: ${e.message}")
                    break
                }
                if (!running.get()) {
                    closeQuietly(client)
                    break
                }
                if (!limiter.tryAcquire()) {
                    try {
                        writeJson(client.getOutputStream(), 503, "Service Unavailable", JSONObject().put("error", "服务繁忙"))
                    } catch (_: Exception) {
                    } finally {
                        closeQuietly(client)
                    }
                    continue
                }
                activeSockets.add(client)
                try {
                    exec.execute {
                        try {
                            handleClient(client)
                        } finally {
                            activeSockets.remove(client)
                            closeQuietly(client)
                            limiter.release()
                        }
                    }
                } catch (_: Exception) {
                    activeSockets.remove(client)
                    closeQuietly(client)
                    limiter.release()
                }
            }
        }, "L6HelperApiAccept").apply {
            isDaemon = true
            start()
        }
        log("[API] 车机受控 HTTP 服务已启动，端口: $boundPort")
    }

    private fun createDualStackServerSocket(requestedPort: Int): ServerSocket {
        return try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), requestedPort), 16)
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(requestedPort), 16)
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val inp = client.getInputStream()
            val out = client.getOutputStream()

            // 1. 来源 IP 强校验（防公网 IPv6 / 公网 IPv4 裸奔）
            val remoteAddr = client.inetAddress
            val remoteIp = remoteAddr?.hostAddress?.substringBefore("%") ?: "unknown"
            if (!LanAccessGuard.isSourceAllowed(remoteAddr, localIpv6PrefixesProvider(), allowLoopback)) {
                log("[API] 🚫 拦截非局域网来源请求: $remoteIp")
                writeJson(out, 403, "Forbidden", JSONObject().put("error", "禁止非局域网地址访问"))
                return
            }

            // 2. 解析请求行与请求头
            val requestLine = readLine(inp, MAX_REQUEST_LINE_BYTES) ?: return
            if (requestLine.length > MAX_REQUEST_LINE_BYTES) {
                writeJson(out, 414, "URI Too Long", JSONObject().put("error", "请求行过长"))
                return
            }
            val parts = requestLine.trim().split(" ")
            val method = parts.getOrNull(0)?.uppercase().orEmpty()
            val rawPath = parts.getOrNull(1)?.substringBefore("?").orEmpty()

            val headers = linkedMapOf<String, String>()
            var headerLines = 0
            var totalHeaderBytes = requestLine.length + 2
            while (true) {
                val line = readLine(inp, MAX_HEADER_BYTES) ?: break
                if (line.isEmpty()) break
                headerLines++
                totalHeaderBytes += line.length + 2
                if (headerLines > MAX_HEADER_LINES || totalHeaderBytes > MAX_HEADER_BYTES) {
                    writeJson(out, 431, "Request Header Fields Too Large", JSONObject().put("error", "请求头过大"))
                    return
                }
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[key] = value
                }
            }

            // 3. 路由：公开端点 (/health, /pair)
            if (method == "GET" && rawPath == "/api/v1/health") {
                val body = JSONObject()
                    .put("service", SERVICE_ID)
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("pluginVersion", backend.getDeviceSummary().pluginVersion)
                writeJson(out, 200, "OK", body)
                return
            }

            if (method == "POST" && rawPath == "/api/v1/pair") {
                val json = readJsonBody(inp, headers["content-length"]?.toLongOrNull() ?: 0L, out) ?: return
                val code = json.optString("code", "")
                val deviceName = json.optString("deviceName", "L6Download")
                when (val res = authManager.attemptPair(code, deviceName, remoteIp)) {
                    is PairAttemptResult.Success -> {
                        log("[API] ✅ 配对成功: ${res.record.deviceName} ($remoteIp)")
                        onPairedStateChanged()
                        val body = JSONObject()
                            .put("token", res.record.token)
                            .put("deviceId", res.record.deviceId)
                            .put("protocolVersion", PROTOCOL_VERSION)
                        writeJson(out, 200, "OK", body)
                    }
                    is PairAttemptResult.InvalidCode -> {
                        log("[API] ⚠️ 配对失败 ($remoteIp): ${res.reason}")
                        onPairedStateChanged()
                        writeJson(out, 401, "Unauthorized", JSONObject().put("error", res.reason))
                    }
                    is PairAttemptResult.RateLimited -> {
                        log("[API] 🚫 配对限频触发 ($remoteIp)，${res.retryAfterSeconds}s 后重试")
                        onPairedStateChanged()
                        writeJson(
                            out,
                            429,
                            "Too Many Requests",
                            JSONObject()
                                .put("error", "配对失败次数过多，请 ${res.retryAfterSeconds} 秒后重试")
                                .put("retryAfterSeconds", res.retryAfterSeconds)
                        )
                    }
                    is PairAttemptResult.StorageError -> {
                        log("[API] ❌ 配对凭证持久化失败 ($remoteIp): ${res.reason}")
                        writeJson(
                            out,
                            500,
                            "Internal Server Error",
                            JSONObject().put("error", res.reason)
                        )
                    }
                }
                return
            }

            // 4. 其余所有接口强制 Bearer Token 鉴权
            val authed = authManager.verifyAuthorizationHeader(headers["authorization"])
            if (authed == null) {
                writeJson(out, 401, "Unauthorized", JSONObject().put("error", "未授权或配对凭证已失效，请重新配对"))
                return
            }

            when {
                method == "GET" && rawPath == "/api/v1/status" -> {
                    writeJson(out, 200, "OK", buildStatusJson(backend.getAdbStatus()))
                }

                method == "POST" && rawPath == "/api/v1/adb-shell/ensure" -> {
                    log("[API] 收到手机端初始化/刷新本机 ADB Shell 请求 (by ${authed.deviceName})")
                    val st = backend.ensureAdbShell()
                    writeJson(out, 200, "OK", buildStatusJson(st))
                }

                method == "GET" && rawPath == "/api/v1/apps" -> {
                    val apps = backend.listThirdPartyApps()
                    val arr = JSONArray()
                    for (app in apps) {
                        arr.put(
                            JSONObject()
                                .put("packageName", app.packageName)
                                .put("label", app.label)
                                .put("versionName", app.versionName)
                                .put("versionCode", app.versionCode)
                                .put("uid", app.uid)
                                .put("declaresOverlay", app.declaresOverlay)
                                .put("overlayMode", app.overlayMode)
                        )
                    }
                    writeJson(
                        out,
                        200,
                        "OK",
                        JSONObject().put("userId", 0).put("apps", arr)
                    )
                }

                method == "POST" && rawPath == "/api/v1/overlay/set" -> {
                    val json = readJsonBody(inp, headers["content-length"]?.toLongOrNull() ?: 0L, out) ?: return
                    val pkg = json.optString("packageName", "").trim()
                    val mode = json.optString("mode", "").trim()
                    if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidOverlayMode(mode)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "packageName 或 mode(allow|default) 无效"))
                        return
                    }
                    val res = backend.setOverlay(pkg, mode)
                    val code = if (res.ok) 200 else 500
                    writeJson(
                        out,
                        code,
                        if (code == 200) "OK" else "Internal Server Error",
                        JSONObject()
                            .put("ok", res.ok)
                            .put("packageName", res.packageName)
                            .put("beforeMode", res.beforeMode)
                            .put("afterMode", res.afterMode)
                            .put("verified", res.verified)
                            .put("via", res.via)
                            .put("message", res.message)
                    )
                }

                method == "POST" && rawPath == "/api/v1/permission/grant" -> {
                    val json = readJsonBody(inp, headers["content-length"]?.toLongOrNull() ?: 0L, out) ?: return
                    val pkg = json.optString("packageName", "").trim()
                    val perm = json.optString("permission", "").trim()
                    if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidPermissionName(perm)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "packageName 或 permission 无效"))
                        return
                    }
                    val res = backend.grantPermission(pkg, perm)
                    val code = if (res.ok) 200 else 500
                    writeJson(
                        out,
                        code,
                        if (code == 200) "OK" else "Internal Server Error",
                        JSONObject()
                            .put("ok", res.ok)
                            .put("packageName", res.packageName)
                            .put("permission", res.permission)
                            .put("granted", res.granted)
                            .put("via", res.via)
                            .put("message", res.message)
                    )
                }

                method == "POST" && rawPath == "/api/v1/install" -> {
                    handleApkInstall(inp, headers, out, authed.deviceName)
                }

                method == "GET" && rawPath.startsWith("/api/v1/install/jobs/") -> {
                    val jobId = rawPath.removePrefix("/api/v1/install/jobs/").trim()
                    if (!InstallJobManager.isValidJobId(jobId)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "无效的 jobId"))
                    } else {
                        val snapshot = installJobManager.getJob(jobId)
                        if (snapshot == null) {
                            writeJson(out, 404, "Not Found", JSONObject().put("error", "未找到安装任务: $jobId"))
                        } else {
                            writeJson(out, 200, "OK", snapshot.toJson())
                        }
                    }
                }

                else -> {
                    writeJson(out, 404, "Not Found", JSONObject().put("error", "接口不存在: $method $rawPath"))
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                log("[API] 请求处理异常: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun handleApkInstall(
        inp: InputStream,
        headers: Map<String, String>,
        out: OutputStream,
        callerName: String
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        val expectedSha = headers["x-apk-sha256"]?.trim()?.lowercase().orEmpty()
        val fileName = headers["x-apk-filename"]?.trim()?.take(120).orEmpty()
        val grantAllPermissions = headers["x-grant-all-permissions"]?.trim().equals("true", ignoreCase = true)

        if (contentLength <= 0L || contentLength > MAX_APK_UPLOAD_BYTES) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "Content-Length 无效或超出 2GB 上限"))
            return
        }
        if (!SHA256_REGEX.matches(expectedSha)) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "缺少合法的 X-Apk-Sha256 (64位十六进制)"))
            return
        }
        if (!installJobManager.canAcceptNewJob()) {
            writeJson(out, 429, "Too Many Requests", JSONObject().put("error", "车机安装队列已满，请等待当前任务完成"))
            return
        }

        stagingDir.mkdirs()
        val usable = stagingDir.usableSpace
        val requiredSpace = contentLength + minFreeSpaceMarginBytes
        if (usable > 0L && usable < requiredSpace) {
            writeJson(
                out,
                507,
                "Insufficient Storage",
                JSONObject().put(
                    "error",
                    "车机可用存储空间不足（剩余 ${usable / (1024 * 1024)} MB，至少需要 ${requiredSpace / (1024 * 1024)} MB）"
                )
            )
            return
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(10)
        val stagedFile = File(stagingDir, "l6helper_$taskId.apk")
        var bytesReceived = 0L
        var actualSha = ""
        var handedOffToQueue = false

        try {
            log("[API] 开始接收 APK 上传 (来自 $callerName, 文件=$fileName, 大小=$contentLength 字节, 全量赋权=$grantAllPermissions)...")
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(stagedFile).use { fos ->
                val buf = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n < 0) break
                    if (n == 0) continue
                    fos.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    bytesReceived += n
                    remaining -= n
                }
                fos.flush()
            }
            actualSha = digest.digest().joinToString("") { "%02x".format(it) }

            if (bytesReceived != contentLength) {
                log("[API] ❌ 上传不完整: 收到 $bytesReceived / 预期 $contentLength 字节，拒绝安装")
                writeJson(
                    out,
                    400,
                    "Bad Request",
                    JSONObject()
                        .put("ok", false)
                        .put("outcome", "FAILED")
                        .put("error", "上传字节数不完整 ($bytesReceived/$contentLength)，未执行安装")
                        .put("bytesReceived", bytesReceived)
                        .put("cleanedUp", true)
                )
                return
            }

            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                log("[API] ❌ APK SHA-256 校验失败: 实际=${actualSha.take(12)}... 预期=${expectedSha.take(12)}...，拒绝安装")
                writeJson(
                    out,
                    400,
                    "Bad Request",
                    JSONObject()
                        .put("ok", false)
                        .put("outcome", "FAILED")
                        .put("error", "SHA-256 校验不一致，已拒绝安装并删除临时文件")
                        .put("sha256", actualSha)
                        .put("bytesReceived", bytesReceived)
                        .put("cleanedUp", true)
                )
                return
            }

            log("[API] ✅ APK 上传与 SHA-256 校验通过，正在提交至车机串行安装队列 ...")
            when (
                val enqueued = installJobManager.enqueue(
                    stagedFile = stagedFile,
                    fileName = fileName,
                    sha256 = actualSha,
                    bytesReceived = bytesReceived,
                    grantAllPermissions = grantAllPermissions,
                    callerName = callerName
                )
            ) {
                is EnqueueJobResult.Accepted -> {
                    handedOffToQueue = true
                    writeJson(out, 202, "Accepted", enqueued.job.toJson())
                }
                is EnqueueJobResult.Rejected -> {
                    val reason = if (enqueued.httpStatus == 429) "Too Many Requests" else "Service Unavailable"
                    writeJson(
                        out,
                        enqueued.httpStatus,
                        reason,
                        JSONObject()
                            .put("ok", false)
                            .put("error", enqueued.reason)
                            .put("cleanedUp", true)
                    )
                }
            }
        } finally {
            if (!handedOffToQueue && stagedFile.exists()) {
                stagedFile.delete()
            }
        }
    }

    private fun buildStatusJson(st: LocalAdbShellStatus): JSONObject {
        val dev = backend.getDeviceSummary()
        val lanArr = JSONArray()
        dev.lanAddresses.forEach { lanArr.put(it) }
        return JSONObject()
            .put("service", SERVICE_ID)
            .put("protocolVersion", PROTOCOL_VERSION)
            .put("model", dev.model)
            .put("androidId", dev.androidId)
            .put("pluginVersion", dev.pluginVersion)
            .put("port", boundPort)
            .put("lanAddresses", lanArr)
            .put("pairedCount", authManager.pairedCount())
            .put(
                "rootService",
                JSONObject()
                    .put("state", st.rootServiceState.name)
                    .put("uid", st.rootServiceUid ?: JSONObject.NULL)
            )
            .put(
                "adbShell",
                JSONObject()
                    .put("connected", st.adbConnected)
                    .put("tlsPort", st.tlsPort ?: JSONObject.NULL)
                    .put("hasPersistentKey", st.hasPersistentKey)
                    .put("adbKeysState", st.adbKeysState.name)
                    .put("uid", st.adbShellUid ?: JSONObject.NULL)
                    .put("stage", st.stage)
                    .put("lastError", st.lastError ?: "")
            )
    }

    private fun readJsonBody(inp: InputStream, contentLength: Long, out: OutputStream): JSONObject? {
        if (contentLength <= 0L || contentLength > MAX_JSON_BODY_BYTES) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "请求体长度无效"))
            return null
        }
        val buf = ByteArrayOutputStream(contentLength.toInt())
        val tmp = ByteArray(4096)
        var rem = contentLength
        while (rem > 0) {
            val n = inp.read(tmp, 0, minOf(tmp.size.toLong(), rem).toInt())
            if (n < 0) break
            buf.write(tmp, 0, n)
            rem -= n
        }
        return try {
            JSONObject(buf.toString("UTF-8"))
        } catch (_: Exception) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "JSON 格式无效"))
            null
        }
    }

    private fun writeJson(out: OutputStream, statusCode: Int, reason: String, bodyObj: JSONObject) {
        val bodyBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    private fun readLine(inp: InputStream, maxBytes: Int): String? {
        val sb = StringBuilder()
        var count = 0
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            count++
            if (count > maxBytes) return sb.toString()
        }
        return sb.toString()
    }

    override fun close() {
        running.set(false)
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(serverSocket)
        serverSocket = null
        activeSockets.toList().forEach { closeQuietly(it) }
        activeSockets.clear()
        pool?.let { exec ->
            exec.shutdown()
            try {
                if (!exec.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                    exec.shutdownNow()
                }
            } catch (_: InterruptedException) {
                exec.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
        pool = null
        try {
            acceptThread?.join(800)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        acceptThread = null
        closeQuietly(installJobManager)
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_PORT = 18623
        const val SERVICE_ID = "l6helper"
        const val PROTOCOL_VERSION = 1
        const val MAX_CONCURRENT_CLIENTS = 6
        const val MAX_REQUEST_LINE_BYTES = 2048
        const val MAX_HEADER_LINES = 48
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_JSON_BODY_BYTES = 64 * 1024L
        const val MAX_APK_UPLOAD_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MIN_FREE_SPACE_MARGIN_BYTES = 64L * 1024L * 1024L
        private val SHA256_REGEX = Regex("""^[0-9a-f]{64}$""")
    }
}
