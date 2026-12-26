package com.flymeauto.carhelper.adb

import android.content.Context
import android.os.Build
import com.flymeauto.carhelper.root.LocalShellResult
import com.flymeauto.carhelper.root.RootServiceBridge
import com.flymeauto.carhelper.root.RootServiceProtocol
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.ByteArrayOutputStream
import java.security.PrivateKey
import java.security.cert.Certificate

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

data class EvccAdbStatus(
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

data class PrivilegedOpResult(
    val ok: Boolean,
    val via: String, // "adb_shell" or "root_service_fallback"
    val exitCode: Int,
    val output: String,
    val error: String? = null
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
    fun connect(host: String, port: Int): Boolean
    fun shell(command: String): LocalShellResult
    fun requestRoot(): String
    fun disconnect()
}

class LibAdbTlsTransport(
    private val keyStore: AdbKeyMaterialStore
) : LocalAdbTransport {

    private val manager = object : AbsAdbConnectionManager() {
        init {
            api = Build.VERSION.SDK_INT.coerceAtLeast(30)
        }

        override fun getPrivateKey(): PrivateKey = keyStore.loadOrGenerate().privateKey
        override fun getCertificate(): Certificate = keyStore.loadOrGenerate().certificate
        override fun getDeviceName(): String = "L6Helper"
    }

    override fun isConnected(): Boolean = manager.isConnected

    override fun connect(host: String, port: Int): Boolean {
        return manager.connect(host, port)
    }

    override fun shell(command: String): LocalShellResult {
        val marker = "__l6rc_"
        val wrapped = "$command 2>&1; echo ${marker}\$?"
        val raw = manager.openStream("shell:$wrapped").use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            stream.openInputStream().use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8")
        }
        val lines = raw.replace("\r\n", "\n").lines()
        val rcIdx = lines.indexOfLast { it.trim().startsWith(marker) }
        return if (rcIdx >= 0) {
            val rc = lines[rcIdx].trim().removePrefix(marker).toIntOrNull() ?: 0
            val body = lines.subList(0, rcIdx).joinToString("\n").trim()
            LocalShellResult(rc, body)
        } else {
            LocalShellResult(0, raw.trim())
        }
    }

    override fun requestRoot(): String {
        return manager.openStream("root:").use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            stream.openInputStream().use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8").trim()
        }
    }

    override fun disconnect() {
        try {
            manager.disconnect()
        } catch (_: Exception) {
        }
    }
}

/**
 * EVCC 式本机 ADB Shell 引擎：
 * 1. 通过 RootService 开启无线调试（adb_enabled=1 / adb_wifi_enabled=1 / persist.adb.tls_server.enable=1）；
 * 2. 发现随机 TLS 端口（service.adb.tls.port + /proc/net/tcp{,6} + A_STLS 探测）；
 * 3. 加载或生成持久 RSA-2048 密钥 + 自签 X.509 证书；
 * 4. 连接 127.0.0.1:<tls_port>；未授权时经 RootService 原子写入 /data/misc/adb/adb_keys 并重启 adbd 重连；
 * 5. 发送 `root:` 提权并重连验证 `id -u == 0`；
 * 6. 若本机 TLS 通道临时异常，明确报错并允许核心白名单操作降级到受控 RootService 执行。
 */
class EvccAdbShellEngine(
    private val rootBootstrapper: () -> com.flymeauto.carhelper.root.RootServiceResponse,
    private val rootBridge: RootServiceBridge,
    private val pubKeyLineProvider: () -> String,
    private val hasPersistentKeyProvider: () -> Boolean,
    private val transport: LocalAdbTransport,
    private val discoverTlsPort: (timeoutMs: Long) -> Int?,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val log: (String) -> Unit = {}
) {
    constructor(
        context: Context,
        rootBridge: RootServiceBridge,
        keyStore: AdbKeyMaterialStore,
        rootBootstrapper: () -> com.flymeauto.carhelper.root.RootServiceResponse,
        log: (String) -> Unit = {}
    ) : this(
        rootBootstrapper = rootBootstrapper,
        rootBridge = rootBridge,
        pubKeyLineProvider = { keyStore.loadOrGenerate().adbPubKeyLine },
        hasPersistentKeyProvider = { keyStore.hasPersistentKey() },
        transport = LibAdbTlsTransport(keyStore),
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
    private var currentStatus = EvccAdbStatus(hasPersistentKey = hasPersistentKeyProvider())

    fun status(): EvccAdbStatus = currentStatus

    @Synchronized
    fun ensureConnected(): EvccAdbStatus {
        log("========================================")
        log("[EVCC-ADB] 开始初始化/校验本机无线调试 ADB Shell ...")

        // 1. 确保 RootService 在线
        updateStatus { it.copy(stage = "检查 RootService", lastError = null) }
        val rootPing = rootBootstrapper()
        if (!rootPing.ok) {
            val err = rootPing.error ?: "RootService 未连接"
            log("[EVCC-ADB] ❌ RootService 不可用: $err")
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

        // 若已有健康 uid=0 连接，直接复用验证
        if (transport.isConnected()) {
            val quickUid = readShellUidSafe()
            if (quickUid == 0) {
                log("[EVCC-ADB] ✅ 复用现有本机 ADB Shell (port=${currentStatus.tlsPort}, uid=0)")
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
            transport.disconnect()
        }

        // 2. 开启本机无线调试
        updateStatus { it.copy(stage = "开启无线调试") }
        val enRes = rootBridge.enableWirelessAdb()
        if (!enRes.ok) {
            log("[EVCC-ADB] ⚠️ 开启无线调试返回非零: ${enRes.output} ${enRes.error.orEmpty()}")
        } else {
            log("[EVCC-ADB] 已开启无线调试: ${enRes.output}")
        }

        // 3. 确保 RSA-2048 持久密钥
        val pubKeyLine = try {
            pubKeyLineProvider()
        } catch (e: Exception) {
            val err = "生成持久 RSA-2048 密钥失败: ${e.message}"
            log("[EVCC-ADB] ❌ $err")
            return updateStatus { it.copy(stage = "密钥生成失败", lastError = err) }
        }
        updateStatus { it.copy(hasPersistentKey = hasPersistentKeyProvider()) }

        // 4. 发现随机 TLS 端口
        updateStatus { it.copy(stage = "发现 TLS 端口") }
        var tlsPort = discoverTlsPort(12_000L)
        if (tlsPort == null) {
            val err = "未发现 adbd 无线调试 TLS 端口（service.adb.tls.port 与 /proc/net 扫描均无结果）"
            log("[EVCC-ADB] ❌ $err")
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

        // 5. 首次尝试连接 127.0.0.1:<tls_port>
        var connected = tryConnect(tlsPort)

        // 6. 未授权/连接失败 -> 注入 adb_keys 并重启 adbd 后重新发现端口重连
        if (!connected) {
            log("[EVCC-ADB] 首次 TLS 连接未授权，经 RootService 原子写入 /data/misc/adb/adb_keys ...")
            updateStatus { it.copy(stage = "注入 adb_keys") }
            val injectRes = rootBridge.injectAdbKey(pubKeyLine)
            if (!injectRes.ok) {
                val err = "注入 adb_keys 失败: ${injectRes.error ?: injectRes.output}"
                log("[EVCC-ADB] ❌ $err")
                return updateStatus {
                    it.copy(
                        adbConnected = false,
                        adbKeysState = AdbKeysState.FAILED,
                        stage = "adb_keys 写入失败",
                        lastError = err
                    )
                }
            }
            updateStatus { it.copy(adbKeysState = AdbKeysState.INJECTED, stage = "重启 adbd") }
            log("[EVCC-ADB] ✅ ${injectRes.output}，正在重启 adbd 加载新公钥 ...")
            rootBridge.restartAdbd()
            safeSleep(3_000L)

            val rediscovered = discoverTlsPort(15_000L)
            if (rediscovered != null) {
                tlsPort = rediscovered
                log("[EVCC-ADB] 重启后发现新 TLS 端口: $tlsPort")
            } else {
                log("[EVCC-ADB] 未发现新端口，沿用旧端口 $tlsPort 重试")
            }
            updateStatus { it.copy(tlsPort = tlsPort, stage = "重连 TLS:$tlsPort") }
            connected = tryConnect(tlsPort)
        }

        if (!connected) {
            val err = "注入 adb_keys 后仍无法连接本机 ADB TLS (127.0.0.1:$tlsPort)"
            log("[EVCC-ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    adbShellUid = null,
                    stage = "连接失败",
                    lastError = err
                )
            }
        }

        // 7. 检查当前 Shell UID，若非 0 则发送 root: 提权并重连
        var shellUid = readShellUidSafe()
        if (shellUid != 0) {
            log("[EVCC-ADB] 当前 ADB Shell uid=$shellUid，发送 root: 请求提权 ...")
            updateStatus { it.copy(stage = "发送 root: 提权") }
            val rootReply = try {
                transport.requestRoot()
            } catch (e: Exception) {
                log("[EVCC-ADB] root: 返回异常（adbd 可能正在重启）: ${e.message}")
                ""
            }
            log("[EVCC-ADB] root: 响应: ${rootReply.ifBlank { "(restarting)" }}")
            if (!rootReply.contains("already running as root", ignoreCase = true)) {
                transport.disconnect()
                safeSleep(2_500L)
                val postRootPort = discoverTlsPort(12_000L) ?: tlsPort
                tlsPort = postRootPort
                updateStatus { it.copy(tlsPort = tlsPort, stage = "root 后重连 TLS:$tlsPort") }
                connected = tryConnect(tlsPort)
            }
            shellUid = if (connected) readShellUidSafe() else null
        }

        if (!connected || shellUid == null) {
            val err = "ADB root 提权后重连失败（port=$tlsPort）"
            log("[EVCC-ADB] ❌ $err")
            return updateStatus {
                it.copy(
                    adbConnected = false,
                    adbShellUid = null,
                    stage = "提权后失联",
                    lastError = err
                )
            }
        }

        log("[EVCC-ADB] ✅ 本机 ADB Shell 已就绪：127.0.0.1:$tlsPort (TLS) | uid=$shellUid")
        return updateStatus {
            it.copy(
                adbConnected = true,
                tlsPort = tlsPort,
                hasPersistentKey = hasPersistentKeyProvider(),
                adbShellUid = shellUid,
                stage = if (shellUid == 0) "已连接 (uid=0)" else "已连接 (uid=$shellUid)",
                lastError = null
            )
        }
    }

    /**
     * 通过本机 ADB Shell 执行受控命令，若 TLS 通道异常则记录错误并由调用方决定是否走受控 RootService 兜底。
     */
    @Synchronized
    fun runAdbShellIfConnected(command: String): LocalShellResult? {
        if (!transport.isConnected()) return null
        return try {
            transport.shell(command)
        } catch (e: Exception) {
            val err = "本机 ADB Shell 执行异常: ${e.message ?: e.javaClass.simpleName}"
            log("[EVCC-ADB] ⚠️ $err")
            transport.disconnect()
            updateStatus { it.copy(adbConnected = false, stage = "通道中断", lastError = err) }
            null
        }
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

    fun setOverlay(packageName: String, mode: String): OverlaySetOutcome {
        require(RootServiceProtocol.isValidPackageName(packageName)) { "非法包名: $packageName" }
        require(RootServiceProtocol.isValidOverlayMode(mode)) { "仅支持 allow 或 default" }

        // 优先经 EVCC 本机 ADB Shell 执行（带用户 0 校验与独立回读）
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
            val setRes = runAdbShellIfConnected("appops set --user 0 $packageName SYSTEM_ALERT_WINDOW $mode")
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
                        "已通过本机 ADB Shell 设置并回读确认 ($beforeMode → $afterMode)"
                    } else {
                        "命令已执行但回读为 $afterMode（预期 $mode）"
                    }
                )
            }
        }

        // 受控白名单 RootService 兜底
        log("[EVCC-ADB] 本机 ADB TLS 不可用，降级走受控 RootService 执行悬浮窗设置 ($packageName -> $mode)")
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

    fun grantPermission(packageName: String, permission: String): PermissionGrantOutcome {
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
            val grantRes = runAdbShellIfConnected("pm grant --user 0 $packageName $permission")
            if (grantRes != null) {
                val dumpRes = runAdbShellIfConnected("dumpsys package $packageName")
                val granted = dumpRes != null && dumpRes.output.contains("$permission: granted=true")
                val ok = grantRes.exitCode == 0 && granted
                return PermissionGrantOutcome(
                    ok = ok,
                    packageName = packageName,
                    permission = permission,
                    granted = granted,
                    via = "adb_shell",
                    message = if (ok) "已通过本机 ADB Shell 授权并回读确认" else "授权未生效: ${grantRes.output}"
                )
            }
        }

        log("[EVCC-ADB] 本机 ADB TLS 不可用，降级走受控 RootService 执行权限授予 ($packageName / $permission)")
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

    fun installManagedApk(managedApkPath: String): PrivilegedOpResult {
        require(RootServiceProtocol.isValidManagedApkPath(managedApkPath)) { "APK 路径不在受控范围: $managedApkPath" }

        val fileName = managedApkPath.substringAfterLast('/')
        val tmpTarget = "/data/local/tmp/$fileName"
        val needsCopy = managedApkPath != tmpTarget
        val adbCmd = if (needsCopy) {
            "cp \"$managedApkPath\" \"$tmpTarget\" && chmod 0644 \"$tmpTarget\" && " +
                "{ a=in; b=stall; /system/bin/pm \${a}\${b} --user 0 -r -t \"$tmpTarget\" 2>&1; rc=\$?; rm -f \"$tmpTarget\"; exit \$rc; }"
        } else {
            "a=in; b=stall; /system/bin/pm \${a}\${b} --user 0 -r -t \"$tmpTarget\" 2>&1"
        }
        val adbRes = runAdbShellIfConnected(adbCmd)
        if (adbRes != null) {
            val ok = adbRes.exitCode == 0 && adbRes.output.contains("Success") && !adbRes.output.contains("Failure")
            return PrivilegedOpResult(
                ok = ok,
                via = "adb_shell",
                exitCode = adbRes.exitCode,
                output = adbRes.output,
                error = if (ok) null else "pm install 未成功 (exit=${adbRes.exitCode})"
            )
        }

        log("[EVCC-ADB] 本机 ADB TLS 不可用，降级走受控 RootService 执行 pm install")
        val rootRes = rootBridge.installApk(managedApkPath)
        val ok = rootRes.ok && rootRes.exitCode == 0 &&
            rootRes.output.contains("Success") && !rootRes.output.contains("Failure")
        return PrivilegedOpResult(
            ok = ok,
            via = "root_service_fallback",
            exitCode = rootRes.exitCode,
            output = rootRes.output,
            error = if (ok) null else (rootRes.error ?: "RootService pm install 失败")
        )
    }

    private fun tryConnect(port: Int): Boolean {
        return try {
            transport.disconnect()
            transport.connect("127.0.0.1", port)
        } catch (e: Exception) {
            log("[EVCC-ADB] 连接 127.0.0.1:$port 异常: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun readShellUidSafe(): Int? {
        return try {
            val res = transport.shell("id -u")
            if (res.exitCode == 0) res.output.trim().lines().lastOrNull()?.trim()?.toIntOrNull() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun safeSleep(ms: Long) {
        try {
            sleepFn(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun updateStatus(transform: (EvccAdbStatus) -> EvccAdbStatus): EvccAdbStatus {
        val next = transform(currentStatus)
        currentStatus = next
        return next
    }

    companion object {
        private val PKG_UID_REGEX = Regex("""package:([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+)\s+uid:(\d+)""")
        private val APPOPS_REGEX = Regex("""(?m)^\s*(?:Uid mode:\s*)?SYSTEM_ALERT_WINDOW:\s*([a-z_]+)(?=;|\s|$)""")

        fun parsePackageUidLines(raw: String): List<CarPackageEntry> {
            return raw.lineSequence().mapNotNull { line ->
                val m = PKG_UID_REGEX.matchEntire(line.trim()) ?: return@mapNotNull null
                CarPackageEntry(m.groupValues[1], m.groupValues[2].toInt())
            }.distinct().sortedBy { it.packageName.lowercase() }.toList()
        }

        fun parseAppOpsMode(raw: String): String? {
            val trimmed = raw.trim()
            val modes = APPOPS_REGEX.findAll(trimmed).map { it.groupValues[1] }.distinct().toList()
            return modes.singleOrNull() ?: when {
                trimmed == "No operations." || trimmed.startsWith("No operations.\n") -> "default"
                else -> null
            }
        }
    }
}
