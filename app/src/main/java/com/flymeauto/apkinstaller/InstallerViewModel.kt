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
    val adbStatusText: String = "车机 ADB 状态：未查询"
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

    fun ensureStartupBanner() {
        if (initializedBanner) return
        initializedBanner = true
        coordinator.appendLog("L6Download 1.4.0 已就绪")
        coordinator.appendLog("输入车机地址或查找热点设备，选择 APK 后即可安装。")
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
            val result = engine.execute(config)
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
