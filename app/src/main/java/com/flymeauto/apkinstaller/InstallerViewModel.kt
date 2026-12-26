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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class ApkInspectionState {
    object None : ApkInspectionState()
    object Inspecting : ApkInspectionState()
    data class Ready(val profile: ApkPermissionProfile) : ApkInspectionState()
    data class Failed(val reason: String) : ApkInspectionState()
}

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
    val apkInspectionState: ApkInspectionState = ApkInspectionState.None,
    val grantAllPermissions: Boolean = false,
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
 * - S15: 每个任务独立持有自己的 TaskSlot（资源集合、取消标记、Job、终态标记），
 *   先关闭本任务资源并更新 UI 终态，最后才原子释放 runningGuard，绝不会误关新启动任务的资源；
 * - 已取消或已终态下新登记的 Closeable 句柄会立即被关闭，杜绝资源泄漏；
 * - 旧任务退出或回调不会覆盖新任务状态；
 * - 区分主动取消与普通异常。
 */
class TaskCoordinator(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logBuffer: LogBuffer = LogBuffer()
) {
    private class TaskSlot(val taskId: Long) {
        val lock = Any()
        val cancelled = AtomicBoolean(false)
        val finalized = AtomicBoolean(false)
        val resources = LinkedHashSet<Closeable>()

        @Volatile
        var job: Job? = null

        fun register(res: Closeable) {
            val closeImmediately = synchronized(lock) {
                if (cancelled.get() || finalized.get()) {
                    true
                } else {
                    resources.add(res)
                    false
                }
            }
            if (closeImmediately) {
                try {
                    res.close()
                } catch (_: Exception) {
                }
            }
        }

        fun unregister(res: Closeable) {
            synchronized(lock) {
                resources.remove(res)
            }
        }

        fun closeAllResources() {
            val snapshot = synchronized(lock) {
                val copy = resources.toList()
                resources.clear()
                copy
            }
            snapshot.forEach { res ->
                try {
                    res.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _uiState = MutableStateFlow(InstallerUiState())
    val uiState: StateFlow<InstallerUiState> = _uiState.asStateFlow()

    private val runningGuard = AtomicBoolean(false)
    private val taskSeq = AtomicLong(0L)
    private val activeTaskId = AtomicLong(0L)

    @Volatile
    private var activeSlot: TaskSlot? = null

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
        snapshot: SelectedSnapshot? = null,
        inspectionState: ApkInspectionState = if (permissionProfile != null) {
            ApkInspectionState.Ready(permissionProfile)
        } else if (uri != null || name.isNotBlank()) {
            ApkInspectionState.Inspecting
        } else {
            ApkInspectionState.None
        },
        resetGrantAll: Boolean = true
    ) {
        _uiState.update {
            it.copy(
                snapshot = snapshot,
                selectedApkUri = uri,
                selectedApkName = name,
                selectedApkSize = size,
                apkInspectionState = inspectionState,
                grantAllPermissions = if (resetGrantAll) false else (it.grantAllPermissions && inspectionState is ApkInspectionState.Ready),
                selectedApkPermissionProfile = permissionProfile
            )
        }
    }

    fun setGrantAllPermissions(enabled: Boolean) {
        _uiState.update { state ->
            val allowed = enabled && state.apkInspectionState is ApkInspectionState.Ready
            state.copy(grantAllPermissions = allowed)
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
        val slot = TaskSlot(myTaskId)
        activeTaskId.set(myTaskId)
        activeSlot = slot

        _uiState.update {
            it.copy(
                isRunning = true,
                canCancel = cancellable,
                statusText = busyStatusText
            )
        }

        val ctx = TaskExecutionContext(
            taskId = myTaskId,
            isCancelled = { slot.cancelled.get() || activeTaskId.get() != myTaskId },
            registerResource = { res ->
                slot.register(res)
            },
            unregisterResource = { res ->
                slot.unregister(res)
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
                    if (slot.cancelled.get()) {
                        appendLog("[取消] 任务已取消并释放连接资源。")
                    } else {
                        appendLog("[异常中断] ${e.javaClass.simpleName}: ${e.message ?: "未知错误"}")
                    }
                }
            } finally {
                releaseTaskIfCurrent(slot)
            }
        }
        slot.job = job
        if (slot.cancelled.get()) {
            job.cancel(CancellationException("用户主动取消任务"))
        }
        // 统一在 Job 终态释放，防止任务在启动前被取消导致永久锁死
        job.invokeOnCompletion {
            releaseTaskIfCurrent(slot)
        }
        return true
    }

    private fun releaseTaskIfCurrent(slot: TaskSlot) {
        if (!slot.finalized.compareAndSet(false, true)) return
        // S15: 先关闭本任务独立资源，再更新 UI 终态，最后原子释放 runningGuard，严禁误关后续新任务资源
        slot.closeAllResources()
        if (activeSlot === slot) {
            _uiState.update {
                it.copy(
                    isRunning = false,
                    canCancel = false,
                    statusText = "推送并安装"
                )
            }
            activeSlot = null
            runningGuard.set(false)
        }
    }

    /**
     * 显式取消当前任务并立刻关闭阻塞中的 Socket / HTTP 服务 / 流。
     */
    fun cancelActiveTask(): Boolean {
        val slot = activeSlot ?: return false
        if (!runningGuard.get()) return false
        slot.cancelled.set(true)
        appendLog("[取消] 正在取消当前任务并关闭活动连接 ...")
        slot.closeAllResources()
        slot.job?.cancel(CancellationException("用户主动取消任务"))
        return true
    }

    fun shutdown() {
        val slot = activeSlot
        slot?.cancelled?.set(true)
        slot?.closeAllResources()
        scope.cancel()
        activeSlot = null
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
        coordinator.appendLog("L6Download 1.7.1 已就绪")
        val embeddedVer = uiState.value.embeddedCarHelperMeta?.versionName
        if (!embeddedVer.isNullOrBlank()) {
            coordinator.appendLog("已内置车机插件 L6Helper v$embeddedVer，可在「更多能力 → 车机插件」一键部署。")
        } else {
            coordinator.appendLog("支持「车机插件」「Telnet」与「无线 ADB」三种通道。")
        }
    }

    fun handleCarHelperUnauthorized(reason: String = "配对凭证已失效，请重新输入车机 6 位配对码") {
        val finalReason = try {
            carHelperStore.clear()
            reason
        } catch (e: IOException) {
            val err = "$reason；清除旧凭证文件失败（已阻断继续复用）: ${e.message ?: e.javaClass.simpleName}"
            coordinator.appendLog("[错误] $err")
            err
        }
        coordinator.invalidateCarHelperPairingForReauth(finalReason)
        coordinator.appendLog("[插件配对] ⚠️ $finalReason")
    }

    fun setGrantAllPermissions(enabled: Boolean) {
        coordinator.setGrantAllPermissions(enabled)
    }

    private val selection = AtomicLong()

    @Synchronized
    fun inspectSelectedApk(uri: Uri, name: String, size: Long) {
        val appCtx = getApplication<Application>()
        val id = selection.incrementAndGet()
        uiState.value.snapshot?.file?.delete()
        // S06: 切换新 APK 时自动重置「赋予全部权限」开关，并明确置为 Inspecting 状态
        coordinator.updateSelectedApk(
            uri = null,
            name = name,
            size = size,
            permissionProfile = null,
            snapshot = null,
            inspectionState = ApkInspectionState.Inspecting,
            resetGrantAll = true
        )
        coordinator.appendLog("[安装包] 正在生成不可变快照并解析权限清单…")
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
                    val profile = snapshot.profile
                    val state = if (profile != null) {
                        ApkInspectionState.Ready(profile)
                    } else {
                        ApkInspectionState.Failed("清单格式无法解析或未通过严格校验")
                    }
                    coordinator.updateSelectedApk(
                        uri = Uri.fromFile(snapshot.file),
                        name = name,
                        size = snapshot.file.length(),
                        permissionProfile = profile,
                        snapshot = snapshot,
                        inspectionState = state,
                        resetGrantAll = true
                    )
                    coordinator.appendLog(
                        if (profile == null) {
                            "[清单解析] 无法验证清单，已禁用全量赋权，仅执行基础安装 (-g)"
                        } else {
                            "[清单解析] ${profile.packageName} v${profile.versionName} SHA-256=${snapshot.sha256.take(12)}... · ${profile.formatGrantAllSummary()}"
                        }
                    )
                }
            } catch (e: Exception) {
                synchronized(this@InstallerViewModel) {
                    if (selection.get() == id) {
                        val reason = e.message ?: e.javaClass.simpleName
                        coordinator.updateSelectedApk(
                            uri = null,
                            name = name,
                            size = size,
                            permissionProfile = null,
                            snapshot = null,
                            inspectionState = ApkInspectionState.Failed("快照读取失败：$reason"),
                            resetGrantAll = true
                        )
                        coordinator.appendLog("[安装包] 快照失败：$reason")
                    }
                }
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
                                pairing = matchedPairing,
                                onConnectionOpened = ctx.registerResource,
                                onConnectionClosed = ctx.unregisterResource
                            )
                            if (!ctx.isCancelled()) {
                                coordinator.updateCarHelperStatus(refreshed, error = null)
                                ctx.log("[插件部署] 已刷新新版插件状态：L6Helper v${refreshed.pluginVersion}")
                            }
                        }
                    } catch (e: CarHelperIdentityMismatchException) {
                        if (!ctx.isCancelled()) {
                            handleCarHelperUnauthorized(e.message ?: "车机设备身份不匹配，请重新配对")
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
            // S17: 新配对前清空旧车状态；先校验首次 status，遇 401/身份异常原子回滚不落盘失效凭证
            coordinator.updateCarHelperStatus(null, error = null)
            ctx.log("========================================")
            ctx.log("[插件配对] 连接 ${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$pluginPort 并校验 6 位配对码 ...")
            val outcome = pairAndVerifyAtomically(
                client = carHelperClient,
                store = carHelperStore,
                cleanHost = cleanHost,
                pluginPort = pluginPort,
                pairingCode = pairingCode,
                deviceName = "L6Download-1.7.1",
                isCancelled = ctx.isCancelled,
                registerResource = ctx.registerResource,
                unregisterResource = ctx.unregisterResource,
                registerSecret = ctx.registerSecret,
                unregisterSecret = ctx.unregisterSecret,
                onUnauthorized = { reason ->
                    if (!ctx.isCancelled()) {
                        handleCarHelperUnauthorized(reason)
                    }
                }
            )
            if (outcome != null && !ctx.isCancelled()) {
                val (finalPairing, st) = outcome
                coordinator.updateCarHelperPairing(finalPairing)
                coordinator.updatePluginDeployState(PluginDeployState.Idle)
                coordinator.updateCarHelperStatus(st, error = null)
                ctx.log("[插件配对] 配对与首次状态校验通过，凭证已绑定至 $cleanHost:$pluginPort (androidId=${finalPairing.carAndroidId.ifBlank { "未上报" }}) 并保存于安全目录。")
                ctx.log("[插件状态] ${st.toDisplaySummary()}")
            }
        }
    }

    fun unpairCarHelper() {
        try {
            carHelperStore.clear()
            coordinator.updateCarHelperPairing(null)
            coordinator.updateCarHelperStatus(null, error = null)
            coordinator.updatePluginDeployState(PluginDeployState.Idle)
            coordinator.setAwaitingPairingCode(false)
            coordinator.appendLog("[插件配对] 已解除当前车机插件配对。")
        } catch (e: IOException) {
            val err = "解除配对失败：无法删除旧凭证文件（已阻断继续复用）：${e.message ?: e.javaClass.simpleName}"
            coordinator.updateCarHelperPairing(null)
            coordinator.updateCarHelperStatus(null, error = err)
            coordinator.updatePluginDeployState(PluginDeployState.Idle)
            coordinator.setAwaitingPairingCode(true)
            coordinator.appendLog("[错误] $err")
        }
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
                    pairing = pairing,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(st, error = null)
                    ctx.log("[插件状态]\n${st.toDisplaySummary()}")
                }
            } catch (e: CarHelperIdentityMismatchException) {
                if (!ctx.isCancelled()) {
                    handleCarHelperUnauthorized(e.message ?: "车机设备身份不匹配，请重新配对")
                }
                throw e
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
                    pairing = pairing,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                if (!ctx.isCancelled()) {
                    coordinator.updateCarHelperStatus(st, error = null)
                    ctx.log("[插件ADB] 最新状态：\n${st.toDisplaySummary()}")
                }
            } catch (e: CarHelperIdentityMismatchException) {
                if (!ctx.isCancelled()) {
                    handleCarHelperUnauthorized(e.message ?: "车机设备身份不匹配，请重新配对")
                }
                throw e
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
                },
                isCancelled = ctx.isCancelled,
                onResourceOpened = ctx.registerResource,
                onResourceClosed = ctx.unregisterResource
            )
            if (!ctx.isCancelled()) coordinator.recordCheck(ChannelCheck(mode, carIp, carPort, passed))
        }
    }

    fun startInstall(config: InstallConfig) {
        val appCtx = getApplication<Application>()
        val savedPairing = carHelperStore.load()
        val currentStatus = uiState.value.carHelperStatus
        coordinator.launchExclusive("取消当前任务（推送安装中...）", cancellable = true) { ctx ->
            val effectiveConfig = if (config.mode == ConnectionMode.CAR_HELPER) {
                val matchedStatus = currentStatus?.takeIf {
                    savedPairing != null && savedPairing.matchesTarget(config.carIp, config.carPort)
                }
                config.copy(
                    helperPairing = savedPairing,
                    helperStatus = matchedStatus,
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

    companion object {
        /**
         * S17: 原子配对 + 首次 status 校验流程：
         * 先完成 /pair 与首次 /status 校验；若遇 401/身份不匹配/取消/异常，绝不落盘失效凭证并触发统一失效回滚。
         */
        internal fun pairAndVerifyAtomically(
            client: CarHelperClient,
            store: CarHelperStore,
            cleanHost: String,
            pluginPort: Int,
            pairingCode: String,
            deviceName: String,
            isCancelled: () -> Boolean = { false },
            registerResource: (Closeable) -> Unit = {},
            unregisterResource: (Closeable) -> Unit = {},
            registerSecret: (String) -> Unit = {},
            unregisterSecret: (String) -> Unit = {},
            onUnauthorized: (String) -> Unit = {}
        ): Pair<CarHelperPairing, CarHelperStatus>? {
            val resp = client.pair(
                rawHost = cleanHost,
                port = pluginPort,
                code = pairingCode,
                deviceName = deviceName,
                onConnectionOpened = registerResource,
                onConnectionClosed = unregisterResource
            )
            registerSecret(resp.token)
            try {
                if (isCancelled()) throw CancellationException("配对任务已取消")
                val candidate = CarHelperPairing(
                    host = cleanHost,
                    port = pluginPort,
                    token = resp.token,
                    deviceId = resp.deviceId,
                    pairedAtMs = System.currentTimeMillis(),
                    carAndroidId = resp.androidId,
                    serverIdentity = resp.serverIdentity
                )
                val st = try {
                    client.status(
                        rawHost = cleanHost,
                        port = pluginPort,
                        pairing = candidate,
                        onConnectionOpened = registerResource,
                        onConnectionClosed = unregisterResource
                    )
                } catch (e: CarHelperIdentityMismatchException) {
                    onUnauthorized(e.message ?: "首次配对设备身份不匹配，凭证未落盘，请重新配对")
                    throw e
                } catch (e: CarHelperApiException) {
                    if (e.statusCode == 401) {
                        onUnauthorized("首次配对状态校验返回 HTTP 401，已原子回滚且未保存失效凭证，请重新输入 6 位配对码")
                    }
                    throw e
                }
                if (isCancelled()) throw CancellationException("配对任务已取消")
                val finalAndroidId = candidate.carAndroidId.ifBlank { st.androidId }
                val finalIdentity = candidate.serverIdentity.ifBlank {
                    st.serverIdentity.ifBlank { CarHelperPairing.computeServerIdentity(finalAndroidId) }
                }
                val finalPairing = candidate.copy(
                    carAndroidId = finalAndroidId,
                    serverIdentity = finalIdentity
                )
                store.save(finalPairing)
                return finalPairing to st
            } finally {
                unregisterSecret(resp.token)
            }
        }
    }
}
