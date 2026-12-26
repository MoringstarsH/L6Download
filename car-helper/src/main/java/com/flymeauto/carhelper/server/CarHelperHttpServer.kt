package com.flymeauto.carhelper.server

import com.flymeauto.carhelper.adb.AuthRevokedException
import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.adb.OverlaySetOutcome
import com.flymeauto.carhelper.adb.PermissionGrantOutcome
import com.flymeauto.carhelper.adb.PrivilegedOpResult
import com.flymeauto.carhelper.install.ApkManifestInfo
import com.flymeauto.carhelper.install.AppPermissionGrantEngine
import com.flymeauto.carhelper.install.EnqueueJobResult
import com.flymeauto.carhelper.install.InstallJobManager
import com.flymeauto.carhelper.install.PermissionGrantReport
import com.flymeauto.carhelper.install.ReserveUploadResult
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
    fun ensureAdbShell(checkAuthStillValid: () -> Boolean): LocalAdbShellStatus = ensureAdbShell()
    fun listThirdPartyApps(): List<CarAppInfo>
    fun setOverlay(packageName: String, mode: String): OverlaySetOutcome
    fun setOverlay(packageName: String, mode: String, checkAuthStillValid: () -> Boolean): OverlaySetOutcome =
        setOverlay(packageName, mode)
    fun grantPermission(packageName: String, permission: String): PermissionGrantOutcome
    fun grantPermission(packageName: String, permission: String, checkAuthStillValid: () -> Boolean): PermissionGrantOutcome =
        grantPermission(packageName, permission)
    fun installApkFile(stagedApkFile: File, checkAuthStillValid: () -> Boolean): PrivilegedOpResult
    fun installApkFile(
        stagedApkFile: File,
        checkAuthStillValid: () -> Boolean,
        expectedAuthEpoch: Long?,
        authEpochFilePath: String?
    ): PrivilegedOpResult = installApkFile(stagedApkFile, checkAuthStillValid)
    fun grantAllDeclaredPermissions(manifest: ApkManifestInfo, checkAuthStillValid: () -> Boolean): PermissionGrantReport =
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
 * - /api/v1/install 读流前原子预占队列槽位与磁盘配额，支持 X-Install-Request-Id 去重，
 *   并在入队前复核配对撤销代次，所有拒绝/异常路径先真实核实文件删除再回报 cleanedUp。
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
        installRunner = { staged, check -> backend.installApkFile(staged, check) },
        permissionGranter = { manifest, check -> backend.grantAllDeclaredPermissions(manifest, check) },
        isAuthValid = { pairingId, epoch ->
            pairingId.isBlank() || authManager.isPairingActive(pairingId, epoch)
        },
        log = log,
        authEpochFilePath = authManager.revocationEpochFile.absolutePath,
        installRunnerWithEpoch = { staged, check, epoch, epochFile ->
            backend.installApkFile(staged, check, epoch, epochFile)
        }
    ),
    private val closeJobManagerOnClose: Boolean = true,
    private val spaceProvider: (File) -> Long = { it.usableSpace },
    private val tmpSpaceDir: File? = File("/data/local/tmp")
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

            val devSummary = backend.getDeviceSummary()
            val serverIdentity = computeServerIdentity(devSummary.androidId)

            // 3. 路由：公开端点 (/health, /pair)
            if (method == "GET" && rawPath == "/api/v1/health") {
                val body = JSONObject()
                    .put("ok", true)
                    .put("service", SERVICE_ID)
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("apiVersion", API_VERSION)
                    .put("pluginVersion", devSummary.pluginVersion)
                    .put("serverIdentity", serverIdentity)
                    .put("capabilities", buildCapabilitiesJson())
                writeJson(out, 200, "OK", body, serverIdentity)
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
                            .put("androidId", devSummary.androidId)
                            .put("serverIdentity", serverIdentity)
                            .put("protocolVersion", PROTOCOL_VERSION)
                            .put("apiVersion", API_VERSION)
                            .put("capabilities", buildCapabilitiesJson())
                        writeJson(out, 200, "OK", body, serverIdentity)
                    }
                    is PairAttemptResult.InvalidCode -> {
                        log("[API] ⚠️ 配对失败 ($remoteIp): ${res.reason}")
                        onPairedStateChanged()
                        writeJson(out, 401, "Unauthorized", JSONObject().put("error", res.reason), serverIdentity)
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
                                .put("retryAfterSeconds", res.retryAfterSeconds),
                            serverIdentity
                        )
                    }
                    is PairAttemptResult.StorageError -> {
                        log("[API] ❌ 配对凭证持久化失败 ($remoteIp): ${res.reason}")
                        writeJson(
                            out,
                            500,
                            "Internal Server Error",
                            JSONObject().put("error", res.reason),
                            serverIdentity
                        )
                    }
                }
                return
            }

            // 4. 其余所有接口强制 Bearer Token 鉴权（附带撤销代次）
            val authPair = authManager.verifyAuthorizationWithEpoch(headers["authorization"])
            if (authPair == null) {
                writeJson(out, 401, "Unauthorized", JSONObject().put("error", "未授权或配对凭证已失效，请重新配对"), serverIdentity)
                return
            }
            val (authed, authEpoch) = authPair
            val checkAuthStillValid: () -> Boolean = { authManager.isPairingActive(authed.deviceId, authEpoch) }

            when {
                method == "GET" && rawPath == "/api/v1/status" -> {
                    writeJson(out, 200, "OK", buildStatusJson(backend.getAdbStatus()), serverIdentity)
                }

                method == "POST" && rawPath == "/api/v1/adb-shell/ensure" -> {
                    if (!checkAuthStillValid()) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
                    log("[API] 收到手机端初始化/刷新本机 ADB Shell 请求 (by ${authed.deviceName})")
                    val st = try {
                        backend.ensureAdbShell(checkAuthStillValid)
                    } catch (e: AuthRevokedException) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", e.message ?: "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
                    writeJson(out, 200, "OK", buildStatusJson(st), serverIdentity)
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
                        JSONObject().put("userId", 0).put("apps", arr),
                        serverIdentity
                    )
                }

                method == "POST" && rawPath == "/api/v1/overlay/set" -> {
                    val json = readJsonBody(inp, headers["content-length"]?.toLongOrNull() ?: 0L, out) ?: return
                    val pkg = json.optString("packageName", "").trim()
                    val mode = json.optString("mode", "").trim()
                    if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidOverlayMode(mode)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "packageName 或 mode(allow|default) 无效"), serverIdentity)
                        return
                    }
                    if (!checkAuthStillValid()) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
                    val res = try {
                        backend.setOverlay(pkg, mode, checkAuthStillValid)
                    } catch (e: AuthRevokedException) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", e.message ?: "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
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
                            .put("message", res.message),
                        serverIdentity
                    )
                }

                method == "POST" && rawPath == "/api/v1/permission/grant" -> {
                    val json = readJsonBody(inp, headers["content-length"]?.toLongOrNull() ?: 0L, out) ?: return
                    val pkg = json.optString("packageName", "").trim()
                    val perm = json.optString("permission", "").trim()
                    if (!RootServiceProtocol.isValidPackageName(pkg) || !RootServiceProtocol.isValidPermissionName(perm)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "packageName 或 permission 无效"), serverIdentity)
                        return
                    }
                    // S21: 复用 AppPermissionGrantEngine 允许权限白名单，拦截破坏性/策略外权限
                    if (!AppPermissionGrantEngine.isPermissionAllowedByPolicy(perm)) {
                        writeJson(
                            out,
                            403,
                            "Forbidden",
                            JSONObject()
                                .put("ok", false)
                                .put("packageName", pkg)
                                .put("permission", perm)
                                .put("granted", false)
                                .put("via", "policy_guard")
                                .put("error", "权限不在受控策略白名单内，已拒绝授予: $perm")
                                .put("message", "权限不在受控策略白名单内，已拒绝授予: $perm"),
                            serverIdentity
                        )
                        return
                    }
                    if (!checkAuthStillValid()) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
                    val res = try {
                        backend.grantPermission(pkg, perm, checkAuthStillValid)
                    } catch (e: AuthRevokedException) {
                        writeJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", e.message ?: "配对凭证已撤销，请重新配对"), serverIdentity)
                        return
                    }
                    val code = when {
                        res.ok -> 200
                        res.via == "policy_guard" -> 403
                        else -> 500
                    }
                    val reasonText = when (code) {
                        200 -> "OK"
                        403 -> "Forbidden"
                        else -> "Internal Server Error"
                    }
                    writeJson(
                        out,
                        code,
                        reasonText,
                        JSONObject()
                            .put("ok", res.ok)
                            .put("packageName", res.packageName)
                            .put("permission", res.permission)
                            .put("granted", res.granted)
                            .put("via", res.via)
                            .put("message", res.message)
                            .put("error", if (res.ok) "" else res.message),
                        serverIdentity
                    )
                }

                method == "POST" && rawPath == "/api/v1/install" -> {
                    handleApkInstall(
                        inp = inp,
                        headers = headers,
                        out = out,
                        callerName = authed.deviceName,
                        pairingId = authed.deviceId,
                        authEpoch = authEpoch,
                        serverIdentity = serverIdentity
                    )
                }

                method == "GET" && rawPath.startsWith("/api/v1/install/requests/") -> {
                    val reqId = rawPath.removePrefix("/api/v1/install/requests/").trim()
                    if (!InstallJobManager.isValidRequestId(reqId)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "无效的 requestId"), serverIdentity)
                    } else {
                        val snapshot = installJobManager.findJobByRequestId(authed.deviceId, reqId)
                        if (snapshot == null) {
                            writeJson(out, 404, "Not Found", JSONObject().put("error", "未找到请求对应的安装任务: $reqId"), serverIdentity)
                        } else {
                            writeJson(out, 200, "OK", snapshot.toJson(), serverIdentity)
                        }
                    }
                }

                method == "GET" && rawPath.startsWith("/api/v1/install/jobs/") -> {
                    val jobId = rawPath.removePrefix("/api/v1/install/jobs/").trim()
                    if (!InstallJobManager.isValidJobId(jobId)) {
                        writeJson(out, 400, "Bad Request", JSONObject().put("error", "无效的 jobId"), serverIdentity)
                    } else {
                        val snapshot = installJobManager.getJob(jobId)
                        if (snapshot == null) {
                            writeJson(out, 404, "Not Found", JSONObject().put("error", "未找到安装任务: $jobId"), serverIdentity)
                        } else {
                            writeJson(out, 200, "OK", snapshot.toJson(), serverIdentity)
                        }
                    }
                }

                else -> {
                    writeJson(out, 404, "Not Found", JSONObject().put("error", "接口不存在: $method $rawPath"), serverIdentity)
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
        callerName: String,
        pairingId: String,
        authEpoch: Long,
        serverIdentity: String
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (headers["x-async-install"]?.trim() != "1") {
            writeJson(out, 426, "Upgrade Required", JSONObject().put("ok", false)
                .put("error", "请升级手机端 L6Download 至 1.7.1+"), serverIdentity)
            return
        }
        val expectedSha = headers["x-apk-sha256"]?.trim()?.lowercase().orEmpty()
        val fileName = headers["x-apk-filename"]?.trim()?.take(120).orEmpty()
        val grantAllPermissions = headers["x-grant-all-permissions"]?.trim().equals("true", ignoreCase = true)
        val rawRequestId = headers["x-install-request-id"]?.trim().orEmpty()
        val requestId = rawRequestId.takeIf { it.isNotEmpty() }

        if (contentLength <= 0L || contentLength > MAX_APK_UPLOAD_BYTES) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "Content-Length 无效或超出 2GB 上限"), serverIdentity)
            return
        }
        if (!SHA256_REGEX.matches(expectedSha)) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "缺少合法的 X-Apk-Sha256 (64位十六进制)"), serverIdentity)
            return
        }
        if (requestId != null && !InstallJobManager.isValidRequestId(requestId)) {
            writeJson(out, 400, "Bad Request", JSONObject().put("error", "X-Install-Request-Id 格式无效"), serverIdentity)
            return
        }

        // S10 / S13: 读取 body 前原子预占队列槽位与磁盘配额（并检查 requestId 去重）
        val reserve = installJobManager.tryReserveUpload(
            contentLength = contentLength,
            expectedSha256 = expectedSha,
            stagingDir = stagingDir,
            minFreeSpaceMarginBytes = minFreeSpaceMarginBytes,
            pairingId = pairingId,
            authEpoch = authEpoch,
            requestId = requestId,
            tmpDir = tmpSpaceDir,
            spaceProvider = spaceProvider
        )
        val reservation = when (reserve) {
            is ReserveUploadResult.Deduplicated -> {
                drainQuietly(inp, contentLength)
                log("[API] 命中请求去重 X-Install-Request-Id=$requestId -> 返回既有作业 ${reserve.existingJob.jobId}")
                writeJson(out, 202, "Accepted", reserve.existingJob.toJson(), serverIdentity)
                return
            }
            is ReserveUploadResult.Rejected -> {
                val reason = httpReasonFor(reserve.httpStatus)
                writeJson(
                    out,
                    reserve.httpStatus,
                    reason,
                    JSONObject().put("ok", false).put("error", reserve.reason),
                    serverIdentity
                )
                return
            }
            is ReserveUploadResult.Reserved -> reserve.reservation
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(10)
        val stagedFile = File(stagingDir, "l6helper_$taskId.apk")
        var bytesReceived = 0L
        var actualSha = ""
        var handedOffToQueue = false
        var reservationConsumed = false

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
                val cleaned = InstallJobManager.deleteAndVerify(stagedFile)
                log("[API] ❌ 上传不完整: 收到 $bytesReceived / 预期 $contentLength 字节，拒绝安装 (cleaned=$cleaned)")
                writeJson(
                    out,
                    400,
                    "Bad Request",
                    JSONObject()
                        .put("ok", false)
                        .put("outcome", "FAILED")
                        .put("error", "上传字节数不完整 ($bytesReceived/$contentLength)，未执行安装")
                        .put("bytesReceived", bytesReceived)
                        .put("cleanedUp", cleaned),
                    serverIdentity
                )
                return
            }

            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                val cleaned = InstallJobManager.deleteAndVerify(stagedFile)
                log("[API] ❌ APK SHA-256 校验失败: 实际=${actualSha.take(12)}... 预期=${expectedSha.take(12)}...，拒绝安装 (cleaned=$cleaned)")
                writeJson(
                    out,
                    400,
                    "Bad Request",
                    JSONObject()
                        .put("ok", false)
                        .put("outcome", "FAILED")
                        .put("error", "SHA-256 校验不一致，已拒绝安装并清理临时文件")
                        .put("sha256", actualSha)
                        .put("bytesReceived", bytesReceived)
                        .put("cleanedUp", cleaned),
                    serverIdentity
                )
                return
            }

            // S20: 长上传结束入队前再次复核撤销代次
            if (!authManager.isPairingActive(pairingId, authEpoch)) {
                val cleaned = InstallJobManager.deleteAndVerify(stagedFile)
                log("[API] 🚫 上传期间配对凭证已被撤销，拒绝入队并清理临时文件 (cleaned=$cleaned)")
                writeJson(
                    out,
                    401,
                    "Unauthorized",
                    JSONObject()
                        .put("ok", false)
                        .put("error", "上传期间配对凭证已撤销，已拒绝入队")
                        .put("cleanedUp", cleaned),
                    serverIdentity
                )
                return
            }

            log("[API] ✅ APK 上传与 SHA-256 校验通过，正在提交至车机串行安装队列 ...")
            reservationConsumed = true
            when (
                val enqueued = installJobManager.enqueue(
                    stagedFile = stagedFile,
                    fileName = fileName,
                    sha256 = actualSha,
                    bytesReceived = bytesReceived,
                    grantAllPermissions = grantAllPermissions,
                    callerName = callerName,
                    pairingId = pairingId,
                    authEpoch = authEpoch,
                    requestId = requestId,
                    reservationId = reservation.reservationId
                )
            ) {
                is EnqueueJobResult.Accepted -> {
                    handedOffToQueue = !enqueued.deduplicated
                    writeJson(out, 202, "Accepted", enqueued.job.toJson(), serverIdentity)
                }
                is EnqueueJobResult.Rejected -> {
                    val cleaned = enqueued.cleanedUp && InstallJobManager.deleteAndVerify(stagedFile)
                    val reason = httpReasonFor(enqueued.httpStatus)
                    writeJson(
                        out,
                        enqueued.httpStatus,
                        reason,
                        JSONObject()
                            .put("ok", false)
                            .put("error", enqueued.reason)
                            .put("cleanedUp", cleaned),
                        serverIdentity
                    )
                }
            }
        } finally {
            if (!reservationConsumed) {
                installJobManager.releaseReservation(reservation.reservationId)
            }
            if (!handedOffToQueue) {
                InstallJobManager.deleteAndVerify(stagedFile)
            }
        }
    }

    private fun drainQuietly(inp: InputStream, contentLength: Long) {
        try {
            val buf = ByteArray(16 * 1024)
            var rem = contentLength
            while (rem > 0L) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                if (n <= 0) break
                rem -= n
            }
        } catch (_: Exception) {
        }
    }

    private fun httpReasonFor(code: Int): String = when (code) {
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        507 -> "Insufficient Storage"
        else -> "Service Unavailable"
    }

    private fun buildCapabilitiesJson(): JSONObject = JSONObject()
        .put("apiVersion", API_VERSION)
        .put("asyncInstall", true)
        .put("grantAllPermissions", true)
        .put("requestDedup", true)

    private fun buildStatusJson(st: LocalAdbShellStatus): JSONObject {
        val dev = backend.getDeviceSummary()
        val lanArr = JSONArray()
        dev.lanAddresses.forEach { lanArr.put(it) }
        return JSONObject()
            .put("service", SERVICE_ID)
            .put("protocolVersion", PROTOCOL_VERSION)
            .put("apiVersion", API_VERSION)
            .put("capabilities", buildCapabilitiesJson())
            .put("model", dev.model)
            .put("androidId", dev.androidId)
            .put("serverIdentity", computeServerIdentity(dev.androidId))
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

    private fun writeJson(
        out: OutputStream,
        statusCode: Int,
        reason: String,
        bodyObj: JSONObject,
        serverIdentity: String = ""
    ) {
        val bodyBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            if (serverIdentity.isNotEmpty()) {
                append("X-Car-Server-Identity: $serverIdentity\r\n")
            }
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
        if (closeJobManagerOnClose) installJobManager.stopAccepting()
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
        if (closeJobManagerOnClose) {
            closeQuietly(installJobManager)
        }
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
        const val API_VERSION = 2
        const val MAX_CONCURRENT_CLIENTS = 6
        const val MAX_REQUEST_LINE_BYTES = 2048
        const val MAX_HEADER_LINES = 48
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_JSON_BODY_BYTES = 64 * 1024L
        const val MAX_APK_UPLOAD_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MIN_FREE_SPACE_MARGIN_BYTES = 64L * 1024L * 1024L
        private val SHA256_REGEX = Regex("""^[0-9a-f]{64}$""")

        fun computeServerIdentity(androidId: String): String {
            val clean = androidId.trim()
            if (clean.isEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("l6helper-car:$clean".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(24)
        }
    }
}
