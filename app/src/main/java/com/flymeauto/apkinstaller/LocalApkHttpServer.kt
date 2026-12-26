package com.flymeauto.apkinstaller

import android.content.Context
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class TargetTransferRecord(
    val bytesSent: Long,
    val eofReached: Boolean,
    val sha256Hex: String?,
    val succeeded: Boolean,
    val cancelled: Boolean,
    val errorMessage: String? = null
)

/**
 * 轻量级临时 HTTP 文件服务（仅限可信局域网/热点使用）：
 * - 每次任务生成独立高熵随机访问凭证（/dl/<token>/target.apk），传完或取消后立即失效；
 * - 优先绑定目标路由对应本机地址，并校验来源地址（IPv4 精确匹配，IPv6 支持同 /64 隐私地址）；
 * - 限制并发连接数与请求头大小，跟踪活动连接并在 close() 时幂等回收；
 * - 独立工作线程全量捕获预期 I/O 与 SAF 异常，区分无关请求、主动取消与目标传输失败；
 * - 仅将合法目标 GET 的单次完整发送记为传输状态，排除 HEAD、403/404 与重试累计值；
 * - 所有日志与异常输出均对临时访问凭证脱敏。
 */
class LocalApkHttpServer internal constructor(
    private val openApkStream: () -> InputStream?,
    private val apkSize: Long,
    private val port: Int,
    private val bindHost: String? = null,
    private val allowedRemoteHost: String? = null,
    private val allowSameIpv6Prefix64: Boolean = true,
    private val socketReadTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val log: (String) -> Unit = {},
    private val onTargetTransferError: ((String) -> Unit)? = null
) : Closeable {

    constructor(
        context: Context,
        apkUri: Uri,
        apkSize: Long,
        port: Int,
        bindHost: String? = null,
        allowedRemoteHost: String? = null,
        allowSameIpv6Prefix64: Boolean = true,
        log: (String) -> Unit,
        onTargetTransferError: ((String) -> Unit)? = null
    ) : this(
        openApkStream = { context.contentResolver.openInputStream(apkUri) },
        apkSize = apkSize,
        port = port,
        bindHost = bindHost,
        allowedRemoteHost = allowedRemoteHost,
        allowSameIpv6Prefix64 = allowSameIpv6Prefix64,
        socketReadTimeoutMs = DEFAULT_SOCKET_TIMEOUT_MS,
        log = log,
        onTargetTransferError = onTargetTransferError
    )

    val accessToken: String = generateAccessToken()
    val expectedPath: String = "/dl/$accessToken/target.apk"

    @Volatile
    var boundPort: Int = port
        private set

    @Volatile
    var boundAddressDescription: String = ""
        private set

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val tokenValid = AtomicBoolean(true)

    private val activeSockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val concurrencyLimiter = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private var workerPool: ExecutorService? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var latestTargetTransfer: TargetTransferRecord? = null

    private val allowedInetAddr: InetAddress? = allowedRemoteHost
        ?.takeIf { it.isNotBlank() }
        ?.let {
            try {
                InetAddress.getByName(normalizeHost(it))
            } catch (_: Exception) {
                null
            }
        }

    fun getTargetTransferRecord(): TargetTransferRecord? = latestTargetTransfer

    fun invalidateToken() {
        tokenValid.set(false)
    }

    fun buildTargetUrl(phoneHost: String): String {
        val urlHost = formatHostForUrl(phoneHost)
        return "http://$urlHost:$boundPort$expectedPath"
    }

    fun buildRedactedUrl(phoneHost: String): String {
        val urlHost = formatHostForUrl(phoneHost)
        return "http://$urlHost:$boundPort/dl/***/target.apk"
    }

    fun start() {
        check(!closed.get()) { "LocalApkHttpServer 已关闭，不能重复启动" }
        val ss = createBoundServerSocket()
        serverSocket = ss
        boundPort = ss.localPort
        running.set(true)

        val pool = Executors.newFixedThreadPool(MAX_CONCURRENT_CONNECTIONS) { runnable ->
            Thread(runnable, "ApkHttpWorker").apply { isDaemon = true }
        }
        workerPool = pool

        acceptThread = Thread({
            while (running.get() && !ss.isClosed) {
                val client: Socket = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (e: IOException) {
                    if (running.get()) {
                        safeLog("[HTTP] 接收连接异常: ${e.message}")
                    }
                    break
                } catch (e: Throwable) {
                    if (running.get()) {
                        safeLog("[HTTP] 接收循环异常: ${e.javaClass.simpleName}: ${e.message}")
                    }
                    break
                }

                if (!running.get()) {
                    closeQuietly(client)
                    break
                }

                if (!concurrencyLimiter.tryAcquire()) {
                    try {
                        client.soTimeout = 2_000
                        sendSimpleResponse(client.getOutputStream(), 503, "Service Unavailable", "Busy\n", isHead = false)
                    } catch (_: Exception) {
                    } finally {
                        closeQuietly(client)
                    }
                    continue
                }

                activeSockets.add(client)
                try {
                    pool.execute {
                        try {
                            handleClient(client)
                        } finally {
                            activeSockets.remove(client)
                            closeQuietly(client)
                            concurrencyLimiter.release()
                        }
                    }
                } catch (_: Exception) {
                    activeSockets.remove(client)
                    closeQuietly(client)
                    concurrencyLimiter.release()
                }
            }
        }, "ApkHttpAccept").apply {
            isDaemon = true
            start()
        }
    }

    private fun createBoundServerSocket(): ServerSocket {
        val normalizedBind = bindHost?.let { normalizeHost(it) }?.takeIf { it.isNotBlank() }
        if (normalizedBind != null) {
            try {
                val addr = InetAddress.getByName(normalizedBind)
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(addr, port), 16)
                    boundAddressDescription = "${formatHostForUrl(normalizedBind)}:$localPort"
                }
            } catch (e: Exception) {
                safeLog("[HTTP] 绑定指定地址 $normalizedBind:$port 失败 (${e.message})，回退到双栈监听 [::]:$port")
            }
        }
        return try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), port), 16)
                boundAddressDescription = "[::]:$localPort (IPv6 + IPv4)"
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 16)
                boundAddressDescription = "0.0.0.0:$localPort"
            }
        }
    }

    private fun handleClient(client: Socket) {
        var isAuthorizedTargetGet = false
        var bytesSent = 0L
        try {
            client.soTimeout = socketReadTimeoutMs
            val input = client.getInputStream()
            val out = client.getOutputStream()

            val requestLine = readHttpLine(input, MAX_REQUEST_LINE_BYTES) ?: return
            if (requestLine.length > MAX_REQUEST_LINE_BYTES) {
                sendSimpleResponse(out, 414, "URI Too Long", "URI Too Long\n", isHead = false)
                return
            }

            // 读取请求头并限制总行数与总字节数
            var headerLines = 0
            var totalHeaderBytes = requestLine.length + 2
            while (true) {
                val line = readHttpLine(input, MAX_HEADER_BYTES) ?: break
                if (line.isEmpty()) break
                headerLines++
                totalHeaderBytes += line.length + 2
                if (headerLines > MAX_HEADER_LINES || totalHeaderBytes > MAX_HEADER_BYTES) {
                    sendSimpleResponse(out, 431, "Request Header Fields Too Large", "Headers Too Large\n", isHead = false)
                    return
                }
            }

            val parts = requestLine.trim().split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: ""
            val rawPath = parts.getOrNull(1)?.substringBefore("?") ?: "/"
            val remoteAddr = client.inetAddress
            val remoteIp = remoteAddr?.hostAddress?.substringBefore("%") ?: "unknown"
            val redactedPath = LogBuffer.redactUrlToken(rawPath, accessToken)

            if (method != "GET" && method != "HEAD") {
                safeLog("[HTTP] 拒绝不支持的方法: $method $redactedPath (来自 $remoteIp)")
                sendSimpleResponse(out, 405, "Method Not Allowed", "Method Not Allowed\n", isHead = false)
                return
            }

            // 1. 来源地址校验
            if (!isSourceAllowed(remoteAddr)) {
                safeLog("[HTTP] 拒绝非目标来源请求: 来自 $remoteIp ($method $redactedPath)")
                sendSimpleResponse(out, 403, "Forbidden", "Forbidden\n", isHead = (method == "HEAD"))
                return
            }

            // 2. 凭证与路径校验（恒定时间比较防时序侧信道）
            if (!tokenValid.get() || !constantTimeEquals(rawPath, expectedPath)) {
                safeLog("[HTTP] 拒绝无效或已失效凭证请求: 来自 $remoteIp ($method $redactedPath)")
                sendSimpleResponse(out, 403, "Forbidden", "Forbidden\n", isHead = (method == "HEAD"))
                return
            }

            safeLog("[HTTP] 收到合法目标请求 (来自 $remoteIp): $method /dl/***/target.apk")

            // HEAD 仅做预检，不消耗下载资格、不修改目标传输计数
            if (method == "HEAD") {
                val headHeader = buildSuccessHeaders()
                out.write(headHeader.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                return
            }

            // 合法目标 GET：每次尝试单独计数，不累计历史重试
            isAuthorizedTargetGet = true
            val apkStream = try {
                openApkStream()
            } catch (e: Exception) {
                val reason = "无法通过 SAF 打开 APK 文件流: ${e.message ?: e.javaClass.simpleName}"
                recordTargetFailure(bytesSent = 0L, cancelled = !running.get(), reason = reason)
                sendSimpleResponse(out, 500, "Internal Server Error", "Cannot open APK\n", isHead = false)
                return
            }

            if (apkStream == null) {
                val reason = "SAF 打开 APK 文件流返回空"
                recordTargetFailure(bytesSent = 0L, cancelled = !running.get(), reason = reason)
                sendSimpleResponse(out, 500, "Internal Server Error", "Cannot open APK\n", isHead = false)
                return
            }

            apkStream.use { stream ->
                val okHeader = buildSuccessHeaders()
                out.write(okHeader.toByteArray(Charsets.ISO_8859_1))

                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var nextLogThreshold = 2L * 1024 * 1024
                var eofReached: Boolean

                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) {
                        eofReached = true
                        break
                    }
                    if (!running.get()) {
                        recordTargetFailure(
                            bytesSent = bytesSent,
                            cancelled = true,
                            reason = "任务已取消，中止 HTTP 文件发送"
                        )
                        return
                    }
                    if (read == 0) continue

                    out.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    bytesSent += read

                    if (bytesSent >= nextLogThreshold) {
                        val mb = bytesSent / (1024.0 * 1024.0)
                        if (apkSize > 0) {
                            val pct = (bytesSent * 100 / apkSize).coerceAtMost(100)
                            safeLog("[HTTP] 传输进度: ${"%.1f".format(mb)} MB ($pct%)")
                        } else {
                            safeLog("[HTTP] 已发送: ${"%.1f".format(mb)} MB")
                        }
                        nextLogThreshold += 2L * 1024 * 1024
                    }
                }
                out.flush()

                val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
                val sizeOk = (apkSize <= 0 || bytesSent == apkSize) && bytesSent > 0 && eofReached
                if (sizeOk) {
                    latestTargetTransfer = TargetTransferRecord(
                        bytesSent = bytesSent,
                        eofReached = true,
                        sha256Hex = sha256Hex,
                        succeeded = true,
                        cancelled = false,
                        errorMessage = null
                    )
                    safeLog("[HTTP] 传输完成，共发送 $bytesSent 字节 (${"%.2f".format(bytesSent / (1024.0 * 1024.0))} MB)")
                } else {
                    val reason = "发送字节数与预期不符（已发送 $bytesSent 字节，预期 $apkSize 字节，EOF=$eofReached）"
                    recordTargetFailure(bytesSent = bytesSent, cancelled = false, reason = reason)
                }
            }
        } catch (e: IOException) {
            if (isAuthorizedTargetGet) {
                val cancelled = !running.get()
                val reason = if (cancelled) {
                    "HTTP 服务已停止，目标传输已取消"
                } else {
                    "目标 HTTP 传输 I/O 异常（已发送 $bytesSent 字节）: ${e.message ?: e.javaClass.simpleName}"
                }
                recordTargetFailure(bytesSent = bytesSent, cancelled = cancelled, reason = reason)
            } else if (running.get()) {
                safeLog("[HTTP] 忽略无关连接 I/O 异常: ${e.message ?: e.javaClass.simpleName}")
            }
        } catch (e: Throwable) {
            if (isAuthorizedTargetGet) {
                val reason = "目标 HTTP 传输异常: ${e.javaClass.simpleName}: ${e.message}"
                recordTargetFailure(bytesSent = bytesSent, cancelled = !running.get(), reason = reason)
            } else if (running.get()) {
                safeLog("[HTTP] 忽略无关连接异常: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun recordTargetFailure(bytesSent: Long, cancelled: Boolean, reason: String) {
        val safeReason = LogBuffer.redactUrlToken(reason, accessToken)
        latestTargetTransfer = TargetTransferRecord(
            bytesSent = bytesSent,
            eofReached = false,
            sha256Hex = null,
            succeeded = false,
            cancelled = cancelled,
            errorMessage = safeReason
        )
        safeLog("[HTTP] $safeReason")
        if (!cancelled) {
            onTargetTransferError?.invoke(safeReason)
        }
    }

    private fun buildSuccessHeaders(): String {
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/vnd.android.package-archive\r\n")
            if (apkSize > 0) {
                append("Content-Length: $apkSize\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
    }

    private fun sendSimpleResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        bodyText: String,
        isHead: Boolean
    ) {
        val body = bodyText.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!isHead) {
            out.write(body)
        }
        out.flush()
    }

    private fun readHttpLine(input: InputStream, maxBytes: Int): String? {
        val sb = StringBuilder()
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                sb.append(b.toChar())
            }
            count++
            if (count > maxBytes) {
                return sb.toString()
            }
        }
        return sb.toString()
    }

    internal fun isSourceAllowed(remoteAddr: InetAddress?): Boolean {
        val expected = allowedInetAddr ?: return true
        if (remoteAddr == null) return false

        val normalizedExpected = unwrapMappedIpv4(expected)
        val normalizedRemote = unwrapMappedIpv4(remoteAddr)

        if (normalizedExpected.address.contentEquals(normalizedRemote.address)) {
            return true
        }

        // 车机开启 IPv6 隐私扩展（RFC 4941）时，出站拉取 HTTP 的临时 IPv6 与 Telnet 目标 IPv6 同属热点 /64 网段
        if (allowSameIpv6Prefix64 &&
            normalizedExpected is Inet6Address &&
            normalizedRemote is Inet6Address &&
            !normalizedExpected.isLoopbackAddress &&
            !normalizedRemote.isLoopbackAddress
        ) {
            val expBytes = normalizedExpected.address
            val remBytes = normalizedRemote.address
            if (expBytes.size == 16 && remBytes.size == 16) {
                for (i in 0 until 8) {
                    if (expBytes[i] != remBytes[i]) return false
                }
                return true
            }
        }
        return false
    }

    private fun unwrapMappedIpv4(addr: InetAddress): InetAddress {
        val bytes = addr.address
        if (bytes.size == 16) {
            val isV4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() &&
                bytes[11] == 0xFF.toByte()
            if (isV4Mapped) {
                return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
            }
        }
        return addr
    }

    private fun safeLog(msg: String) {
        log(LogBuffer.redactUrlToken(msg, accessToken))
    }

    override fun close() {
        tokenValid.set(false)
        running.set(false)
        if (!closed.compareAndSet(false, true)) {
            return
        }

        closeQuietly(serverSocket)
        serverSocket = null

        val socketsSnapshot = activeSockets.toList()
        socketsSnapshot.forEach { closeQuietly(it) }
        activeSockets.clear()

        workerPool?.let { pool ->
            pool.shutdown()
            try {
                if (!pool.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                    pool.shutdownNow()
                    pool.awaitTermination(1500, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                pool.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
        workerPool = null

        acceptThread?.let { t ->
            try {
                t.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        acceptThread = null
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val MAX_CONCURRENT_CONNECTIONS = 4
        const val MAX_HEADER_LINES = 32
        const val MAX_HEADER_BYTES = 8 * 1024
        const val MAX_REQUEST_LINE_BYTES = 2 * 1024
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000

        private val secureRandom = SecureRandom()

        fun generateAccessToken(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].code xor b[i].code)
            }
            return diff == 0
        }

        /**
         * 清理用户可能输入的中括号和空格，返回裸 IP/主机名。
         */
        fun normalizeHost(raw: String): String {
            return raw.trim().removePrefix("[").removeSuffix("]").trim()
        }

        /**
         * 构造 URL 中的 host 片段：IPv6 自动加 [ ]，IPv4 原样返回。
         */
        fun formatHostForUrl(raw: String): String {
            val clean = normalizeHost(raw)
            return if (clean.contains(":")) "[$clean]" else clean
        }

        fun isIpv6(raw: String): Boolean {
            return normalizeHost(raw).contains(":")
        }

        private val STRICT_IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
        private val STRICT_IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:]{2,45}$""")

        /**
         * T04: 在 trim / 去括号前先严格检查原值，拒绝任何控制字符、单边括号、嵌套/多余括号、
         * 空白、域名、shell 元字符与 %scope，仅接受合法纯数字 IPv4 或 IPv6 字面量。
         */
        fun isValidNumericIpLiteral(raw: String): Boolean {
            if (raw.isEmpty()) return false
            // 在 trim 之前先拦截所有控制字符（含首尾 \r / \n / \t / \u0000 等）
            if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
                return false
            }
            val trimmed = raw.trim(' ')
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) {
                return false
            }

            val startsBracket = trimmed.startsWith("[")
            val endsBracket = trimmed.endsWith("]")
            if (startsBracket != endsBracket) {
                // 拒绝单边括号，如 "[2409::1" 或 "2409::1]"
                return false
            }
            val clean = if (startsBracket) {
                val inner = trimmed.substring(1, trimmed.length - 1)
                if (inner.isEmpty() || inner.contains('[') || inner.contains(']') || !inner.contains(':')) {
                    return false
                }
                inner
            } else {
                if (trimmed.contains('[') || trimmed.contains(']')) {
                    return false
                }
                trimmed
            }

            val v4 = STRICT_IPV4_REGEX.matchEntire(clean)
            if (v4 != null) {
                return (1..4).all { idx ->
                    val octet = v4.groupValues[idx].toIntOrNull()
                    octet != null && octet in 0..255
                }
            }
            if (clean.contains(":") && STRICT_IPV6_CHARS_REGEX.matches(clean)) {
                return try {
                    InetAddress.getByName(clean) is Inet6Address
                } catch (_: Exception) {
                    false
                }
            }
            return false
        }

        /**
         * 结合所选目标设备网口与系统实际路由表选择手机本机地址：
         * 1. 若已知目标所在网口（如 ap0 / wlan2），优先在该网口上选同协议族地址；
         * 2. 通过 UDP connect 探测系统内核实际出站路由地址（不发送任何网络包，适配热点/Wi-Fi/蜂窝共存）；
         * 3. 若目标为 IPv6，匹配相同 /64 前缀的本机地址；
         * 4. 最后回退到全局网口优先级评分。
         */
        fun detectLocalIpForTarget(
            targetHost: String?,
            preferredIface: String? = null,
            preferIpv6: Boolean = targetHost?.let { isIpv6(it) } ?: true
        ): Pair<String?, String> {
            val cleanTarget = targetHost?.let { normalizeHost(it) }.orEmpty()
            val v6Candidates = detectAllCandidateIps(ipv6Only = true)
            val v4Candidates = detectAllCandidateIps(ipv6Only = false)
            val primaryCandidates = if (preferIpv6) v6Candidates else v4Candidates

            // 1. 优先匹配用户所选设备所在的网口
            if (!preferredIface.isNullOrBlank()) {
                val onIface = primaryCandidates.firstOrNull { it.first.equals(preferredIface, ignoreCase = true) }
                if (onIface != null) {
                    return onIface.second to "所选设备网口 (${onIface.first})"
                }
            }

            // 2. 通过系统路由表探测到达目标地址的本机源 IP（UDP connect 仅查内核路由表）
            if (cleanTarget.isNotBlank()) {
                val routed = probeRoutedLocalIp(cleanTarget)
                if (routed != null) {
                    return routed to "内核路由匹配"
                }
            }

            // 3. 若目标为 IPv6，优先选择与目标同 /64 前缀的本机 IPv6
            if (preferIpv6 && cleanTarget.contains(":")) {
                val targetPrefix = extractIpv6Prefix64(cleanTarget)
                if (targetPrefix != null) {
                    val samePrefix = v6Candidates.firstOrNull { (_, ip) ->
                        extractIpv6Prefix64(ip) == targetPrefix
                    }
                    if (samePrefix != null) {
                        return samePrefix.second to "同 /64 前缀网口 (${samePrefix.first})"
                    }
                }
            }

            // 4. 回退全局优先级
            val fallback = if (preferIpv6) {
                v6Candidates.firstOrNull() ?: v4Candidates.firstOrNull()
            } else {
                v4Candidates.firstOrNull() ?: v6Candidates.firstOrNull()
            }
            return if (fallback != null) {
                fallback.second to "候选网口 (${fallback.first})"
            } else {
                null to "未检测到可用地址"
            }
        }

        private fun probeRoutedLocalIp(targetHost: String): String? {
            return try {
                val targetAddr = InetAddress.getByName(targetHost)
                DatagramSocket().use { ds ->
                    ds.connect(targetAddr, 9)
                    val local = ds.localAddress ?: return null
                    if (local.isAnyLocalAddress || local.isLoopbackAddress || local.isLinkLocalAddress) {
                        return null
                    }
                    local.hostAddress?.substringBefore("%")?.takeIf { it.isNotBlank() }
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun extractIpv6Prefix64(rawIp: String): String? {
            return try {
                val addr = InetAddress.getByName(normalizeHost(rawIp).substringBefore("%"))
                if (addr !is Inet6Address) return null
                val b = addr.address
                if (b.size != 16) return null
                (0 until 8 step 2).joinToString(":") { i ->
                    val v = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
                    v.toString(16)
                }
            } catch (_: Exception) {
                null
            }
        }

        fun detectLocalIp(preferIpv6: Boolean): String? {
            return detectLocalIpForTarget(targetHost = null, preferredIface = null, preferIpv6 = preferIpv6).first
        }

        /**
         * 返回所有可用候选地址列表，格式为 Pair(网口名, IP)，按优先级排序。
         */
        fun detectAllCandidateIps(ipv6Only: Boolean): List<Pair<String, String>> {
            val scored = mutableListOf<Triple<Int, String, String>>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase()
                    if (name.startsWith("dummy") || name.startsWith("tun") || name.startsWith("ppp")) {
                        continue
                    }
                    val ifacePriority = when {
                        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
                        name.startsWith("wlan") -> 2
                        name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") -> 3
                        name.startsWith("rmnet") || name.startsWith("ccmni") -> 4
                        else -> 5
                    }

                    for (addr in iface.inetAddresses) {
                        if (addr.isLoopbackAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) continue
                        if (ipv6Only) {
                            if (addr is Inet6Address && !addr.isLinkLocalAddress) {
                                val rawIp = addr.hostAddress?.substringBefore("%") ?: continue
                                // 全局单播 (2xxx/3xxx) 优先于 ULA (fc/fd)
                                val scopeBoost = if (rawIp.startsWith("2") || rawIp.startsWith("3")) 0 else 10
                                scored.add(Triple(ifacePriority + scopeBoost, iface.name, rawIp))
                            }
                        } else {
                            if (addr is Inet4Address && addr.isSiteLocalAddress) {
                                if (name.startsWith("rmnet") || name.startsWith("ccmni")) continue
                                val rawIp = addr.hostAddress ?: continue
                                scored.add(Triple(ifacePriority, iface.name, rawIp))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                return emptyList()
            }
            return scored.sortedBy { it.first }.map { it.second to it.third }.distinctBy { it.second }
        }
    }
}
