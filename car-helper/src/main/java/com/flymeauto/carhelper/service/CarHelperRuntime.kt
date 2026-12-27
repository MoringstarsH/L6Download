package com.flymeauto.carhelper.service

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.flymeauto.carhelper.BuildConfig
import com.flymeauto.carhelper.adb.AdbKeyMaterialStore
import com.flymeauto.carhelper.adb.AuthRevokedException
import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.adb.LocalTlsAdbShellEngine
import com.flymeauto.carhelper.adb.OverlaySetOutcome
import com.flymeauto.carhelper.adb.PermissionGrantOutcome
import com.flymeauto.carhelper.adb.PrivilegedOpResult
import com.flymeauto.carhelper.install.ApkManifestInfo
import com.flymeauto.carhelper.install.AppPermissionGrantEngine
import com.flymeauto.carhelper.install.InstallJobManager
import com.flymeauto.carhelper.install.PermissionGrantReport
import com.flymeauto.carhelper.root.RootServiceClient
import com.flymeauto.carhelper.root.RootServiceStarter
import com.flymeauto.carhelper.server.CarAppInfo
import com.flymeauto.carhelper.server.CarDeviceSummary
import com.flymeauto.carhelper.server.CarHelperBackend
import com.flymeauto.carhelper.server.CarHelperHttpServer
import com.flymeauto.carhelper.server.LanAccessGuard
import com.flymeauto.carhelper.server.PairingAuthManager
import com.flymeauto.carhelper.server.PairingCodeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun runLocalAction(action: String, onFailure: (String) -> Unit, block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        onFailure("$action 失败：${e.message ?: e.javaClass.simpleName}")
    }
}

data class CarHelperUiState(
    val serverRunning: Boolean = false,
    val serverPort: Int = CarHelperHttpServer.DEFAULT_PORT,
    val lanAddresses: List<String> = emptyList(),
    val pairingCode: PairingCodeState = PairingCodeState("------", 0L, 0L),
    val pairedCount: Int = 0,
    val adbStatus: LocalAdbShellStatus = LocalAdbShellStatus(),
    val apps: List<CarAppInfo> = emptyList(),
    val busy: Boolean = false,
    val localError: String? = null,
    val bootAutoStart: Boolean = false,
    val logText: String = "",
    val logVersion: Long = 0L
)

/**
 * 车机插件全局运行时协调器（单实例，由 ForegroundService 与 MainActivity 共用）。
 */
class CarHelperRuntime private constructor(
    private val appContext: Context
) : CarHelperBackend {

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logLock = Any()
    private val logLines = ArrayDeque<String>()
    private var logCharCount = 0
    private var logVersionSeq = 0L

    private val authManager = PairingAuthManager(
        storageFile = File(appContext.noBackupFilesDir, "paired_tokens.json")
    )
    private val rootClient = RootServiceClient(restartIncompatible = {
        RootServiceStarter.ensureStarted(appContext, it, ::appendLog)
    })

    // Snapshot before the pairing check so revocation cannot silently upgrade a stale request.
    private fun <T> withWriteAuth(check: () -> Boolean, block: () -> T): T {
        val epoch = authManager.currentRevocationEpoch()
        if (!check()) throw com.flymeauto.carhelper.adb.AuthRevokedException()
        return rootClient.withWriteAuth(epoch, authManager.revocationEpochFile, block)
    }

    private val keyStore = AdbKeyMaterialStore(appContext)
    private val adbEngine = LocalTlsAdbShellEngine(
        context = appContext,
        rootBridge = rootClient,
        keyStore = keyStore,
        rootBootstrapper = { RootServiceStarter.ensureStarted(appContext, rootClient, ::appendLog) },
        log = ::appendLog
    )

    // S12: 安装作业队列由 CarHelperRuntime 长期持有，跨 HTTP 端口切换/重启复用并延续不确定作业阻断状态
    private val installJobManager = InstallJobManager(
        installRunner = { staged, check -> installApkFile(staged, check) },
        permissionGranter = { manifest, check -> grantAllDeclaredPermissions(manifest, check) },
        isAuthValid = { pairingId, epoch ->
            pairingId.isBlank() || authManager.isPairingActive(pairingId, epoch)
        },
        log = ::appendLog,
        authEpochFilePath = authManager.revocationEpochFile.absolutePath,
        installRunnerWithEpoch = { staged, check, epoch, epochFile ->
            installApkFile(staged, check, epoch, epochFile)
        }
    )

    @Volatile
    private var httpServer: CarHelperHttpServer? = null

    private val _uiState = MutableStateFlow(
        CarHelperUiState(
            serverPort = getConfiguredPort(),
            lanAddresses = LanAccessGuard.detectLanAddresses(),
            pairingCode = authManager.getPairingCodeState(),
            pairedCount = authManager.pairedCount(),
            adbStatus = adbEngine.status(),
            bootAutoStart = isBootAutoStartEnabled()
        )
    )
    val uiState: StateFlow<CarHelperUiState> = _uiState.asStateFlow()

    fun getConfiguredPort(): Int =
        prefs.getInt(KEY_SERVER_PORT, CarHelperHttpServer.DEFAULT_PORT).coerceIn(1024, 65535)

    fun setConfiguredPort(port: Int) {
        val valid = port.coerceIn(1024, 65535)
        prefs.edit().putInt(KEY_SERVER_PORT, valid).apply()
        restartHttpServer()
    }

    fun isBootAutoStartEnabled(): Boolean = prefs.getBoolean(KEY_BOOT_AUTO_START, false)

    fun setBootAutoStartEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOT_AUTO_START, enabled).apply()
        _uiState.update { it.copy(bootAutoStart = enabled) }
        appendLog("[设置] 开机自启后台服务已${if (enabled) "开启" else "关闭"}")
    }

    @Synchronized
    fun startHttpServerIfNeeded() {
        val current = httpServer
        if (current != null && current.isRunning()) {
            refreshUiSnapshot()
            return
        }
        val port = getConfiguredPort()
        val stagingDir = File(appContext.cacheDir, "staging")
        val server = CarHelperHttpServer(
            port = port,
            authManager = authManager,
            backend = this,
            stagingDir = stagingDir,
            onPairedStateChanged = { refreshUiSnapshot() },
            log = ::appendLog,
            installJobManager = installJobManager,
            closeJobManagerOnClose = false
        )
        try {
            installJobManager.resumeAccepting()
            server.start()
            httpServer = server
        } catch (e: Exception) {
            installJobManager.stopAccepting()
            appendLog("[API] ❌ 启动局域网服务失败 (端口 $port): ${e.message}")
        }
        refreshUiSnapshot()
    }

    @Synchronized
    fun restartHttpServer() {
        try {
            httpServer?.close()
        } catch (_: Exception) {
        }
        httpServer = null
        startHttpServerIfNeeded()
    }

    @Synchronized
    fun stopHttpServer() {
        installJobManager.stopAccepting()
        try {
            httpServer?.close()
        } catch (_: Exception) {
        }
        httpServer = null
        refreshUiSnapshot()
    }

    private fun reportLocalFailure(message: String) {
        _uiState.update { it.copy(localError = message) }
        appendLog("[本机] $message")
    }

    private fun launchLocal(action: String, onFailure: (String) -> Unit = {}, block: () -> Unit) {
        scope.launch {
            _uiState.update { it.copy(busy = true, localError = null) }
            try {
                runLocalAction(action, { message ->
                    reportLocalFailure(message)
                    runLocalAction("通知界面", ::reportLocalFailure) { onFailure(message) }
                }, block)
                runLocalAction("刷新状态", ::reportLocalFailure) { refreshUiSnapshot() }
            } finally {
                _uiState.update { it.copy(busy = false) }
            }
        }
    }

    fun ensureAdbShellAsync() = launchLocal("初始化本机 ADB") {
        ensureAdbShell()
        refreshAppsInternal()
    }

    fun refreshAppsAsync() = launchLocal("刷新应用列表") { refreshAppsInternal() }

    fun setOverlayAsync(packageName: String, allow: Boolean, onDone: (OverlaySetOutcome) -> Unit = {}) {
        launchLocal("设置悬浮窗 $packageName", { message ->
            onDone(OverlaySetOutcome(false, packageName, "", "", false, "local", message))
        }) {
            val mode = if (allow) "allow" else "default"
            val outcome = setOverlay(packageName, mode)
            appendLog("[悬浮窗] $packageName -> $mode | 结果=${if (outcome.ok) "成功" else "失败"} (${outcome.message})")
            refreshAppsInternal()
            runLocalAction("通知界面", ::reportLocalFailure) { onDone(outcome) }
        }
    }

    fun refreshPairingCode() {
        val st = authManager.refreshPairingCode()
        appendLog("[配对] 已刷新 6 位配对码（有效期 ${st.remainingSeconds} 秒）")
        refreshUiSnapshot()
    }

    fun revokeAllPairedDevices(): Boolean {
        return try {
            val count = authManager.revokeAll()
            val cancelledQueued = installJobManager.cancelQueuedJobs(
                reason = "配对凭证已撤销，未启动的排队安装任务已取消",
                onlyIfAuthRevoked = true
            )
            val queueSuffix = if (cancelledQueued > 0) "，并取消 $cancelledQueued 个排队安装任务" else ""
            appendLog("[配对] 已撤销全部 $count 台已配对设备并轮换配对码$queueSuffix")
            refreshUiSnapshot()
            true
        } catch (e: Exception) {
            appendLog("[配对] ❌ 撤销配对写盘失败: ${e.message ?: e.javaClass.simpleName}")
            refreshUiSnapshot()
            false
        }
    }

    fun refreshUiSnapshot() {
        val server = httpServer
        _uiState.update {
            it.copy(
                serverRunning = server?.isRunning() == true,
                serverPort = server?.boundPort ?: getConfiguredPort(),
                lanAddresses = LanAccessGuard.detectLanAddresses(),
                pairingCode = authManager.getPairingCodeState(),
                pairedCount = authManager.pairedCount(),
                adbStatus = adbEngine.status(),
                bootAutoStart = isBootAutoStartEnabled()
            )
        }
    }

    private fun refreshAppsInternal() {
        val list = listThirdPartyApps()
        _uiState.update { it.copy(apps = list) }
    }

    // ==================== CarHelperBackend ====================

    override fun getDeviceSummary(): CarDeviceSummary {
        val androidId = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        } catch (_: Exception) {
            ""
        }
        return CarDeviceSummary(
            model = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidId = androidId,
            pluginVersion = PLUGIN_VERSION,
            lanAddresses = LanAccessGuard.detectLanAddresses()
        )
    }

    override fun getAdbStatus(): LocalAdbShellStatus = adbEngine.status()

    override fun ensureAdbShell(): LocalAdbShellStatus = ensureAdbShell { true }

    override fun ensureAdbShell(checkAuthStillValid: () -> Boolean): LocalAdbShellStatus {
        val st = withWriteAuth(checkAuthStillValid) { adbEngine.ensureConnected(checkAuthStillValid) }
        refreshUiSnapshot()
        return st
    }

    override fun listThirdPartyApps(): List<CarAppInfo> {
        val pm = appContext.packageManager
        val result = mutableListOf<CarAppInfo>()
        val installed = try {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        } catch (_: Exception) {
            emptyList()
        }

        val thirdPartyFromPm = installed.filter { pkgInfo ->
            val ai = pkgInfo.applicationInfo ?: return@filter false
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            !isSystem && pkgInfo.packageName != appContext.packageName
        }

        if (thirdPartyFromPm.isNotEmpty()) {
            for (pkgInfo in thirdPartyFromPm) {
                val ai = pkgInfo.applicationInfo ?: continue
                val pkg = pkgInfo.packageName
                val label = try {
                    pm.getApplicationLabel(ai).toString()
                } catch (_: Exception) {
                    pkg
                }
                val verName = pkgInfo.versionName ?: "unknown"
                val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }
                val declaresFromPm = pkgInfo.requestedPermissions?.any {
                    it == android.Manifest.permission.SYSTEM_ALERT_WINDOW
                } == true
                val (declaresRemote, opMode) = try {
                    adbEngine.inspectOverlayMode(pkg)
                } catch (_: Exception) {
                    declaresFromPm to "unknown"
                }
                result.add(
                    CarAppInfo(
                        packageName = pkg,
                        label = label,
                        versionName = verName,
                        versionCode = verCode,
                        uid = ai.uid,
                        declaresOverlay = declaresFromPm || declaresRemote,
                        overlayMode = opMode
                    )
                )
            }
            return result.sortedWith(
                compareByDescending<CarAppInfo> { it.declaresOverlay }
                    .thenBy { it.label.lowercase() }
            )
        }

        // 若 PackageManager 查询受限，兜底走 ADB Shell / RootService 枚举
        val (entries, _) = adbEngine.listThirdPartyPackages()
        for (entry in entries) {
            if (entry.packageName == appContext.packageName) continue
            val (declares, mode) = try {
                adbEngine.inspectOverlayMode(entry.packageName)
            } catch (_: Exception) {
                false to "unknown"
            }
            result.add(
                CarAppInfo(
                    packageName = entry.packageName,
                    label = entry.packageName,
                    versionName = "-",
                    versionCode = 0L,
                    uid = entry.uid,
                    declaresOverlay = declares,
                    overlayMode = mode
                )
            )
        }
        return result.sortedWith(
            compareByDescending<CarAppInfo> { it.declaresOverlay }
                .thenBy { it.packageName.lowercase() }
        )
    }

    override fun setOverlay(packageName: String, mode: String): OverlaySetOutcome =
        setOverlay(packageName, mode) { true }

    override fun setOverlay(
        packageName: String,
        mode: String,
        checkAuthStillValid: () -> Boolean
    ): OverlaySetOutcome {
        return withWriteAuth(checkAuthStillValid) { adbEngine.setOverlay(packageName, mode, checkAuthStillValid) }
    }

    override fun grantPermission(packageName: String, permission: String): PermissionGrantOutcome =
        grantPermission(packageName, permission) { true }

    override fun grantPermission(
        packageName: String,
        permission: String,
        checkAuthStillValid: () -> Boolean
    ): PermissionGrantOutcome {
        if (!checkAuthStillValid()) {
            throw AuthRevokedException("配对凭证已撤销，已停止权限授予")
        }
        // S21: 复用 AppPermissionGrantEngine 白名单、APK 实际 <uses-permission> 声明与 user 0 校验
        if (android.os.Process.myUid() / 100000 != 0) {
            return PermissionGrantOutcome(
                ok = false,
                packageName = packageName,
                permission = permission,
                granted = false,
                via = "policy_guard",
                message = "仅允许用户 0 执行权限授予"
            )
        }
        val currentUser = adbEngine.asPermissionCommandBridge(checkAuthStillValid).getCurrentUser()
        val pm = appContext.packageManager
        val declaredPermissions = try {
            val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            pkgInfo.requestedPermissions?.toSet() ?: emptySet()
        } catch (_: Exception) {
            null
        }
        val existsOnDevice = try {
            pm.getPermissionInfo(permission, 0) != null
        } catch (_: Exception) {
            false
        }
        val rejection = AppPermissionGrantEngine.validateSinglePermissionGrant(
            permission = permission,
            currentUser = currentUser,
            declaredPermissions = declaredPermissions,
            permissionExistsOnDevice = existsOnDevice
        )
        if (rejection != null) {
            appendLog("[权限拦截] 拒绝独立授予 $packageName / $permission: $rejection")
            return PermissionGrantOutcome(
                ok = false,
                packageName = packageName,
                permission = permission,
                granted = false,
                via = "policy_guard",
                message = rejection
            )
        }
        if (!checkAuthStillValid()) {
            throw AuthRevokedException("配对凭证已撤销，已停止权限授予")
        }
        return withWriteAuth(checkAuthStillValid) { adbEngine.grantPermission(packageName, permission, checkAuthStillValid) }
    }

    override fun installApkFile(stagedApkFile: File, checkAuthStillValid: () -> Boolean): PrivilegedOpResult =
        installApkFile(stagedApkFile, checkAuthStillValid, null, null)

    override fun installApkFile(
        stagedApkFile: File,
        checkAuthStillValid: () -> Boolean,
        expectedAuthEpoch: Long?,
        authEpochFilePath: String?
    ): PrivilegedOpResult {
        return adbEngine.installManagedApk(
            managedApkPath = stagedApkFile.absolutePath,
            checkAuthStillValid = checkAuthStillValid,
            expectedAuthEpoch = expectedAuthEpoch,
            authEpochFilePath = authEpochFilePath
        )
    }

    override fun grantAllDeclaredPermissions(manifest: ApkManifestInfo, checkAuthStillValid: () -> Boolean): PermissionGrantReport {
        val pm = appContext.packageManager
        val pkg = manifest.packageName
        val matches = runCatching {
            check(android.os.Process.myUid() / 100000 == 0)
            val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or
                PackageManager.MATCH_DISABLED_COMPONENTS)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            File(requireNotNull(info.applicationInfo).sourceDir).inputStream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            val installedSha = digest.digest().joinToString("") { "%02x".format(it) }
            val requests = info.requestedPermissions.orEmpty().toSet()
            val services = info.services.orEmpty().associate { it.packageName + "/" + it.name to it.permission }
            manifest.matchesInstalled(info.packageName, info.longVersionCode, installedSha, requests, services, Build.VERSION.SDK_INT)
        }.getOrDefault(false)
        if (!matches) {
            val msg = "系统安装包、摘要、版本、权限或服务不匹配，已停止高级授权"
            return PermissionGrantReport(pkg, listOf(com.flymeauto.carhelper.install.PermissionGrantItem(
                pkg, "VERIFY", com.flymeauto.carhelper.install.PermissionGrantStatus.FAILED, msg)), false, msg)
        }
        val engine = AppPermissionGrantEngine(
            bridge = adbEngine.asPermissionCommandBridge(checkAuthStillValid),
            checkAuthStillValid = checkAuthStillValid,
            apiLevel = Build.VERSION.SDK_INT,
            permissionExistsOnDevice = { perm ->
                try {
                    pm.getPermissionInfo(perm, 0) != null
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (_: Exception) {
                    false
                }
            },
            log = ::appendLog
        )
        return withWriteAuth(checkAuthStillValid) { engine.grantAllDeclared(manifest) }
    }

    fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "[$ts] $msg".take(MAX_SINGLE_LOG_LINE_CHARS)
        val (rendered, nextVersion) = synchronized(logLock) {
            logLines.addLast(entry)
            logCharCount += entry.length + 1
            while (logLines.size > MAX_LOG_LINES || (logCharCount > MAX_LOG_CHARS && logLines.size > 1)) {
                val removed = logLines.removeFirst()
                logCharCount = (logCharCount - removed.length - 1).coerceAtLeast(0)
            }
            logLines.joinToString("\n") to (++logVersionSeq)
        }
        _uiState.update { it.copy(logText = rendered, logVersion = nextVersion) }
    }

    companion object {
        const val PREFS_NAME = "car_helper_prefs"
        const val KEY_SERVER_PORT = "server_port"
        const val KEY_BOOT_AUTO_START = "auto_start_on_boot"
        val PLUGIN_VERSION: String = BuildConfig.VERSION_NAME
        private const val MAX_LOG_LINES = 200
        private const val MAX_LOG_CHARS = 32_000
        private const val MAX_SINGLE_LOG_LINE_CHARS = 1_500

        @Volatile
        private var instance: CarHelperRuntime? = null

        fun getInstance(context: Context): CarHelperRuntime {
            return instance ?: synchronized(this) {
                instance ?: CarHelperRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
