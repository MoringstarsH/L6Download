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
    val statusText: String = "一键推送并安装到车机",
    val logText: String = "",
    val selectedApkUri: Uri? = null,
    val selectedApkName: String = "",
    val selectedApkSize: Long = -1L,
    val selectedTargetIface: String? = null,
    val selectedTargetIp: String? = null,
    val scanDialogEvent: ScanDialogEvent? = null,
    val adbStatusText: String = "车机 ADB 状态：未查询",
    val carHelperPairing: CarHelperPairing? = null,
    val carHelperStatusText: String = "车机插件状态：未查询（请先配对绑定）",
    val selectedPluginApkUri: Uri? = null,
    val selectedPluginApkMeta: ApkPackageMeta? = null,
    val pluginApkValidationText: String = "尚未选择车机插件 APK（需包名 com.flymeauto.carhelper）"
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

    fun updateSelectedApk(uri: Uri?, name: String, size: Long) {
        _uiState.update {
            it.copy(selectedApkUri = uri, selectedApkName = name, selectedApkSize = size)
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
        _uiState.update { it.copy(carHelperPairing = pairing) }
    }

    fun updateCarHelperStatusText(text: String) {
        _uiState.update { it.copy(carHelperStatusText = text) }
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

        activeJob = scope.launch {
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
                if (activeTaskId.get() == myTaskId) {
                    closeAllActiveResources()
                    activeJob = null
                    runningGuard.set(false)
                    _uiState.update {
                        it.copy(
                            isRunning = false,
                            canCancel = false,
                            statusText = "一键推送并安装到车机"
                        )
                    }
                }
            }
        }
        return true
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
    internal val overlay = OverlayController(application, coordinator)
    val uiState: StateFlow<InstallerUiState> = coordinator.uiState

    private var initializedBanner = false
    private val carHelperStore = CarHelperStore(application)
    private val carHelperClient = CarHelperClient()

    init {
        coordinator.updateCarHelperPairing(carHelperStore.load())
    }

    fun ensureStartupBanner() {
        if (initializedBanner) return
        initializedBanner = true
        coordinator.appendLog("L6Download 1.5.0 已就绪")
        coordinator.appendLog("支持「车机插件（L6Helper，免远程 ADB）」「Telnet」与「无线 ADB」三通道。")
    }

    fun inspectAndSelectPluginApk(uri: Uri, name: String, size: Long) {
        val appCtx = getApplication<Application>()
        coordinator.launchExclusive("正在校验车机插件 APK 元信息...", cancellable = false) { ctx ->
            val meta = ApkMetadataInspector.inspectApkUri(appCtx, uri, name, size)
            when (val validation = ApkMetadataInspector.validateCarHelperMeta(meta)) {
                is CarHelperApkValidation.Valid -> {
                    val m = validation.meta
                    val text = "✅ 已通过插件校验：${m.packageName} · v${m.versionName} (${m.versionCode}) · ${m.displayName}"
                    coordinator.updateSelectedPluginApk(uri, m, text)
                    ctx.log("[插件校验] $text")
                }
                is CarHelperApkValidation.Invalid -> {
                    val text = "❌ ${validation.reason}"
                    coordinator.updateSelectedPluginApk(null, null, text)
                    ctx.log("[插件校验] $text")
                }
            }
        }
    }

    fun startInstallCarHelperPlugin(config: InstallConfig) {
        val appCtx = getApplication<Application>()
        val meta = uiState.value.selectedPluginApkMeta
        if (meta == null || meta.packageName != ApkMetadataInspector.CAR_HELPER_PACKAGE) {
            coordinator.appendLog("[插件部署] ❌ 请先选择并通过包名校验的 L6Helper 插件 APK。")
            return
        }
        coordinator.launchExclusive("正在通过 Telnet 推送安装车机插件...", cancellable = true) { ctx ->
            val engine = CarInstallerEngine(
                context = appCtx,
                log = ctx.log,
                isCancelled = ctx.isCancelled,
                onResourceOpened = ctx.registerResource,
                onResourceClosed = ctx.unregisterResource,
                onSecretRegistered = ctx.registerSecret,
                onSecretUnregistered = ctx.unregisterSecret
            )
            val result = engine.execute(config.copy(mode = ConnectionMode.TELNET_HTTP))
            if (!ctx.isCancelled()) {
                ctx.log("[插件部署] 安装结果：${result.message}")
                if (result.outcome == InstallOutcome.SUCCESS) {
                    ctx.log("[插件部署] ✅ 插件已安装完成！可点击「一键拉起车机插件界面」查看车机 6 位配对码。")
                }
            }
        }
    }

    fun startLaunchCarHelperOnCar(carIp: String, telnetPort: Int) {
        coordinator.launchExclusive("正在通过 Telnet 拉起车机插件界面...", cancellable = true) { ctx ->
            val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
            ctx.log("========================================")
            ctx.log("[插件拉起] 连接 Telnet ${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$telnetPort ...")
            val telnet = TelnetClient(cleanHost, telnetPort, connectTimeoutMs = 8_000).also { ctx.registerResource(it) }
            try {
                telnet.connect {}
                val cmd = "am start -n ${ApkMetadataInspector.CAR_HELPER_MAIN_ACTIVITY}"
                ctx.log("[插件拉起] >> $cmd")
                val res = telnet.exec(cmd, timeoutMs = 10_000) { line ->
                    if (line.isNotBlank()) ctx.log("[车机] $line")
                }
                if (res.exitCode == 0 && !res.output.contains("Error:", ignoreCase = true)) {
                    ctx.log("[插件拉起] ✅ 已在车机屏幕打开 L6Helper，请查看屏幕上的局域网地址和 6 位配对码。")
                } else {
                    ctx.log("[插件拉起] ⚠️ 拉起返回码 ${res.exitCode}，请确认已成功安装 L6Helper。")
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
            val resp = carHelperClient.pair(cleanHost, pluginPort, pairingCode, "L6Download-1.5.0")
            ctx.registerSecret(resp.token)
            try {
                val pairing = CarHelperPairing(
                    host = cleanHost,
                    port = pluginPort,
                    token = resp.token,
                    deviceId = resp.deviceId,
                    pairedAtMs = System.currentTimeMillis()
                )
                carHelperStore.save(pairing)
                coordinator.updateCarHelperPairing(pairing)
                ctx.log("[插件配对] ✅ 配对成功（deviceId=${resp.deviceId}），Bearer Token 已保存至不备份目录。")
                val st = carHelperClient.status(cleanHost, pluginPort, resp.token)
                coordinator.updateCarHelperStatusText(st.toDisplaySummary())
                ctx.log("[插件状态] ${st.toDisplaySummary()}")
            } finally {
                ctx.unregisterSecret(resp.token)
            }
        }
    }

    fun unpairCarHelper() {
        carHelperStore.clear()
        coordinator.updateCarHelperPairing(null)
        coordinator.updateCarHelperStatusText("车机插件状态：已解除配对（请重新输入车机 6 位配对码）")
        coordinator.appendLog("[插件配对] 已清除本地车机插件配对凭证。")
    }

    fun startQueryCarHelperStatus(carIp: String, pluginPort: Int) {
        val cleanHost = LocalApkHttpServer.normalizeHost(carIp)
        val pairing = carHelperStore.load()
        if (pairing == null) {
            coordinator.appendLog("[插件状态] ❌ 尚未配对，请先输入车机屏幕 6 位配对码完成绑定。")
            return
        }
        coordinator.launchExclusive("正在查询车机插件与本机 ADB Shell 状态...", cancellable = true) { ctx ->
            ctx.registerSecret(pairing.token)
            try {
                val st = carHelperClient.status(cleanHost, pluginPort, pairing.token)
                coordinator.updateCarHelperStatusText(st.toDisplaySummary())
                ctx.log("[插件状态]\n${st.toDisplaySummary()}")
            } catch (e: Throwable) {
                coordinator.updateCarHelperStatusText("车机插件状态：❌ 查询失败（${e.message ?: e.javaClass.simpleName}）")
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
            coordinator.appendLog("[插件ADB] ❌ 尚未配对，请先完成 6 位配对码绑定。")
            return
        }
        coordinator.launchExclusive("正在触发车机初始化 EVCC 本机 ADB Shell...", cancellable = true) { ctx ->
            ctx.registerSecret(pairing.token)
            try {
                ctx.log("[插件ADB] 正在请求车机端执行 EVCC 本机 ADB Shell 初始化/刷新 ...")
                val st = carHelperClient.ensureAdbShell(cleanHost, pluginPort, pairing.token)
                coordinator.updateCarHelperStatusText(st.toDisplaySummary())
                ctx.log("[插件ADB] 车机最新状态：\n${st.toDisplaySummary()}")
            } catch (e: Throwable) {
                coordinator.updateCarHelperStatusText("车机插件状态：❌ 初始化失败（${e.message ?: e.javaClass.simpleName}）")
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
                ctx.log("[本机调试] ✅ 配对成功！以后无需再输入配对码，正在扫描热点设备 ...")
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
                ctx.log("[本机调试] ❌ 配对未成功，请确认配对弹窗未关闭且端口/6位码正确。")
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
                log = ctx.log
            )
            if (!ctx.isCancelled()) coordinator.recordCheck(ChannelCheck(mode, carIp, carPort, passed))
        }
    }

    fun startInstall(config: InstallConfig) {
        val appCtx = getApplication<Application>()
        val effectiveConfig = if (config.mode == ConnectionMode.CAR_HELPER && config.helperToken.isNullOrBlank()) {
            config.copy(helperToken = carHelperStore.load()?.token)
        } else {
            config
        }
        coordinator.launchExclusive("取消当前任务（推送安装中...）", cancellable = true) { ctx ->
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
                coordinator.updateAdbStatusText("车机 ADB 状态：❌ 查询失败（请确认 Telnet $telnetPort 可达）")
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
                coordinator.updateAdbStatusText("车机 ADB 状态：❌ 开启失败（请确认 Telnet $telnetPort 可达）")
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
                coordinator.updateAdbStatusText("车机 ADB 状态：❌ 关闭失败（请确认 Telnet $telnetPort 可达）")
                throw e
            }
        }
    }

    fun cancelActiveTask() {
        coordinator.cancelActiveTask()
    }

    override fun onCleared() {
        super.onCleared()
        coordinator.shutdown()
    }
}
