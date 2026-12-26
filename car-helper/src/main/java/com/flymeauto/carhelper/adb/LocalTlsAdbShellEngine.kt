package com.flymeauto.carhelper.adb

import com.flymeauto.shared.GrantSafety
import android.content.Context
import android.os.Build
import android.util.Log
import com.flymeauto.carhelper.install.AppPermissionGrantEngine
import com.flymeauto.carhelper.install.InstallErrorTranslator
import com.flymeauto.carhelper.install.PermissionCommandBridge
import com.flymeauto.carhelper.root.LocalShellResult
import com.flymeauto.carhelper.root.RootServiceBridge
import com.flymeauto.carhelper.root.RootServiceProtocol
import com.flymeauto.carhelper.root.RootServiceResponse
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

enum class RootServiceState {
    CONNECTED,
    DISCONNECTED,
    ERROR
}

enum class AdbKeysState {
    PENDING,
    INJECTED,
    FAILED
}

data class LocalAdbShellStatus(
    val rootServiceState: RootServiceState = RootServiceState.DISCONNECTED,
    val rootServiceUid: Int? = null,
    val adbConnected: Boolean = false,
    val tlsPort: Int? = null,
    val hasPersistentKey: Boolean = false,
    val adbKeysState: AdbKeysState = AdbKeysState.PENDING,
    val adbShellUid: Int? = null,
    val stage: String = "未初始化",
    val lastError: String? = null
)

class AuthRevokedException(
    message: String = "配对凭证已撤销，已停止操作"
) : IllegalStateException(message)

data class PrivilegedOpResult(
    val ok: Boolean,
    val via: String, // "adb_shell" or "root_service_fallback"
    val exitCode: Int,
    val output: String,
    val error: String? = null,
    val dispatched: Boolean = true,
    val uncertain: Boolean = false,
    val installErrorCode: String? = null,
    val tmpCleanedUp: Boolean = true,
    val mayStillBeRunning: Boolean = uncertain
)

data class OverlaySetOutcome(
    val ok: Boolean,
    val packageName: String,
    val beforeMode: String,
    val afterMode: String,
    val verified: Boolean,
    val via: String,
    val message: String
)

data class PermissionGrantOutcome(
    val ok: Boolean,
    val packageName: String,
    val permission: String,
    val granted: Boolean,
    val via: String,
    val message: String
)

data class CarPackageEntry(
    val packageName: String,
    val uid: Int
)

interface LocalAdbTransport {
    fun isConnected(): Boolean
    fun connect(host: String, port: Int, timeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS): Boolean
    fun shell(command: String, timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS): LocalShellResult
    fun requestRoot(timeoutMs: Long = DEFAULT_ROOT_TIMEOUT_MS): String
    fun disconnect()

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_SHELL_TIMEOUT_MS = 10_000L
        const val DEFAULT_INSTALL_TIMEOUT_MS = 900_000L
        const val DEFAULT_ROOT_TIMEOUT_MS = 8_000L
    }
}

/**
 * 基于 libadb-android 的本机无线调试 TLS 传输实现：
 * - 每次 connect() 强制先彻底销毁旧 AbsAdbConnectionManager 实例并新建全新实例，绝不复用断线后的旧状态/挂起连接；
 * - 每次连接从持久化密钥库重新加载同一套 RSA-2048 私钥与自签 X.509 证书（与写入 adb_keys 的公钥严格同源）；
 * - connect / shell / requestRoot 均具备显式超时保护，超时立即关闭底层连接防止留下僵尸 ESTABLISHED 套接字；
 * - 读取流严格仅在 n < 0 时判 EOF（修复 n == 0 误提前退出的隐患）。
 */
class LibAdbTlsTransport(
    private val keyStore: AdbKeyMaterialStore,
    private val managerFactory: (AdbIdentityMaterial) -> AbsAdbConnectionManager = ::createFreshManager
) : LocalAdbTransport {

    @Volatile
    private var manager: AbsAdbConnectionManager? = null

    override fun isConnected(): Boolean {
        val m = manager ?: return false
        return try {
            m.isConnected
        } catch (_: Exception) {
            false
        }
    }

    override fun connect(host: String, port: Int, timeoutMs: Long): Boolean {
        // 铁律：每次连接前彻底关闭并丢弃旧实例，绝不复用旧 AbsAdbConnectionManager
        disconnect()

        val identity = keyStore.loadOrGenerate()
        val fresh = managerFactory(identity)
        manager = fresh

        val ok = try {
            runWithTimeout(timeoutMs, "TLS 连接 $host:$port") {
                fresh.connect(host, port)
            }
        } catch (e: Exception) {
            closeManagerQuietly(fresh)
            if (manager === fresh) manager = null
            throw e
        }

        if (!ok) {
            closeManagerQuietly(fresh)
            if (manager === fresh) manager = null
        }
        return ok
    }

    override fun shell(command: String, timeoutMs: Long): LocalShellResult {
        val current = manager ?: throw IOException("本机 ADB 未连接")
        return try {
            runWithTimeout(timeoutMs, "ADB shell") {
                val marker = "__l6rc_${UUID.randomUUID().toString().replace("-", "").take(8)}_"
                val wrapped = "$command 2>&1; __l6rc_rc=\$?; echo; echo ${marker}\$__l6rc_rc"
                val raw = current.openStream("shell:$wrapped").use { stream ->
                    stream.openInputStream().use { inp ->
                        readShellOutput(inp, marker)
                    }
                }
                parseMarkedShellResult(raw, marker)
            }
        } catch (e: Exception) {
            // 超时或流异常时立即关闭底层连接，避免挂起 ESTABLISHED 套接字
            closeManagerQuietly(current)
            if (manager === current) manager = null
            throw e
        }
    }

    override fun requestRoot(timeoutMs: Long): String {
        val current = manager ?: throw IOException("本机 ADB 未连接")
        return try {
            runWithTimeout(timeoutMs, "ADB root:") {
                current.openStream("root:").use { stream ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(1024)
                    stream.openInputStream().use { inp ->
                        while (true) {
                            val n = try {
                                inp.read(buf)
                            } catch (e: IOException) {
                                // root: 流由 adbd 主动关闭；libadb 3.1.1 在等待 EOF 时可能抛
                                // "Stream closed."，这里按正常 EOF 处理，避免把 root 响应吞掉。
                                if (isStreamClosedException(e)) break
                                throw e
                            }
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                        }
                    }
                    out.toString("UTF-8").trim()
                }
            }
        } finally {
            // 发送 root: 后无论响应或异常都强制彻底销毁旧连接，后续由全新实例重连
            closeManagerQuietly(current)
            if (manager === current) manager = null
        }
    }

    override fun disconnect() {
        val current = manager
        manager = null
        if (current != null) {
            closeManagerQuietly(current)
        }
    }

    private fun closeManagerQuietly(m: AbsAdbConnectionManager) {
        try {
            m.disconnect()
        } catch (_: Exception) {
        }
        try {
            m.close()
        } catch (_: Exception) {
        }
    }

    private fun <T> runWithTimeout(timeoutMs: Long, label: String, block: () -> T): T {
        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "L6AdbOp").apply { isDaemon = true }
        }
        val future = exec.submit(Callable { block() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (te: TimeoutException) {
            future.cancel(true)
            throw IOException("$label 超时 (${timeoutMs}ms)", te)
        } catch (ee: ExecutionException) {
            val cause = ee.cause
            if (cause is Exception) throw cause
            throw IOException("$label 执行异常: ${cause?.message ?: ee.message}", cause)
        } finally {
            exec.shutdownNow()
        }
    }

    companion object {
        const val MAX_SHELL_OUTPUT_BYTES = 512 * 1024

        /**
         * S22: 增量扫描带随机 marker 的退出码行（O(N) 线性扫描，避免每 4 KiB 全量重解码的近平方开销），
         * 同时对缓存输出施加硬上限，超限时保留有界诊断尾部并标注截断。
         *
         * libadb-android 3.1.1 的 AdbStream.read() 在对端正常发送 CLSE 关闭流时，
         * 若读线程正在等待下一次 read，会抛 IOException("Stream closed.") 而不是返回 -1。
         * 这里一旦在增量窗口中匹配到完整 marker 行就立即停止读取；若异常发生前 marker 已完整到达，也按正常 EOF 处理。
         */
        internal fun readShellOutput(
            input: InputStream,
            marker: String,
            maxBytes: Int = MAX_SHELL_OUTPUT_BYTES
        ): String {
            val safeMax = maxBytes.coerceAtLeast(marker.length + 128)
            val tailRing = BoundedTailBuffer(safeMax)
            val buf = ByteArray(4096)
            val overlapLimit = marker.length + 32
            var prevTail = ByteArray(0)
            var totalRead = 0L

            val markerAtStartOrNewline = Regex("""(?:^|\n)${Regex.escape(marker)}\d+\r?\n""")
            val markerAfterNewline = Regex("""\n${Regex.escape(marker)}\d+\r?\n""")

            while (true) {
                val n = try {
                    input.read(buf)
                } catch (e: IOException) {
                    val snapshot = tailRing.toUtf8String()
                    if (isStreamClosedException(e) && hasShellMarker(snapshot, marker)) {
                        break
                    }
                    throw e
                }
                if (n < 0) break
                if (n == 0) continue

                tailRing.append(buf, 0, n)

                // 仅拼接上次重叠尾部 + 本次新块进行增量匹配（至多 overlapLimit + 4096 字节）
                val scanBytes = ByteArray(prevTail.size + n)
                System.arraycopy(prevTail, 0, scanBytes, 0, prevTail.size)
                System.arraycopy(buf, 0, scanBytes, prevTail.size, n)
                val scanStr = String(scanBytes, Charsets.UTF_8)
                val matcher = if (totalRead == 0L) markerAtStartOrNewline else markerAfterNewline
                totalRead += n

                if (matcher.containsMatchIn(scanStr)) {
                    break
                }

                val keepLen = minOf(overlapLimit, scanBytes.size)
                prevTail = scanBytes.copyOfRange(scanBytes.size - keepLen, scanBytes.size)
            }

            val content = tailRing.toUtf8String()
            return if (tailRing.wasTruncated) {
                "[输出已截断，仅保留最后 ${tailRing.size} 字节]\n$content"
            } else {
                content
            }
        }

        private class BoundedTailBuffer(private val capacity: Int) {
            private val ring = ByteArray(capacity)
            private var writePos = 0
            var size: Int = 0
                private set
            var wasTruncated: Boolean = false
                private set

            fun append(src: ByteArray, offset: Int, len: Int) {
                if (len <= 0) return
                var srcOff = offset
                var remaining = len
                if (remaining >= capacity) {
                    wasTruncated = true
                    srcOff += (remaining - capacity)
                    System.arraycopy(src, srcOff, ring, 0, capacity)
                    writePos = 0
                    size = capacity
                    return
                }
                if (size + remaining > capacity) {
                    wasTruncated = true
                }
                val firstPart = minOf(remaining, capacity - writePos)
                System.arraycopy(src, srcOff, ring, writePos, firstPart)
                writePos = (writePos + firstPart) % capacity
                val secondPart = remaining - firstPart
                if (secondPart > 0) {
                    System.arraycopy(src, srcOff + firstPart, ring, 0, secondPart)
                    writePos = secondPart
                }
                size = minOf(capacity, size + remaining)
            }

            fun toUtf8String(): String {
                if (size == 0) return ""
                if (!wasTruncated) {
                    return String(ring, 0, size, Charsets.UTF_8)
                }
                val ordered = ByteArray(size)
                val firstLen = capacity - writePos
                System.arraycopy(ring, writePos, ordered, 0, firstLen)
                if (writePos > 0) {
                    System.arraycopy(ring, 0, ordered, firstLen, writePos)
                }
                return String(ordered, Charsets.UTF_8)
            }
        }

        internal fun parseMarkedShellResult(raw: String, marker: String): LocalShellResult {
            val normalized = raw.replace("\r\n", "\n")
            val lines = normalized.lines()
            val rcIdx = lines.indexOfLast { it.trim().startsWith(marker) }
            if (rcIdx < 0) {
                throw IOException("ADB shell 输出缺少完整退出码帧（可能发生提前 exit 或中途断流）")
            }
            val rcStr = lines[rcIdx].trim().removePrefix(marker)
            val rc = rcStr.toIntOrNull()
                ?: throw IOException("ADB shell 退出码帧格式损坏: '$rcStr'")
            val body = lines.subList(0, rcIdx).joinToString("\n").trim()
            return LocalShellResult(rc, body)
        }

        private fun hasShellMarker(raw: String, marker: String): Boolean =
            Regex("""(?:^|\n)${Regex.escape(marker)}\d+\r?(?:\n|$)""").containsMatchIn(raw)

        private fun isStreamClosedException(e: IOException): Boolean =
            e.message?.contains("Stream closed", ignoreCase = true) == true

        private fun createFreshManager(identity: AdbIdentityMaterial): AbsAdbConnectionManager {
            return object : AbsAdbConnectionManager() {
                init {
                    api = Build.VERSION.SDK_INT.coerceAtLeast(30)
                }

                override fun getPrivateKey(): PrivateKey = identity.privateKey
                override fun getCertificate(): Certificate = identity.certificate
                override fun getDeviceName(): String = "L6Helper"
            }
        }
    }
}

/**
 * 车机本机无线调试 TLS ADB Shell 引擎：
 * 1. 通过 RootService 开启无线调试（adb_enabled=1 / adb_wifi_enabled=1 / persist.adb.tls_server.enable=1）；
 * 2. 发现经 A_STLS 实时确认的随机 TLS 端口（service.adb.tls.port + /proc/net/tcp{,6}）；
 * 3. 加载或生成持久 RSA-2048 密钥 + 同源 X.509 证书；
 * 4. 每次连接均创建全新底层连接实例连接 127.0.0.1:<tls_port>；未授权时经 RootService 原子写入 adb_keys 并重启 adbd 重连；
 * 5. 发送 `root:` 提权后关闭旧连接并等待 3000ms，进入最多 5 次重新发现端口 + 全新实例重连 + `id -u == 0` 校验循环；
 *    若 5 次重连仍失败则执行一次受控 adb_keys 重新注入 + 重启 adbd 兜底；
 * 6. 若本机 TLS 通道临时异常，明确记录底层错误并允许受控白名单操作降级到 RootService 执行。
 */
class LocalTlsAdbShellEngine(
    private val rootBootstrapper: () -> RootServiceResponse,
    private val rootBridge: RootServiceBridge,
    private val pubKeyLineProvider: () -> String,
    private val hasPersistentKeyProvider: () -> Boolean,
    private val transportFactory: () -> LocalAdbTransport,
    private val discoverTlsPort: (timeoutMs: Long) -> Int?,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val log: (String) -> Unit = {}
) {
    constructor(
        context: Context,
        rootBridge: RootServiceBridge,
        keyStore: AdbKeyMaterialStore,
        rootBootstrapper: () -> RootServiceResponse,
        log: (String) -> Unit = {}
    ) : this(
        rootBootstrapper = rootBootstrapper,
        rootBridge = rootBridge,
        pubKeyLineProvider = { keyStore.loadOrGenerate().adbPubKeyLine },
        hasPersistentKeyProvider = { keyStore.hasPersistentKey() },
        transportFactory = { LibAdbTlsTransport(keyStore) },
        discoverTlsPort = { timeoutMs ->
            TlsPortDiscovery.discoverWithPolling(
                rootBridge = rootBridge,
                timeoutMs = timeoutMs,
                log = log
            )
        },
        log = log
    )

    @Volatile
    private var activeTransport: LocalAdbTransport? = null

    @Volatile
    private var currentStatus = LocalAdbShellStatus(hasPersistentKey = hasPersistentKeyProvider())

    fun status(): LocalAdbShellStatus = currentStatus

    private fun requireAuthStillValid(checkAuthStillValid: () -> Boolean, action: String) {
        if (!checkAuthStillValid()) {
            throw AuthRevokedException("配对凭证已撤销，已停止$action")
        }
    }

    @Synchronized
    fun ensureConnected(checkAuthStillValid: () -> Boolean = { true }): LocalAdbShellStatus {
        logInfo("========================================")
        logInfo("[本机ADB] 开始初始化/校验本机无线调试 ADB Shell ...")

        requireAuthStillValid(checkAuthStillValid, "初始化本机 ADB")

        // 1. 确保 RootService 在线
        updateStatus { it.copy(stage = "检查 RootService", lastError = null) }
        val rootPing = rootBootstrapper()
        if (!rootPing.ok) {
            val err = rootPing.error ?: "RootService 未连接"
            logWarn("[本机ADB] ❌ RootService 不可用: $err")
            return updateStatus {
                it.copy(
                    rootServiceState = RootServiceState.ERROR,
                    rootServiceUid = null,
                    adbConnected = false,
                    stage = "RootService 失败",
                    lastError = err
                )
            }
        }
        val rootUid = rootPing.data["uid"]?.toIntOrNull() ?: 0
        updateStatus {
            it.copy(
                rootServiceState = RootServiceState.CONNECTED,
                rootServiceUid = rootUid
            )
        }

        // 若已有健康 uid=0 连接，直接验证并复用
        val existing = activeTransport
        if (existing != null && existing.isConnected()) {
            val (quickUid, _) = readShellUid(existing)
            if (quickUid == 0) {
                logInfo("[本机ADB] ✅ 复用现有本机 ADB Shell (port=${currentStatus.tlsPort}, uid=0)")
                return updateStatus {
                    it.copy(
                        adbConnected = true,
                        adbShellUid = 0,
                        hasPersistentKey = hasPersistentKeyProvider(),
                        stage = "已连接 (uid=0)",
                        lastError = null
                    )
                }
            }
            discardActiveTransport()
        }

        // 2. 开启本机无线调试
        requireAuthStillValid(checkAuthStillValid, "开启无线调试")
        updateStatus { it.copy(stage = "开启无线调试") }
        val enRes = rootBridge.enableWirelessAdb()
        if (!enRes.ok) {
            logWarn("[本机ADB] ⚠️ 开启无线调试返回非零: ${enRes.output} ${enRes.error.orEmpty()}")
        } else {
            logInfo("[本机ADB] 已开启无线调试: ${enRes.output}")
        }

        // 3. 确保 RSA-2048 持久密钥
        val pubKeyLine = try {
            pubKeyLineProvider()
        } catch (e: Exception) {
            val err = "生成持久 RSA-2048 密钥失败: ${formatError(e)}"
            logWarn("[本机ADB] ❌ $err")
            return updateStatus { it.copy(stage = "密钥生成失败", lastError = err) }
        }
        updateStatus { it.copy(hasPersistentKey = hasPersistentKeyProvider()) }

        // 4. 发现经 A_STLS 确认的随机 TLS 端口
        updateStatus { it.copy(stage = "发现 TLS 端口") }
        var tlsPort = discoverTlsPort(12_000L)
        if (tlsPort == null) {
            val err = "未发现活跃的 adbd 无线调试 TLS 端口（A_STLS 探测超时）"
            logWarn("[本机ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    tlsPort = null,
                    stage = "未发现 TLS 端口",
                    lastError = err
                )
            }
        }
        updateStatus { it.copy(tlsPort = tlsPort, stage = "连接 TLS:$tlsPort") }

        // 5. 首次使用全新连接实例连接 127.0.0.1:<tls_port>
        var lastDetailError: String? = null
        var (connected, firstErr) = connectFresh(tlsPort)
        if (!connected) lastDetailError = firstErr

        // 6. 未授权/连接失败 -> 注入 adb_keys 并重启 adbd 后重新发现活跃端口并用全新实例重连
        if (!connected) {
            logInfo("[本机ADB] 首次 TLS 连接未通过 (${firstErr ?: "未授权"})，经 RootService 原子写入 /data/misc/adb/adb_keys ...")
            val (reconnectedPort, reconnectErr) = injectKeyRestartAndReconnect(pubKeyLine, tlsPort, checkAuthStillValid)
            if (reconnectedPort != null) {
                tlsPort = reconnectedPort
                connected = true
                lastDetailError = null
            } else {
                lastDetailError = reconnectErr
                connected = false
            }
        }

        if (!connected) {
            discardActiveTransport()
            val err = "TLS 连接失败 (port=$tlsPort): ${lastDetailError ?: "认证未通过"}"
            logWarn("[本机ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    adbShellUid = null,
                    stage = "连接失败",
                    lastError = err
                )
            }
        }

        // 7. 检查当前 Shell UID，若非 0 则发送 root: 提权并走健壮重连循环
        val initialTransport = activeTransport
        var (shellUid, uidErr) = if (initialTransport != null) readShellUid(initialTransport) else (null to "连接句柄为空")

        // 读取 uid 异常（例如 libadb 对端关闭竞态导致 Stream closed）不等于“非 root”：
        // 先尝试全新 TLS 连接重读，禁止把它误判成未提权而去发 root:/重注 adb_keys/杀 adbd。
        var preRootReconnectAttempt = 0
        while (shellUid == null && preRootReconnectAttempt < PRE_ROOT_READ_RETRIES) {
            preRootReconnectAttempt++
            logWarn("[本机ADB] ⚠️ 读取 shell uid 失败 (${uidErr ?: "未知异常"})，第 $preRootReconnectAttempt 次全新 TLS 重连校验 ...")
            discardActiveTransport()
            safeSleep(PRE_ROOT_RETRY_INTERVAL_MS)
            val (ok, connErr) = connectFresh(tlsPort)
            if (!ok || activeTransport == null) {
                uidErr = connErr ?: "TLS 重连失败"
                break
            }
            val pair = readShellUid(activeTransport!!)
            shellUid = pair.first
            uidErr = pair.second
            if (shellUid == null) {
                discardActiveTransport()
            }
        }
        if (shellUid == null) {
            discardActiveTransport()
            val err = "本机 ADB Shell 读取失败 (port=$tlsPort): ${uidErr ?: "未知错误"}"
            logWarn("[本机ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    tlsPort = tlsPort,
                    adbShellUid = null,
                    stage = "Shell 读取失败",
                    lastError = err
                )
            }
        }

        if (shellUid != 0) {
            requireAuthStillValid(checkAuthStillValid, "ADB root 提权")
            logInfo("[本机ADB] 当前 ADB Shell uid=${shellUid ?: "未知"} (${uidErr ?: "非root"})，发送 root: 请求提权 ...")
            updateStatus { it.copy(stage = "发送 root: 提权") }
            val rootReply = try {
                activeTransport?.requestRoot() ?: ""
            } catch (e: Exception) {
                logInfo("[本机ADB] root: 流结束/异常（adbd 正在重启）: ${formatError(e)}")
                ""
            }
            logInfo("[本机ADB] root: 响应: ${rootReply.ifBlank { "(restarting)" }}")

            if (rootReply.contains("already running as root", ignoreCase = true)) {
                // 重新建连并确认 id -u == 0
                discardActiveTransport()
                val (ok, err) = connectFresh(tlsPort)
                if (ok && activeTransport != null) {
                    val pair = readShellUid(activeTransport!!)
                    shellUid = pair.first
                    uidErr = pair.second
                } else {
                    shellUid = null
                    uidErr = err
                }
            } else {
                // 强制关闭旧连接并等待 3000ms 让 adbd 重启完成
                discardActiveTransport()
                safeSleep(POST_ROOT_WAIT_MS)

                val retryOutcome = reconnectAfterRootWithRetries(tlsPort)
                tlsPort = retryOutcome.port
                shellUid = retryOutcome.verifiedUid
                lastDetailError = retryOutcome.lastError

                // 若 5 次重连仍失败，走一次受控兜底：重确认 adb_keys -> kill -9 adbd -> 3s -> 重新发现(15s) -> 全新重连校验 uid=0
                if (shellUid != 0) {
                    logWarn("[本机ADB] root 后 5 次重连未确认 uid=0 (${lastDetailError ?: "未知原因"})，执行受控 adb_keys 重注与 adbd 重启兜底 ...")
                    val (fallbackPort, fallbackErr) = injectKeyRestartAndReconnect(pubKeyLine, tlsPort, checkAuthStillValid)
                    if (fallbackPort != null && activeTransport != null) {
                        tlsPort = fallbackPort
                        val (fbUid, fbUidErr) = readShellUid(activeTransport!!)
                        shellUid = fbUid
                        lastDetailError = fbUidErr
                    } else {
                        shellUid = null
                        lastDetailError = fallbackErr ?: lastDetailError
                    }
                }
            }
        }

        if (activeTransport == null || !activeTransport!!.isConnected() || shellUid != 0) {
            discardActiveTransport()
            val detail = lastDetailError ?: uidErr ?: "未确认 uid=0 (actual=${shellUid ?: "null"})"
            val err = "ADB root 提权后重连失败 (port=$tlsPort): $detail"
            logWarn("[本机ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    tlsPort = tlsPort,
                    adbShellUid = shellUid,
                    stage = "提权后失联",
                    lastError = err
                )
            }
        }

        logInfo("[本机ADB] ✅ 本机 ADB Shell 已就绪：127.0.0.1:$tlsPort (TLS) | uid=$shellUid")
        return updateStatus {
            it.copy(
                adbConnected = true,
                tlsPort = tlsPort,
                hasPersistentKey = hasPersistentKeyProvider(),
                adbShellUid = shellUid,
                stage = "已连接 (uid=0)",
                lastError = null
            )
        }
    }

    private data class RootRetryOutcome(
        val port: Int,
        val verifiedUid: Int?,
        val lastError: String?
    )

    private fun reconnectAfterRootWithRetries(initialPort: Int): RootRetryOutcome {
        var port = initialPort
        var lastError: String? = null
        for (attempt in 1..POST_ROOT_MAX_RETRIES) {
            updateStatus { it.copy(stage = "root 后重连 ($attempt/$POST_ROOT_MAX_RETRIES)") }
            // 每次优先通过 A_STLS 实时发现当前活跃 TLS 端口（前 3 次或上次失败时都主动重扫）
            val discovered = discoverTlsPort(10_000L)
            if (discovered != null) {
                if (discovered != port) {
                    logInfo("[本机ADB] root 后检测到 TLS 端口变更: $port → $discovered")
                }
                port = discovered
                updateStatus { it.copy(tlsPort = port) }
            } else {
                lastError = "第 $attempt 次未发现活跃 TLS 端口 (A_STLS 超时)"
                logWarn("[本机ADB] $lastError")
                if (attempt < POST_ROOT_MAX_RETRIES) safeSleep(POST_ROOT_RETRY_INTERVAL_MS)
                continue
            }

            val (ok, connErr) = connectFresh(port)
            if (!ok || activeTransport == null) {
                lastError = "第 $attempt 次 TLS 握手失败 (port=$port): ${connErr ?: "connect 返回 false"}"
                logWarn("[本机ADB] $lastError")
                discardActiveTransport()
                if (attempt < POST_ROOT_MAX_RETRIES) safeSleep(POST_ROOT_RETRY_INTERVAL_MS)
                continue
            }

            val (uid, uidErr) = readShellUid(activeTransport!!)
            if (uid == 0) {
                logInfo("[本机ADB] ✅ root 后第 $attempt 次重连校验通过: port=$port, uid=0")
                return RootRetryOutcome(port = port, verifiedUid = 0, lastError = null)
            }

            lastError = "第 $attempt 次 id -u 校验未通过 (port=$port, uid=${uid ?: "null"}): ${uidErr ?: "非 uid=0"}"
            logWarn("[本机ADB] $lastError")
            discardActiveTransport()
            if (attempt < POST_ROOT_MAX_RETRIES) safeSleep(POST_ROOT_RETRY_INTERVAL_MS)
        }
        return RootRetryOutcome(port = port, verifiedUid = null, lastError = lastError)
    }

    private fun injectKeyRestartAndReconnect(
        pubKeyLine: String,
        fallbackPort: Int,
        checkAuthStillValid: () -> Boolean = { true }
    ): Pair<Int?, String?> {
        discardActiveTransport()
        requireAuthStillValid(checkAuthStillValid, "注入 adb_keys")
        updateStatus { it.copy(stage = "注入 adb_keys") }
        val injectRes = rootBridge.injectAdbKey(pubKeyLine)
        if (!injectRes.ok) {
            val err = "注入 adb_keys 失败: ${injectRes.error ?: injectRes.output}"
            logWarn("[本机ADB] ❌ $err")
            updateStatus { it.copy(adbKeysState = AdbKeysState.FAILED) }
            return null to err
        }
        requireAuthStillValid(checkAuthStillValid, "重启 adbd")
        updateStatus { it.copy(adbKeysState = AdbKeysState.INJECTED, stage = "重启 adbd") }
        logInfo("[本机ADB] ✅ ${injectRes.output}，正在重启 adbd 加载公钥 ...")
        rootBridge.restartAdbd()
        safeSleep(POST_RESTART_WAIT_MS)

        val rediscovered = discoverTlsPort(15_000L)
        if (rediscovered == null) {
            val err = "重启 adbd 后未发现活跃 TLS 端口（原端口=$fallbackPort）"
            logWarn("[本机ADB] ❌ $err")
            return null to err
        }
        logInfo("[本机ADB] 重启 adbd 后确认活跃 TLS 端口: $rediscovered")
        updateStatus { it.copy(tlsPort = rediscovered, stage = "重连 TLS:$rediscovered") }
        val (ok, connErr) = connectFresh(rediscovered)
        return if (ok) {
            rediscovered to null
        } else {
            discardActiveTransport()
            null to (connErr ?: "重连 TLS:$rediscovered 失败")
        }
    }

    private fun connectFresh(port: Int): Pair<Boolean, String?> {
        discardActiveTransport()
        val fresh = transportFactory()
        return try {
            logInfo("[本机ADB] 使用全新 TLS 实例连接 127.0.0.1:$port ...")
            val ok = fresh.connect("127.0.0.1", port, LocalAdbTransport.DEFAULT_CONNECT_TIMEOUT_MS)
            if (ok) {
                activeTransport = fresh
                true to null
            } else {
                fresh.disconnect()
                false to "TLS 认证被拒绝或连接返回 false"
            }
        } catch (e: Exception) {
            try {
                fresh.disconnect()
            } catch (_: Exception) {
            }
            val msg = formatError(e)
            logWarn("[本机ADB] 连接 127.0.0.1:$port 异常: $msg")
            false to msg
        }
    }

    private fun discardActiveTransport() {
        val current = activeTransport
        activeTransport = null
        updateStatus { it.copy(adbConnected = false, adbShellUid = null) }
        if (current != null) {
            try {
                current.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun readShellUid(transport: LocalAdbTransport): Pair<Int?, String?> {
        return try {
            val res = transport.shell("id -u", LocalAdbTransport.DEFAULT_SHELL_TIMEOUT_MS)
            val parsed = parseShellUid(res.output)
            logInfo("[本机ADB] id -u 校验: rc=${res.exitCode}, raw='${res.output.take(80)}', parsed=$parsed")
            if (res.exitCode == 0 && parsed != null) {
                parsed to null
            } else {
                null to "id -u 输出异常 (rc=${res.exitCode}, out='${res.output.take(60)}')"
            }
        } catch (e: Exception) {
            val msg = formatError(e)
            logWarn("[本机ADB] id -u 执行异常: $msg")
            null to "id -u 异常: $msg"
        }
    }

    /**
     * 通过本机 ADB Shell 执行受控命令，若 TLS 通道异常则立即销毁连接并记录精确错误，
     * 由调用方决定是否降级到受控白名单 RootService 执行。
     */
    @Synchronized
    fun runAdbShellIfConnected(
        command: String,
        timeoutMs: Long = LocalAdbTransport.DEFAULT_SHELL_TIMEOUT_MS,
        markDisconnectedOnTimeout: Boolean = true,
        checkAuthStillValid: () -> Boolean = { true }
    ): LocalShellResult? {
        val t = activeTransport ?: return null
        if (!t.isConnected()) {
            discardActiveTransport()
            return null
        }
        requireAuthStillValid(checkAuthStillValid, "授权")
        return try {
            t.shell(command, timeoutMs)
        } catch (e: Exception) {
            val err = "本机 ADB Shell 执行异常: ${formatError(e)}"
            val isTimeout = isTimeoutError(e)
            logWarn("[本机ADB] ⚠️ $err")
            discardActiveTransport()
            if (isTimeout && !markDisconnectedOnTimeout) {
                updateStatus { it.copy(stage = "安装超时待重连", lastError = err) }
            } else {
                updateStatus { it.copy(adbConnected = false, stage = "通道中断", lastError = err) }
            }
            null
        }
    }

    private fun isTimeoutError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is TimeoutException) return true
            if (cur.message?.contains("超时", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    fun listThirdPartyPackages(): Pair<List<CarPackageEntry>, String> {
        val adbRes = runAdbShellIfConnected("pm list packages -3 -U --user 0")
        if (adbRes != null && adbRes.exitCode == 0) {
            return parsePackageUidLines(adbRes.output) to "adb_shell"
        }
        val rootRes = rootBridge.listThirdPartyPackages()
        if (rootRes.ok) {
            return parsePackageUidLines(rootRes.output) to "root_service_fallback"
        }
        return emptyList<CarPackageEntry>() to "unavailable"
    }

    fun inspectOverlayMode(packageName: String): Pair<Boolean, String> {
        require(RootServiceProtocol.isValidPackageName(packageName)) { "非法包名" }
        val adbOp = runAdbShellIfConnected("appops get --user 0 $packageName SYSTEM_ALERT_WINDOW")
        val adbDump = if (adbOp != null && adbOp.exitCode == 0) {
            runAdbShellIfConnected("dumpsys package $packageName")
        } else null
        if (adbOp != null && adbOp.exitCode == 0 && adbDump != null) {
            val declares = adbDump.output.contains("android.permission.SYSTEM_ALERT_WINDOW")
            val mode = parseAppOpsMode(adbOp.output) ?: "unknown"
            return declares to mode
        }
        val rootRes = rootBridge.inspectOverlay(packageName)
        val declares = rootRes.data["declaresOverlay"] == "true"
        val mode = parseAppOpsMode(rootRes.data["appops"] ?: rootRes.output) ?: "unknown"
        return declares to mode
    }

    fun setOverlay(
        packageName: String,
        mode: String,
        checkAuthStillValid: () -> Boolean = { true }
    ): OverlaySetOutcome {
        require(RootServiceProtocol.isValidPackageName(packageName)) { "非法包名: $packageName" }
        require(RootServiceProtocol.isValidOverlayMode(mode)) { "仅支持 allow 或 default" }

        val userCheck = runAdbShellIfConnected("am get-current-user")
        if (userCheck != null && userCheck.exitCode == 0) {
            val currentUser = userCheck.output.trim()
            if (currentUser != "0") {
                return OverlaySetOutcome(
                    ok = false,
                    packageName = packageName,
                    beforeMode = "unknown",
                    afterMode = "unknown",
                    verified = false,
                    via = "adb_shell",
                    message = "当前车机用户为 $currentUser，仅允许操作用户 0"
                )
            }
            val beforeRaw = runAdbShellIfConnected("appops get --user 0 $packageName SYSTEM_ALERT_WINDOW")?.output.orEmpty()
            val beforeMode = parseAppOpsMode(beforeRaw) ?: "unknown"
            val setRes = runAdbShellIfConnected(
                "appops set --user 0 $packageName SYSTEM_ALERT_WINDOW $mode",
                checkAuthStillValid = checkAuthStillValid
            )
            if (setRes != null && setRes.exitCode == 0) {
                val afterRaw = runAdbShellIfConnected("appops get --user 0 $packageName SYSTEM_ALERT_WINDOW")?.output.orEmpty()
                val afterMode = parseAppOpsMode(afterRaw) ?: "unknown"
                val verified = afterMode == mode
                return OverlaySetOutcome(
                    ok = verified,
                    packageName = packageName,
                    beforeMode = beforeMode,
                    afterMode = afterMode,
                    verified = verified,
                    via = "adb_shell",
                    message = if (verified) {
                        "已通过本机无线 ADB Shell 设置并回读确认 ($beforeMode → $afterMode)"
                    } else {
                        "命令已执行但回读为 $afterMode（预期 $mode）"
                    }
                )
            }
        }

        logInfo("[本机ADB] 本机 ADB TLS 不可用，降级走受控 RootService 执行悬浮窗设置 ($packageName -> $mode)")
        requireAuthStillValid(checkAuthStillValid, "悬浮窗设置")
        val rootRes = rootBridge.setOverlay(packageName, mode)
        val beforeMode = parseAppOpsMode(rootRes.data["beforeRaw"].orEmpty()) ?: "unknown"
        val afterMode = parseAppOpsMode(rootRes.data["afterRaw"].orEmpty()) ?: "unknown"
        val verified = rootRes.ok && afterMode == mode
        return OverlaySetOutcome(
            ok = verified,
            packageName = packageName,
            beforeMode = beforeMode,
            afterMode = afterMode,
            verified = verified,
            via = "root_service_fallback",
            message = if (verified) {
                "已通过受控 RootService 兜底设置并回读确认 ($beforeMode → $afterMode)"
            } else {
                rootRes.error ?: "设置失败或回读不一致 ($afterMode != $mode)"
            }
        )
    }

    fun grantPermission(packageName: String, permission: String, checkAuthStillValid: () -> Boolean = { true }): PermissionGrantOutcome {
        require(RootServiceProtocol.isValidPackageName(packageName)) { "非法包名: $packageName" }
        require(RootServiceProtocol.isValidPermissionName(permission)) { "非法权限名: $permission" }

        val userCheck = runAdbShellIfConnected("am get-current-user")
        if (userCheck != null && userCheck.exitCode == 0) {
            val currentUser = userCheck.output.trim()
            if (currentUser != "0") {
                return PermissionGrantOutcome(
                    ok = false,
                    packageName = packageName,
                    permission = permission,
                    granted = false,
                    via = "adb_shell",
                    message = "当前车机用户为 $currentUser，仅允许操作用户 0"
                )
            }
            val grantRes = runAdbShellIfConnected("pm grant --user 0 $packageName $permission", checkAuthStillValid = checkAuthStillValid)
            if (grantRes != null) {
                val dumpRes = runAdbShellIfConnected("dumpsys package $packageName")
                val granted = dumpRes != null && dumpRes.exitCode == 0 && GrantSafety.granted(dumpRes.output, permission)
                val ok = grantRes.exitCode == 0 && granted
                return PermissionGrantOutcome(
                    ok = ok,
                    packageName = packageName,
                    permission = permission,
                    granted = granted,
                    via = "adb_shell",
                    message = if (ok) "已通过本机无线 ADB Shell 授权并回读确认" else "授权未生效: ${grantRes.output}"
                )
            }
        }

        logInfo("[本机ADB] 本机 ADB TLS 不可用，降级走受控 RootService 执行权限授予 ($packageName / $permission)")
        requireAuthStillValid(checkAuthStillValid, "授权")
        val rootRes = rootBridge.grantPermission(packageName, permission)
        val granted = rootRes.data["granted"] == "true"
        return PermissionGrantOutcome(
            ok = rootRes.ok && granted,
            packageName = packageName,
            permission = permission,
            granted = granted,
            via = "root_service_fallback",
            message = if (rootRes.ok && granted) "已通过受控 RootService 兜底授权并回读确认" else (rootRes.error ?: rootRes.output)
        )
    }

    fun installManagedApk(
        managedApkPath: String,
        expectedAuthEpoch: Long? = null,
        authEpochFilePath: String? = null,
        checkAuthStillValid: () -> Boolean = { true }
    ): PrivilegedOpResult {
        require(RootServiceProtocol.isValidManagedApkPath(managedApkPath)) { "APK 路径不在受控范围: $managedApkPath" }

        val fileName = managedApkPath.substringAfterLast('/')
        val tmpTarget = "/data/local/tmp/$fileName"
        val needsCopy = managedApkPath != tmpTarget

        // 阶段 1：检查本机 ADB 通道并执行前置复制（此阶段失败属于 NOT_DISPATCHED，允许安全回退 RootService）
        var adbReadyForInstall = false
        synchronized(this) {
            val t = activeTransport
            if (t != null && !t.isConnected()) discardActiveTransport()
            if (t != null && t === activeTransport) {
                if (needsCopy) {
                    val copyRes = runAdbShellIfConnected(
                        "cp \"$managedApkPath\" \"$tmpTarget\" && chmod 0644 \"$tmpTarget\"",
                        timeoutMs = 60_000L
                    )
                    if (copyRes != null && copyRes.exitCode == 0) {
                        adbReadyForInstall = true
                    } else {
                        logWarn("[本机ADB] 前置复制 APK 到 /data/local/tmp 未成功（NOT_DISPATCHED），准备清理并回退 RootService")
                        runAdbShellIfConnected("rm -f \"$tmpTarget\"", timeoutMs = 5_000L)
                    }
                } else {
                    adbReadyForInstall = true
                }
            }
        }

        // 阶段 2：通过本机 ADB Shell 派发 pm install（严禁在花括号内调用 exit $rc 跳过外层 marker！）
        if (adbReadyForInstall) {
            val installCmd = buildAdbInstallCommand(tmpTarget, needsCopy)
            val adbResultOrErr: Pair<LocalShellResult?, Exception?> = synchronized(this) {
                val t = activeTransport
                if (t == null || !t.isConnected()) {
                    discardActiveTransport()
                    return installViaRoot(managedApkPath, checkAuthStillValid, expectedAuthEpoch, authEpochFilePath)
                } else {
                    if (!checkAuthStillValid()) {
                        val cleaned = !needsCopy ||
                            runAdbShellIfConnected("rm -f \"$tmpTarget\"", timeoutMs = 5_000L)?.exitCode == 0
                        return revokedInstall(cleaned)
                    }
                    try {
                        t.shell(installCmd, LocalAdbTransport.DEFAULT_INSTALL_TIMEOUT_MS) to null
                    } catch (e: Exception) {
                        val err = "本机 ADB Shell 安装异常: ${formatError(e)}"
                        val isTimeout = isTimeoutError(e)
                        logWarn("[本机ADB] ⚠️ $err")
                        discardActiveTransport()
                        if (isTimeout) {
                            // 单条大包安装超时不把整个本机 ADB 通道标记为不可逆“通道中断”
                            updateStatus { it.copy(stage = "安装超时待重连", lastError = err) }
                        } else {
                            updateStatus { it.copy(adbConnected = false, stage = "通道中断", lastError = err) }
                        }
                        null to e
                    }
                }
            }

            val adbRes = adbResultOrErr.first
            val adbErr = adbResultOrErr.second
            if (adbRes == null) {
                // pm install 已派发但中途断流/超时（DISPATCHED_UNCERTAIN）：绝不允许二次回退 RootService 重复安装！
                val detail = adbErr?.let { formatError(it) } ?: "连接中断或超时"
                logWarn("[本机ADB] ⚠️ pm install 已派发但结果未确认（DISPATCHED_UNCERTAIN），禁止重复安装: $detail")
                return PrivilegedOpResult(
                    ok = false,
                    via = "adb_shell",
                    exitCode = -1,
                    output = "",
                    error = "安装命令已派发但中途断流或超时，结果未确认（为防止重复安装未重试），请在车机核实：$detail",
                    dispatched = true,
                    uncertain = true,
                    tmpCleanedUp = false
                )
            }

            val hasFailure = FAILURE_REGEX.containsMatchIn(adbRes.output)
            val hasSuccess = SUCCESS_REGEX.containsMatchIn(adbRes.output)
            val errorCode = InstallErrorTranslator.extractErrorCode(adbRes.output)
            var tmpCleaned = true
            if (needsCopy) {
                val verifyRm = runAdbShellIfConnected(
                    "if [ -e \"$tmpTarget\" ]; then rm -f \"$tmpTarget\"; fi; [ ! -e \"$tmpTarget\" ]",
                    timeoutMs = 5_000L
                )
                tmpCleaned = verifyRm?.exitCode == 0
            }

            return when {
                adbRes.exitCode == 0 && hasSuccess && !hasFailure -> {
                    PrivilegedOpResult(
                        ok = true,
                        via = "adb_shell",
                        exitCode = 0,
                        output = adbRes.output,
                        error = null,
                        dispatched = true,
                        uncertain = false,
                        installErrorCode = null,
                        tmpCleanedUp = tmpCleaned
                    )
                }
                adbRes.exitCode != 0 || hasFailure -> {
                    PrivilegedOpResult(
                        ok = false,
                        via = "adb_shell",
                        exitCode = adbRes.exitCode,
                        output = adbRes.output,
                        error = InstallErrorTranslator.explain(errorCode, adbRes.output, adbRes.exitCode),
                        dispatched = true,
                        uncertain = false,
                        installErrorCode = errorCode,
                        tmpCleanedUp = tmpCleaned
                    )
                }
                else -> {
                    PrivilegedOpResult(
                        ok = false,
                        via = "adb_shell",
                        exitCode = adbRes.exitCode,
                        output = adbRes.output,
                        error = "pm install 返回退出码 0 但缺少明确 Success/Failure 响应，结果未确认",
                        dispatched = true,
                        uncertain = true,
                        installErrorCode = null,
                        tmpCleanedUp = tmpCleaned
                    )
                }
            }
        }

        return installViaRoot(managedApkPath, checkAuthStillValid, expectedAuthEpoch, authEpochFilePath)
    }

    private fun revokedInstall(cleaned: Boolean) = PrivilegedOpResult(
        false, "not_dispatched", -1, "", error = "配对凭证已撤销，未派发安装",
        dispatched = false, tmpCleanedUp = cleaned
    )

    private fun installViaRoot(
        managedApkPath: String,
        checkAuthStillValid: () -> Boolean,
        expectedAuthEpoch: Long? = null,
        authEpochFilePath: String? = null
    ): PrivilegedOpResult {
        // 仅 NOT_DISPATCHED 允许安全降级走受控 RootService 执行 pm install
        logInfo("[本机ADB] 本机 ADB TLS 不可用（NOT_DISPATCHED），降级走受控 RootService 执行 pm install")
        if (!checkAuthStillValid()) return revokedInstall(true)
        val rootRes = if (expectedAuthEpoch != null && !authEpochFilePath.isNullOrBlank()) {
            rootBridge.installApk(managedApkPath, expectedAuthEpoch, authEpochFilePath)
        } else {
            rootBridge.installApk(managedApkPath)
        }
        val hasFailure = FAILURE_REGEX.containsMatchIn(rootRes.output)
        val hasSuccess = SUCCESS_REGEX.containsMatchIn(rootRes.output)
        val errorCode = InstallErrorTranslator.extractErrorCode(rootRes.output)
        val ok = rootRes.ok && rootRes.exitCode == 0 && hasSuccess && !hasFailure
        val uncertain = RootServiceProtocol.installUncertain(rootRes)
        val tmpCleaned = rootRes.data["tmpCleanedUp"]?.toBooleanStrictOrNull() ?: false
        return PrivilegedOpResult(
            ok = ok,
            via = "root_service_fallback",
            exitCode = rootRes.exitCode,
            output = rootRes.output,
            error = when {
                ok -> null
                uncertain -> "RootService 安装已派发，结果未确认，请在车机核实，勿重复安装"
                else -> rootRes.error ?: InstallErrorTranslator.explain(errorCode, rootRes.output, rootRes.exitCode)
            },
            dispatched = rootRes.data["dispatched"] != "false",
            uncertain = uncertain,
            mayStillBeRunning = uncertain,
            installErrorCode = if (ok) null else errorCode,
            tmpCleanedUp = tmpCleaned
        )
    }

    fun asPermissionCommandBridge(checkAuthStillValid: () -> Boolean = { true }): PermissionCommandBridge = object : PermissionCommandBridge {
        override fun getCurrentUser(): String? {
            val adb = runAdbShellIfConnected("am get-current-user")
            if (adb != null && adb.exitCode == 0) return adb.output.trim()
            val root = rootBridge.getDeviceInfo()
            return root.data["currentUser"]?.takeIf { root.ok && it.isNotBlank() }
        }

        override fun dumpPackage(packageName: String): String? {
            if (!RootServiceProtocol.isValidPackageName(packageName)) return null
            val adb = runAdbShellIfConnected("dumpsys package $packageName", timeoutMs = 15_000L)
            if (adb != null && adb.exitCode == 0) return adb.output
            val root = rootBridge.dumpPackage(packageName)
            return if (root.ok) root.output else null
        }

        override fun grantRuntimeOrSpecialPermission(packageName: String, permission: String): Pair<Boolean, String> {
            val outcome = grantPermission(packageName, permission, checkAuthStillValid)
            return (outcome.ok && outcome.granted) to outcome.message
        }

        override fun setAndVerifyAppOp(packageName: String, op: String, mode: String): Pair<Boolean, String> {
            if (!RootServiceProtocol.isValidPackageName(packageName) ||
                !RootServiceProtocol.isValidAppOp(op) ||
                !RootServiceProtocol.isValidOverlayMode(mode)
            ) {
                return false to "参数无效 ($op / $mode)"
            }
            val setRes = runAdbShellIfConnected("appops set --user 0 $packageName $op $mode", checkAuthStillValid = checkAuthStillValid)
            if (setRes != null && setRes.exitCode == 0) {
                val getRes = runAdbShellIfConnected("appops get --user 0 $packageName $op")
                val actual = parseAppOpsMode(getRes?.output.orEmpty(), op) ?: "unknown"
                val verified = actual == mode
                return verified to if (verified) {
                    "已通过本机 ADB Shell 设置 $op=$mode 并回读确认"
                } else {
                    "已执行 appops set $op，但回读为 $actual（预期 $mode）"
                }
            }
            requireAuthStillValid(checkAuthStillValid, "授权")
            val rootRes = rootBridge.setAppOp(packageName, op, mode)
            val actual = parseAppOpsMode(rootRes.data["afterRaw"].orEmpty(), op) ?: "unknown"
            val verified = rootRes.ok && actual == mode
            return verified to if (verified) {
                "已通过受控 RootService 兜底设置 $op=$mode 并回读确认"
            } else {
                rootRes.error ?: "appops $op 回读不一致 ($actual != $mode)"
            }
        }

        override fun addAndVerifyBatteryWhitelist(packageName: String): Pair<Boolean, String> {
            if (!RootServiceProtocol.isValidPackageName(packageName)) return false to "非法包名"
            val adbAdd = runAdbShellIfConnected("cmd deviceidle whitelist +$packageName || dumpsys deviceidle whitelist +$packageName", checkAuthStillValid = checkAuthStillValid)
            if (adbAdd != null && adbAdd.exitCode == 0) {
                val readback = runAdbShellIfConnected("dumpsys deviceidle whitelist")?.output.orEmpty()
                val verified = AppPermissionGrantEngine.isBatteryWhitelisted(readback, packageName)
                return verified to if (verified) {
                    "已加入电池优化白名单并回读确认"
                } else {
                    "执行加入电池白名单后回读未找到 $packageName"
                }
            }
            requireAuthStillValid(checkAuthStillValid, "授权")
            val rootAdd = rootBridge.addBatteryWhitelist(packageName)
            val rootList = rootBridge.getBatteryWhitelist()
            val verified = rootAdd.ok && AppPermissionGrantEngine.isBatteryWhitelisted(rootList.output, packageName)
            return verified to if (verified) {
                "已通过受控 RootService 加入电池优化白名单并回读确认"
            } else {
                rootAdd.error ?: "电池白名单加入或回读未通过"
            }
        }

        override fun getSecureSetting(key: String): String? {
            if (!RootServiceProtocol.isValidSecureSettingKey(key)) return null
            if (activeTransport != null) {
                val adb = runAdbShellIfConnected("settings --user 0 get secure $key") ?: return null
                return adb.output.trim().takeIf { adb.exitCode == 0 }
            }
            val root = rootBridge.getSecureSetting(key)
            return if (root.ok) root.output.trim() else null
        }

        override fun putSecureSetting(key: String, value: String): Boolean {
            if (!RootServiceProtocol.isValidSecureSettingKey(key) ||
                !RootServiceProtocol.isValidSecureSettingValue(key, value)
            ) {
                return false
            }
            if (activeTransport != null) {
                return runAdbShellIfConnected("settings --user 0 put secure $key '$value'", checkAuthStillValid = checkAuthStillValid)?.exitCode == 0
            }
            requireAuthStillValid(checkAuthStillValid, "授权")
            return rootBridge.putSecureSetting(key, value).ok
        }
    }

    private fun safeSleep(ms: Long) {
        try {
            sleepFn(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun updateStatus(transform: (LocalAdbShellStatus) -> LocalAdbShellStatus): LocalAdbShellStatus {
        val next = transform(currentStatus)
        currentStatus = next
        return next
    }

    private fun logInfo(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
        }
        log(msg)
    }

    private fun logWarn(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {
        }
        log(msg)
    }

    private fun formatError(e: Throwable): String {
        val cls = e.javaClass.simpleName
        val msg = e.message?.trim().orEmpty()
        return if (msg.isEmpty()) cls else "$cls: $msg"
    }

    companion object {
        const val TAG = "L6HelperAdb"
        const val POST_ROOT_WAIT_MS = 3_000L
        const val POST_RESTART_WAIT_MS = 3_000L
        const val POST_ROOT_MAX_RETRIES = 5
        const val POST_ROOT_RETRY_INTERVAL_MS = 1_000L
        private const val PRE_ROOT_READ_RETRIES = 2
        private const val PRE_ROOT_RETRY_INTERVAL_MS = 500L

        private val ANSI_CSI = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
        private val PURE_DIGITS = Regex("""^\d+$""")
        private val PKG_UID_REGEX = Regex("""package:([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+)\s+uid:(\d+)""")
        private val FAILURE_REGEX = Regex("""(?im)(^|\s)Failure\b""")
        private val SUCCESS_REGEX = Regex("""(?im)^\s*Success\s*$""")

        internal fun buildAdbInstallCommand(tmpTarget: String, removeAfter: Boolean): String {
            return if (removeAfter) {
                "a=in; b=stall; /system/bin/pm \${a}\${b} --user 0 -r -t -g \"$tmpTarget\" 2>&1; __pm_rc=\$?; rm -f \"$tmpTarget\"; (exit \$__pm_rc)"
            } else {
                "a=in; b=stall; /system/bin/pm \${a}\${b} --user 0 -r -t -g \"$tmpTarget\" 2>&1"
            }
        }

        fun parseShellUid(raw: String): Int? {
            val clean = ANSI_CSI.replace(raw, "").replace("\r\n", "\n").replace('\r', '\n')
            val exactLine = clean.lineSequence()
                .map { it.trim() }
                .filter { PURE_DIGITS.matches(it) }
                .lastOrNull()
            return exactLine?.toIntOrNull()
        }

        fun parsePackageUidLines(raw: String): List<CarPackageEntry> {
            return raw.lineSequence().mapNotNull { line ->
                val m = PKG_UID_REGEX.matchEntire(line.trim()) ?: return@mapNotNull null
                CarPackageEntry(m.groupValues[1], m.groupValues[2].toInt())
            }.distinct().sortedBy { it.packageName.lowercase() }.toList()
        }

        fun parseAppOpsMode(raw: String, opName: String = "SYSTEM_ALERT_WINDOW"): String? {
            val trimmed = raw.trim()
            val regex = Regex("""(?m)^\s*(?:Uid mode:\s*)?${Regex.escape(opName)}:\s*([a-z_]+)(?=;|\s|$)""")
            val modes = regex.findAll(trimmed).map { it.groupValues[1] }.distinct().toList()
            return modes.singleOrNull() ?: when {
                trimmed == "No operations." || trimmed.startsWith("No operations.\n") -> "default"
                else -> null
            }
        }
    }
}
