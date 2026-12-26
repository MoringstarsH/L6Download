package com.flymeauto.apkinstaller

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ScanDialogEvent(
    val id: Long,
    val result: HotspotScanResult,
    val targetPort: Int
)

data class ChannelCheck(val mode: ConnectionMode, val host: String, val port: Int, val passed: Boolean)

data class InstallerUiState(
    val lastCheck: ChannelCheck? = null,
    val isRunning: Boolean = false,
    val canCancel: Boolean = false,
    val statusText: String = "推送并安装",
    val logText: String = "",
    val snapshot: SelectedSnapshot? = null,
    val selectedApkUri: Uri? = null,
    val selectedApkName: String = "",
    val selectedApkSize: Long = -1L,
    val selectedApkPermissionProfile: ApkPermissionProfile? = null,
    val selectedTargetIface: String? = null,
    val selectedTargetIp: String? = null,
    val scanDialogEvent: ScanDialogEvent? = null,
    val adbStatusText: String = "车机 ADB 状态：未查询",
    val carHelperPairing: CarHelperPairing? = null,
    val carHelperStatus: CarHelperStatus? = null,
    val carHelperStatusError: String? = null,
    val embeddedCarHelperMeta: EmbeddedCarHelperMeta? = null,
    val pluginDeployState: PluginDeployState = PluginDeployState.Idle,
    val awaitingPairingCode: Boolean = false,
    val selectedPluginApkUri: Uri? = null,
    val selectedPluginApkMeta: ApkPackageMeta? = null,
    val pluginApkValidationText: String = "日常直接使用内置插件即可，无需手动选择。"
)

/**
 * 独立于 Activity 的单任务协调器：
 * - 严格保证同一时间只有一个任务运行（单飞锁 + 单调递增 taskId）；
 * - 取消任务时显式关闭当前打开的 Socket / HTTP 服务 / 流，避免阻塞线程残留；
 * - 旧任务退出或回调不会覆盖新任务状态；
 * - 区分主动取消与普通异常。
 */
class TaskCoordinator(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logBuffer: LogBuffer = LogBuffer()
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _uiState = MutableStateFlow(InstallerUiState())
    val uiState: StateFlow<InstallerUiState> = _uiState.asStateFlow()

    private val runningGuard = AtomicBoolean(false)
    private val taskSeq = AtomicLong(0L)
    private val activeTaskId = AtomicLong(0L)
    private val activeResources: MutableSet<Closeable> =
        Collections.newSetFromMap(ConcurrentHashMap<Closeable, Boolean>())

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var cancelFlag = AtomicBoolean(false)

    fun appendLog(message: String) {
        val rendered = logBuffer.append(message)
        _uiState.update { it.copy(logText = rendered) }
    }

    fun clearLog() {
        val rendered = logBuffer.clear()
        _uiState.update { it.copy(logText = rendered) }
    }

    fun registerSecret(secret: String) {
        logBuffer.registerSecret(secret)
    }

    fun unregisterSecret(secret: String) {
        logBuffer.unregisterSecret(secret)
    }

    fun updateSelectedApk(
        uri: Uri?,
        name: String,
        size: Long,
        permissionProfile: ApkPermissionProfile? = null,
        snapshot: SelectedSnapshot? = null
    ) {
        _uiState.update {
            it.copy(
                snapshot = snapshot,
                selectedApkUri = uri,
                selectedApkName = name,
                selectedApkSize = size,
                selectedApkPermissionProfile = permissionProfile
            )
        }
    }

    fun updateBusyStatus(taskId: Long, statusText: String) {
        if (activeTaskId.get() == taskId && runningGuard.get()) {
            _uiState.update { it.copy(statusText = statusText) }
        }
    }

    fun invalidateCarHelperPairingForReauth(errorMessage: String) {
        _uiState.update {
            it.copy(
                carHelperPairing = null,
                carHelperStatus = null,
                carHelperStatusError = errorMessage,
                awaitingPairingCode = true
            )
        }
    }

    fun updateSelectedTargetIface(ip: String?, iface: String?) {
        _uiState.update {
            it.copy(selectedTargetIp = ip, selectedTargetIface = iface)
        }
    }

    fun recordCheck(check: ChannelCheck?) {
        _uiState.update { it.copy(lastCheck = check) }
    }

    fun updateAdbStatusText(text: String) {
        _uiState.update { it.copy(adbStatusText = text) }
    }

    fun updateCarHelperPairing(pairing: CarHelperPairing?) {
        _uiState.update {
            it.copy(
                carHelperPairing = pairing,
                awaitingPairingCode = if (pairing != null) false else it.awaitingPairingCode
            )
        }
    }

    fun updateCarHelperStatus(status: CarHelperStatus?, error: String? = null) {
        _uiState.update {
            it.copy(
                carHelperStatus = status,
                carHelperStatusError = error
            )
        }
    }

    fun updateEmbeddedCarHelperMeta(meta: EmbeddedCarHelperMeta?) {
        _uiState.update { it.copy(embeddedCarHelperMeta = meta) }
    }

    fun updatePluginDeployState(deployState: PluginDeployState) {
        _uiState.update { state ->
            val nextAwaiting = when (deployState) {
                is PluginDeployState.Completed -> true
                else -> state.awaitingPairingCode
            }
            state.copy(
                pluginDeployState = deployState,
                awaitingPairingCode = if (state.carHelperPairing != null) false else nextAwaiting
            )
        }
    }

    fun setAwaitingPairingCode(awaiting: Boolean) {
        _uiState.update { it.copy(awaitingPairingCode = awaiting) }
    }

    fun updateSelectedPluginApk(uri: Uri?, meta: ApkPackageMeta?, validationText: String) {
        _uiState.update {
            it.copy(
                selectedPluginApkUri = uri,
                selectedPluginApkMeta = meta,
                pluginApkValidationText = validationText
            )
        }
    }

    fun consumeScanDialogEvent(eventId: Long) {
        _uiState.update { state ->
            if (state.scanDialogEvent?.id == eventId) state.copy(scanDialogEvent = null) else state
        }
    }

    fun isTaskRunning(): Boolean = runningGuard.get()

    /**
     * 启动一个独占后台任务。若当前已有任务在运行，直接返回 false 不启动重叠任务。
     */
    fun launchExclusive(
        busyStatusText: String,
        cancellable: Boolean = true,
        block: suspend (taskContext: TaskExecutionContext) -> Unit
    ): Boolean {
        if (!runningGuard.compareAndSet(false, true)) {
            appendLog("[提示] 当前已有任务正在执行，请等待完成或先取消当前任务。")
            return false
        }

        val myTaskId = taskSeq.incrementAndGet()
        activeTaskId.set(myTaskId)
        val myCancelFlag = AtomicBoolean(false)
        cancelFlag = myCancelFlag
        activeResources.clear()

        _uiState.update {
            it.copy(
                isRunning = true,
                canCancel = cancellable,
                statusText = busyStatusText
            )
        }

        val ctx = TaskExecutionContext(
            taskId = myTaskId,
            isCancelled = { myCancelFlag.get() || activeTaskId.get() != myTaskId },
            registerResource = { res ->
                if (activeTaskId.get() == myTaskId) {
                    activeResources.add(res)
                }
            },
            unregisterResource = { res ->
                activeResources.remove(res)
            },
            log = { msg ->
                if (activeTaskId.get() == myTaskId) {
                    appendLog(msg)
                }
            },
            emitScanDialog = { result, port ->
                if (activeTaskId.get() == myTaskId) {
                    _uiState.update {
                        it.copy(scanDialogEvent = ScanDialogEvent(taskSeq.incrementAndGet(), result, port))
                    }
                }
            },
            registerSecret = { registerSecret(it) },
            unregisterSecret = { unregisterSecret(it) }
        )

        val job = scope.launch {
            try {
                block(ctx)
            } catch (_: CancellationException) {
                if (activeTaskId.get() == myTaskId) {
                    appendLog("[取消] 任务已取消并释放连接资源。")
                }
            } catch (e: Throwable) {
                if (activeTaskId.get() == myTaskId) {
                    if (myCancelFlag.get()) {
                        appendLog("[取消] 任务已取消并释放连接资源。")
                    } else {
                        appendLog("[异常中断] ${e.javaClass.simpleName}: ${e.message ?: "未知错误"}")
                    }
                }
            } finally {
                releaseTaskIfCurrent(myTaskId)
            }
        }
        activeJob = job
        // 统一在 Job 终态释放 runningGuard，防止任务在启动前被取消导致永久锁死
        job.invokeOnCompletion {
            releaseTaskIfCurrent(myTaskId)
        }
        return true
    }

    private fun releaseTaskIfCurrent(taskId: Long) {
        if (activeTaskId.get() == taskId && runningGuard.compareAndSet(true, false)) {
            closeAllActiveResources()
            activeJob = null
            _uiState.update {
                it.copy(
                    isRunning = false,
                    canCancel = false,
                    statusText = "推送并安装"
                )
            }
        }
    }

    /**
     * 显式取消当前任务并立刻关闭阻塞中的 Socket / HTTP 服务 / 流。
     */
    fun cancelActiveTask(): Boolean {
        if (!runningGuard.get()) return false
        cancelFlag.set(true)
        appendLog("[取消] 正在取消当前任务并关闭活动连接 ...")
        closeAllActiveResources()
        activeJob?.cancel(CancellationException("用户主动取消任务"))
        return true
    }

    private fun closeAllActiveResources() {
        val snapshot = activeResources.toList()
        activeResources.clear()
        snapshot.forEach { res ->
            try {
                res.close()
            } catch (_: Exception) {
            }
        }
    }

    fun shutdown() {
        cancelFlag.set(true)
        closeAllActiveResources()
        scope.cancel()
        runningGuard.set(false)
    }
}

data class TaskExecutionContext(
    val taskId: Long,
    val isCancelled: () -> Boolean,
    val registerResource: (Closeable) -> Unit,
    val unregisterResource: (Closeable) -> Unit,
    val log: (String) -> Unit,
    val emitScanDialog: (HotspotScanResult, Int) -> Unit,
    val registerSecret: (String) -> Unit,
    val unregisterSecret: (String) -> Unit
)

class InstallerViewModel(application: Application) : AndroidViewModel(application) {

    val coordinator = TaskCoordinator()
    private val carHelperStore = CarHelperStore(application)
    private val carHelperClient = CarHelperClient()
    private val embeddedProvider = EmbeddedCarHelperProvider(application)
    private val inspectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val overlay = OverlayController(
        application = application,
        coordinator = coordinator,
        helperClient = carHelperClient,
        onUnauthorized = { reason -> handleCarHelperUnauthorized(reason) }
    )
    val uiState: StateFlow<InstallerUiState> = coordinator.uiState

    private var initializedBanner = false

    init {
        coordinator.updateCarHelperPairing(carHelperStore.load())
        embeddedProvider.cleanupStaleCacheFiles()
        coordinator.updateEmbeddedCarHelperMeta(embeddedProvider.readMetaOrNull())
    }

    fun ensureStartupBanner() {
        if (initializedBanner) return
        initializedBanner = true
        coordinator.appendLog("L6Download 1.7.0 已就绪")
        val embeddedVer = uiState.value.embeddedCarHelperMeta?.versionName
        if (!embeddedVer.isNullOrBlank()) {
            coordinator.appendLog("已内置车机插件 L6Helper v$embeddedVer，可在「更多能力 → 车机插件」一键部署。")
        } else {
            coordinator.appendLog("支持「车机插件」「Telnet」与「无线 ADB」三种通道。")
        }
    }

    fun handleCarHelperUnauthorized(reason: String = "配对凭证已失效，请重新输入车机 6 位配对码") {
        carHelperStore.clear()
        coordinator.invalidateCarHelperPairingForReauth(reason)
        coordinator.appendLog("[插件配对] ⚠️ $reason")
    }

    private val selection = AtomicLong()

    @Synchronized
    fun inspectSelectedApk(uri: Uri, name: String, size: Long) {
        val appCtx = getApplication<Application>()
        val id = selection.incrementAndGet()
        uiState.value.snapshot?.file?.delete()
        coordinator.updateSelectedApk(null, name, size)
        coordinator.appendLog("[安装包] 正在生成私有快照…")
        inspectScope.launch {
            try {
                val snapshot = SelectedSnapshot.capture(appCtx.cacheDir) {
                    requireNotNull(appCtx.contentResolver.openInputStream(uri))
                }
                synchronized(this@InstallerViewModel) {
                    if (id != selection.get()) {
                        snapshot.file.delete()
                        return@launch
                    }
                    coordinator.updateSelectedApk(Uri.fromFile(snapshot.file), name, snapshot.file.length(),
                        snapshot.profile, snapshot)
                    val profile = snapshot.profile
                    coordinator.appendLog(if (profile == null) "[清单解析] 无法验证清单，已禁用高级授权"
                        else "[清单解析] ${profile.packageName} v${profile.versionName} SHA-256=${snapshot.sha256} · ${profile.formatGrantAllSummary()}")
                }
            } catch (e: Exception) {
                if (selection.get() == id) coordinator.appendLog("[安装包] 快照失败：$e")
            }
        }
    }

    fun setAwaitingPairingCode(awaiting: Boolean) {
        coordinator.setAwaitingPairingCode(awaiting)
    }

    fun startOneClickDeployCarHelper(
        request: PluginDeployRequest,
        helperPort: Int = CarHelperStore.DEFAULT_PORT
    ) {
        val appCtx = getApplication<Application>()
        val cleanHost = LocalApkHttpServer.normalizeHost(request.carIp)
        coordinator.launchExclusive("正在一键部署车机插件...", cancellable = true) { ctx ->
            val engine = CarInstallerEngine(
                context = appCtx,
                log = ctx.log,
                isCancelled = ctx.isCancelled,
                onResourceOpened = ctx.registerResource,
                onResourceClosed = ctx.unregisterResource,
                onSecretRegistered = ctx.registerSecret,
                onSecretUnregistered = ctx.unregisterSecret
            )
            val deployer = CarHelperDeployer(
                embeddedProvider = embeddedProvider,
                installExecutor = { cfg -> engine.execute(cfg) },
                telnetFactory = { host, port -> TelnetClient(host, port, connectTimeoutMs = 8_000) },
                registerResource = ctx.registerResource,
                unregisterResource = ctx.unregisterResource,
                isCancelled = ctx.isCancelled,
                log = ctx.log,
                onStateChanged = { state -> coordinator.updatePluginDeployState(state) }
            )
            val deployResult = deployer.deploy(request)

            // 部署/升级成功后，如已配对同目标车机，主动刷新真实插件版本与连接状态（防旧版本状态卡死）
            if (deployResult.succeeded && !ctx.isCancelled()) {
                val matchedPairing = carHelperStore.loadForTarget(cleanHost, helperPort)
                if (matchedPairing == null) coordinator.setAwaitingPairingCode(true)
                if (matchedPairing != null) {
                    ctx.registerSecret(matchedPairing.token)
                    try {
                        try {
                            Thread.sleep(1_500L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        if (!ctx.isCancelled()) {
                            val refreshed = carHelperClient.status(
                                rawHost = cleanHost,
                                port = helperPort,
                                token = matchedPairing.token,
                                onConnectionOpened = ctx.registerResource,
                                onConnectionClosed = ctx.unregisterResource
                            )
                            if (!ctx.isCancelled()) {
                                coordinator.updateCarHelperStatus(refreshed, error = null)
                                ctx.log("[插件部署] 已刷新新版插件状态：L6Helper v${refreshed.pluginVersion}")
                            }
                        }
                    } catch (e: CarHelperApiException) {
                        if (e.statusCode == 401 && !ctx.isCancelled()) {
                            handleCarHelperUnauthorized("插件升级后原配对凭证已失效，请重新输入 6 位配对码")
                        }
                    } catch (_: Exception) {
                        // 车机刚拉起可能仍在冷启动，稍后点刷新即可
                    } finally {
                        ctx.unregisterSecret(matchedPairing.token)
                    }
                }
            }
        }
    }

    private var pluginSnapshot: SelectedSnapshot? = null

    fun inspectAndSelectPluginApk(uri: Uri, name: String, size: Long) {
        val appCtx = getApplication<Application>()
        coordinator.launchExclusive("正在校验外部插件包...", cancellable = false) { ctx ->
            val selected = runCatching {
                SelectedSnapshot.capture(appCtx.cacheDir) { requireNotNull(appCtx.contentResolver.openInputStream(uri)) }
            }.getOrNull()
            pluginSnapshot?.file?.delete()
            pluginSnapshot = selected
            val meta = selected?.let { ApkMetadataInspector.inspectSnapshot(appCtx, it, name) }
            when (val validation = ApkMetadataInspector.validateCarHelperMeta(meta)) {
                is CarHelperApkValidation.Valid -> {
                    val m = validation.meta
                    val text = "已选择外部插件：L6Helper v${m.versionName} (${m.displayName})"
                    coordinator.updateSelectedPluginApk(Uri.fromFile(requireNotNull(selected).file), m, text)
                    ctx.log("[插件校验] $text")
                }
                is CarHelperApkValidation.Invalid -> {
                    val text = "校验未通过：${validation.reason}"
                    selected?.file?.delete()
                    pluginSnapshot = null
                    coordinator.updateSelectedPluginApk(null, null, text)
                    ctx.log("[插件校验] $text")
                }
            }
        }
    }

    fun startLaunchCarHelperOnCar(carIp: String, telnetPort: Int) {
        coordinator.launchExclusive("正在打开车机端插件界面...", cancellable = true) { ctx ->
            val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
            ctx.log("========================================")
            ctx.log("[插件拉起] 连接车机 ${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$telnetPort ...")
            val telnet = TelnetClient(cleanHost, telnetPort, connectTimeoutMs = 8_000).also { ctx.registerResource(it) }
            try {
                telnet.connect {}
                val cmd = "am start -n ${ApkMetadataInspector.CAR_HELPER_MAIN_ACTIVITY}"
                ctx.log("[插件拉起] >> $cmd")
                val res = telnet.exec(cmd, timeoutMs = 10_000) { line ->
                    if (line.isNotBlank()) ctx.log("[车机] $line")
                }
                if (res.exitCode == 0 && !res.output.contains("Error:", ignoreCase = true)) {
                    ctx.log("[插件拉起] 已在车机屏幕打开 L6Helper，请查看 6 位配对码。")
                } else {
                    ctx.log("[插件拉起] 拉起返回码 ${res.exitCode}，请确认车机已安装 L6Helper。")
                }
            } finally {
                ctx.unregisterResource(telnet)
                telnet.close()
            }
        }
    }

    fun startPairCarHelper(carIp: String, pluginPort: Int, pairingCode: String) {
        val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
        coordinator.launchExclusive("正在与车机插件配对...", cancellable = true) { ctx ->
            ctx.log("========================================")
            ctx.log("[插件配对] 连接 ${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$pluginPort 并校验 6 位配对码 ...")
            val resp = carHelperClient.pair(
                rawHost = cleanHost,
                port = pluginPort,
                code = pairingCode,
                deviceName = "L6Download-1.7.0",
                onConnectionOpened = ctx.registerResource,
                onConnectionClosed = ctx.unregisterResource
            )
            ctx.registerSecret(resp.token)
            try {
                // 取消后绝不迟到写入配对状态
                if (ctx.isCancelled()) throw CancellationException("配对任务已取消")
                val pairing = CarHelperPairing(
                    host = cleanHost,
                    port = pluginPort,
                    token = resp.token,
                    deviceId = resp.deviceId,
                    pairedAtMs = System.currentTimeMillis()
                )
                carHelperStore.save(pairing)
                coordinator.updateCarHelperPairing(pairing)
                coordinator.updatePluginDeployState(PluginDeployState.Idle)
                ctx.log("[插件配对] 配对成功，凭证已绑定至 $cleanHost:$pluginPort 并保存于安全目录。")
                val st = carHelperClient.status(
                    rawHost = cleanHost,
                    port = pluginPort,
                    token = resp.token,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(st, error = null)
                    ctx.log("[插件状态] ${st.toDisplaySummary()}")
                }
            } finally {
                ctx.unregisterSecret(resp.token)
            }
        }
    }

    fun unpairCarHelper() {
        carHelperStore.clear()
        coordinator.updateCarHelperPairing(null)
        coordinator.updateCarHelperStatus(null, error = null)
        coordinator.updatePluginDeployState(PluginDeployState.Idle)
        coordinator.setAwaitingPairingCode(false)
        coordinator.appendLog("[插件配对] 已解除当前车机插件配对。")
    }

    fun startQueryCarHelperStatus(carIp: String, pluginPort: Int) {
        val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
        val pairing = carHelperStore.load()
        if (pairing == null) {
            coordinator.appendLog("[插件状态] 尚未配对车机插件。")
            return
        }
        if (!pairing.matchesTarget(cleanHost, pluginPort)) {
            coordinator.updateCarHelperStatus(null, error = "目标地址已变更，请重新配对")
            coordinator.appendLog("[插件状态] 🚫 目标地址已变更（已配对 ${pairing.host}:${pairing.port}），已禁止携带旧凭证请求，请重新配对。")
            return
        }
        coordinator.launchExclusive("正在刷新车机插件状态...", cancellable = true) { ctx ->
            ctx.registerSecret(pairing.token)
            try {
                val st = carHelperClient.status(
                    rawHost = cleanHost,
                    port = pluginPort,
                    token = pairing.token,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(st, error = null)
                    ctx.log("[插件状态]\n${st.toDisplaySummary()}")
                }
            } catch (e: CarHelperApiException) {
                if (e.statusCode == 401 && !ctx.isCancelled()) {
                    handleCarHelperUnauthorized("车机配对凭证已失效 (HTTP 401)，请重新输入 6 位配对码")
                } else if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(null, error = e.message ?: "HTTP ${e.statusCode}")
                }
                throw e
            } catch (e: Throwable) {
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(null, error = e.message ?: e.javaClass.simpleName)
                }
                throw e
            } finally {
                ctx.unregisterSecret(pairing.token)
            }
        }
    }

    fun startEnsureCarHelperAdbShell(carIp: String, pluginPort: Int) {
        val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
        val pairing = carHelperStore.load()
        if (pairing == null) {
            coordinator.appendLog("[插件ADB] 尚未配对车机插件。")
            return
        }
        if (!pairing.matchesTarget(cleanHost, pluginPort)) {
            coordinator.updateCarHelperStatus(null, error = "目标地址已变更，请重新配对")
            coordinator.appendLog("[插件ADB] 🚫 目标地址已变更（已配对 ${pairing.host}:${pairing.port}），已禁止携带旧凭证请求，请重新配对。")
            return
        }
        coordinator.launchExclusive("正在初始化车机本机无线 ADB...", cancellable = true) { ctx ->
            ctx.registerSecret(pairing.token)
            try {
                ctx.log("[插件ADB] 正在请求车机初始化本机无线 ADB ...")
                val st = carHelperClient.ensureAdbShell(
                    rawHost = cleanHost,
                    port = pluginPort,
                    token = pairing.token,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(st, error = null)
                    ctx.log("[插件ADB] 最新状态：\n${st.toDisplaySummary()}")
                }
            } catch (e: CarHelperApiException) {
                if (e.statusCode == 401 && !ctx.isCancelled()) {
                    handleCarHelperUnauthorized("车机配对凭证已失效 (HTTP 401)，请重新输入 6 位配对码")
                } else if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(null, error = e.message ?: "HTTP ${e.statusCode}")
                }
                throw e
            } catch (e: Throwable) {
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(null, error = e.message ?: e.javaClass.simpleName)
                }
                throw e
            } finally {
                ctx.unregisterSecret(pairing.token)
            }
        }
    }

    fun startScanHotspot(targetPort: Int, savedLocalAdbPort: Int?) {
        val appCtx = getApplication<Application>()
        coordinator.launchExclusive("正在读取热点设备与 IPv6...", cancellable = true) { ctx ->
            val result = HotspotIpv6Scanner.scanHotspotDevices(
                context = appCtx,
                targetPort = targetPort,
                localAdbPort = savedLocalAdbPort,
                log = ctx.log
            )
            if (!ctx.isCancelled()) {
                ctx.emitScanDialog(result, targetPort)
            }
        }
    }

    fun startPairLocalAdb(pairPort: Int, pairCode: String, onSuccessScanPort: Int, savedLocalAdbPort: Int?) {
        val appCtx = getApplication<Application>()
        coordinator.launchExclusive("正在配对本机无线调试...", cancellable = false) { ctx ->
            val ok = try {
                LocalAdbShellManager.getInstance(appCtx).pairLocal(pairPort, pairCode)
            } catch (e: Throwable) {
                ctx.log("[本机调试] 配对失败: ${e.message}")
                false
            }
            if (ok) {
                ctx.log("[本机调试] 配对成功，正在扫描热点设备 ...")
                val result = HotspotIpv6Scanner.scanHotspotDevices(
                    context = appCtx,
                    targetPort = onSuccessScanPort,
                    localAdbPort = savedLocalAdbPort,
                    log = ctx.log
                )
                if (!ctx.isCancelled()) {
                    ctx.emitScanDialog(result, onSuccessScanPort)
                }
            } else {
                ctx.log("[本机调试] 配对未成功，请确认配对弹窗未关闭且端口与 6 位码正确。")
            }
        }
    }

    fun startTestConnection(mode: ConnectionMode, carIp: String, carPort: Int) {
        val appCtx = getApplication<Application>()
        coordinator.launchExclusive("正在测试连接...", cancellable = true) { ctx ->
            coordinator.recordCheck(null)
            val passed = HotspotIpv6Scanner.testConnection(
                context = appCtx,
                mode = mode,
                rawHost = carIp,
                port = carPort,
                log = ctx.log,
                onCarHelperUnauthorized = { reason ->
                    if (!ctx.isCancelled()) handleCarHelperUnauthorized(reason)
                }
            )
            if (!ctx.isCancelled()) coordinator.recordCheck(ChannelCheck(mode, carIp, carPort, passed))
        }
    }

    fun startInstall(config: InstallConfig) {
        val appCtx = getApplication<Application>()
        val savedPairing = carHelperStore.load()
        coordinator.launchExclusive("取消当前任务（推送安装中...）", cancellable = true) { ctx ->
            val effectiveConfig = if (config.mode == ConnectionMode.CAR_HELPER) {
                val matchedToken = savedPairing
                    ?.takeIf { it.matchesTarget(config.carIp, config.carPort) }
                    ?.token
                config.copy(
                    helperPairing = savedPairing,
                    helperToken = matchedToken,
                    onUnauthorized = {
                        if (!ctx.isCancelled()) {
                            handleCarHelperUnauthorized("车机配对凭证已失效 (HTTP 401)，请重新输入 6 位配对码")
                        }
                    },
                    onProgressStatus = { stageText ->
                        coordinator.updateBusyStatus(ctx.taskId, "取消（$stageText）")
                    }
                )
            } else {
                config.copy(
                    onProgressStatus = { stageText ->
                        coordinator.updateBusyStatus(ctx.taskId, "取消（$stageText）")
                    }
                )
            }
            val engine = CarInstallerEngine(
                context = appCtx,
                log = ctx.log,
                isCancelled = ctx.isCancelled,
                onResourceOpened = ctx.registerResource,
                onResourceClosed = ctx.unregisterResource,
                onSecretRegistered = ctx.registerSecret,
                onSecretUnregistered = ctx.unregisterSecret
            )
            val result = engine.execute(effectiveConfig)
            if (!ctx.isCancelled()) {
                if (result.outcome != InstallOutcome.SUCCESS) coordinator.recordCheck(null)
                ctx.log("[安装结果] " + result.message)
            }
            if (result.outcome == InstallOutcome.FAILED && !result.installInvoked) {
                ctx.log("[流程结束] 阶段=${result.stage} | 未进入安装步骤 | 原因: ${result.message}")
            }
        }
    }

    fun startQueryCarAdbStatus(carIp: String, telnetPort: Int) {
        coordinator.launchExclusive("正在查询车机 ADB 状态...", cancellable = true) { ctx ->
            val manager = CarAdbControlManager(
                telnetPort = telnetPort,
                telnetFactory = { host, port ->
                    TelnetClient(host, port, connectTimeoutMs = 8_000).also { ctx.registerResource(it) }
                }
            )
            try {
                val status = manager.queryStatus(carIp, ctx.log)
                coordinator.updateAdbStatusText("车机 ADB 状态：${status.toDisplaySummary()}")
            } catch (e: Throwable) {
                coordinator.updateAdbStatusText("车机 ADB 状态：查询失败（请确认车机 Telnet $telnetPort 可达）")
                throw e
            }
        }
    }

    fun startEnableCarAdb(carIp: String, telnetPort: Int) {
        coordinator.launchExclusive("正在开启车机无线 ADB...", cancellable = true) { ctx ->
            val manager = CarAdbControlManager(
                telnetPort = telnetPort,
                telnetFactory = { host, port ->
                    TelnetClient(host, port, connectTimeoutMs = 8_000).also { ctx.registerResource(it) }
                }
            )
            try {
                val status = manager.enableAdb(carIp, ctx.log)
                coordinator.updateAdbStatusText("车机 ADB 状态：${status.toDisplaySummary()}")
            } catch (e: Throwable) {
                coordinator.updateAdbStatusText("车机 ADB 状态：开启失败（请确认车机 Telnet $telnetPort 可达）")
                throw e
            }
        }
    }

    fun startDisableCarAdb(carIp: String, telnetPort: Int) {
        coordinator.launchExclusive("正在关闭车机 ADB...", cancellable = true) { ctx ->
            val manager = CarAdbControlManager(
                telnetPort = telnetPort,
                telnetFactory = { host, port ->
                    TelnetClient(host, port, connectTimeoutMs = 8_000).also { ctx.registerResource(it) }
                }
            )
            try {
                val status = manager.disableAdb(carIp, ctx.log)
                coordinator.updateAdbStatusText("车机 ADB 状态：${status.toDisplaySummary()}")
            } catch (e: Throwable) {
                coordinator.updateAdbStatusText("车机 ADB 状态：关闭失败（请确认车机 Telnet $telnetPort 可达）")
                throw e
            }
        }
    }

    fun cancelActiveTask() {
        coordinator.cancelActiveTask()
    }

    override fun onCleared() {
        super.onCleared()
        synchronized(this) {
            selection.incrementAndGet()
            uiState.value.snapshot?.file?.delete()
        }
        pluginSnapshot?.file?.delete()
        inspectScope.cancel()
        coordinator.shutdown()
    }
}
