package com.flymeauto.carhelper.install

import com.flymeauto.carhelper.adb.PrivilegedOpResult
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class InstallJobStatus {
    QUEUED,
    INSTALLING,
    GRANTING_PERMISSIONS,
    SUCCEEDED,
    FAILED,
    UNCERTAIN;

    fun isTerminal(): Boolean = this == SUCCEEDED || this == FAILED || this == UNCERTAIN
}

data class InstallJobSnapshot(
    val jobId: String,
    val status: InstallJobStatus,
    val queuedPosition: Int,
    val fileName: String,
    val packageName: String,
    val grantAllPermissions: Boolean,
    val via: String,
    val exitCode: Int,
    val output: String,
    val installErrorCode: String?,
    val message: String,
    val error: String,
    val sha256: String,
    val bytesReceived: Long,
    val cleanedUp: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val finishedAtMs: Long?,
    val permissionReport: PermissionGrantReport?
) {
    fun toJson(): JSONObject {
        val obj = JSONObject()
            .put("ok", status != InstallJobStatus.FAILED)
            .put("jobId", jobId)
            .put("status", status.name)
            .put("queuedPosition", queuedPosition)
            .put("fileName", fileName)
            .put("packageName", packageName)
            .put("grantAllPermissions", grantAllPermissions)
            .put("via", via)
            .put("exitCode", exitCode)
            .put("output", output)
            .put("installErrorCode", installErrorCode ?: JSONObject.NULL)
            .put("message", message)
            .put("error", error)
            .put("sha256", sha256)
            .put("bytesReceived", bytesReceived)
            .put("cleanedUp", cleanedUp)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("finishedAtMs", finishedAtMs ?: JSONObject.NULL)
        if (permissionReport != null) {
            obj.put("permissionReport", permissionReport.toJson())
        } else {
            obj.put("permissionReport", JSONObject.NULL)
        }
        return obj
    }
}

sealed class EnqueueJobResult {
    data class Accepted(val job: InstallJobSnapshot, val deduplicated: Boolean = false) : EnqueueJobResult()
    data class Rejected(val httpStatus: Int, val reason: String, val cleanedUp: Boolean = false) : EnqueueJobResult()
}

data class UploadReservation(
    val reservationId: String,
    val contentLength: Long,
    val pairingId: String,
    val authEpoch: Long
)

sealed class ReserveUploadResult {
    data class Reserved(val reservation: UploadReservation) : ReserveUploadResult()
    data class Deduplicated(val existingJob: InstallJobSnapshot) : ReserveUploadResult()
    data class Rejected(val httpStatus: Int, val reason: String) : ReserveUploadResult()
}

/**
 * 车机端异步串行安装作业队列管理器：
 * - 单线程串行执行 pm install 与可选全量赋权，彻底避免大包并发冲突与 HTTP 同步超时假失败；
 * - S10: 读取上传流前原子预占队列槽位与分区双份磁盘配额（未知可用空间 <= 0 立即拒收）；
 * - S11: 严格真实删除并核实 staging 与 tmp 后才回报 cleanedUp；
 * - S12: 由 CarHelperRuntime 长期持有并跨端口切换复用，延续不确定作业阻断状态，停服时终结未启动排队任务并保留回执；
 * - S13: 支持 X-Install-Request-Id 请求去重；
 * - S20: 在入队前、派发安装前、开始高级赋权前均复核撤销代次；
 * - S22 / T01: 严格同一锁保 FIFO、动态更新排位，并对作业输出与历史总字节施加上限。
 */
class InstallJobManager(
    private val installRunner: (stagedFile: File, checkAuthStillValid: () -> Boolean) -> PrivilegedOpResult,
    private val permissionGranter: (manifest: ApkManifestInfo, checkAuthStillValid: () -> Boolean) -> PermissionGrantReport,
    private val manifestParser: (apkFile: File) -> ApkManifestInfo? = { BinaryManifestParser.parseApkFile(it) },
    private val isAuthValid: (pairingId: String, authEpoch: Long) -> Boolean = { _, _ -> true },
    private val maxHistorySize: Int = DEFAULT_MAX_HISTORY,
    private val maxHistoryTotalBytes: Int = DEFAULT_MAX_HISTORY_TOTAL_BYTES,
    private val maxPendingJobs: Int = DEFAULT_MAX_PENDING_JOBS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {},
    private val authEpochFilePath: String? = null,
    private val installRunnerWithEpoch: (
        (stagedFile: File, checkAuthStillValid: () -> Boolean, expectedAuthEpoch: Long?, authEpochFilePath: String?) -> PrivilegedOpResult
    )? = null
) : Closeable {

    private data class QueuedMeta(
        val jobId: String,
        val stagedFile: File,
        val pairingId: String,
        val authEpoch: Long,
        val bytesReceived: Long
    )

    @Volatile private var unresolvedInstall = false
    private var closed = false
    private var closing = false
    private val lock = Any()
    private val jobs = LinkedHashMap<String, InstallJobSnapshot>()
    private val pendingOrder = ArrayDeque<String>()
    private val queuedMetas = LinkedHashMap<String, QueuedMeta>()
    private val activeReservations = LinkedHashMap<String, UploadReservation>()
    private val activeJobBytes = LinkedHashMap<String, Long>()
    private val requestIdIndex = LinkedHashMap<String, String>() // scopedKey -> jobId

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "L6InstallQueueWorker").apply { isDaemon = true }
    }

    fun pendingCount(): Int = synchronized(lock) { pendingOrder.size }

    fun activeReservationCount(): Int = synchronized(lock) { activeReservations.size }

    fun isUnresolvedBlocked(): Boolean = unresolvedInstall

    fun canAcceptNewJob(): Boolean = synchronized(lock) {
        !closed && !closing && !unresolvedInstall && (pendingOrder.size + activeReservations.size) < maxPendingJobs
    }

    /**
     * S10 / S13: 在读取上传 body 前原子预占队列槽位与磁盘双份空间配额；
     * 若携带了已存在的 X-Install-Request-Id 且摘要/大小匹配，直接返回去重结果。
     */
    fun tryReserveUpload(
        contentLength: Long,
        expectedSha256: String,
        stagingDir: File,
        minFreeSpaceMarginBytes: Long,
        pairingId: String = "",
        authEpoch: Long = 0L,
        requestId: String? = null,
        tmpDir: File? = DEFAULT_TMP_DIR,
        spaceProvider: (File) -> Long = { it.usableSpace },
        samePartitionChecker: (File, File) -> Boolean = ::isSameFileStore
    ): ReserveUploadResult {
        synchronized(lock) {
            if (closed || closing) {
                return ReserveUploadResult.Rejected(503, "安装队列服务已关闭")
            }
            if (!isAuthValid(pairingId, authEpoch)) {
                return ReserveUploadResult.Rejected(401, "配对凭证已撤销，请重新配对")
            }
            if (!requestId.isNullOrBlank()) {
                val existing = lookupByRequestIdLocked(pairingId, requestId)
                if (existing != null) {
                    if (!existing.sha256.equals(expectedSha256, ignoreCase = true) ||
                        existing.bytesReceived != contentLength
                    ) {
                        return ReserveUploadResult.Rejected(409, "重复的请求 ID 但 APK 摘要或字节数不一致")
                    }
                    return ReserveUploadResult.Deduplicated(existing)
                }
            }
            if (unresolvedInstall) {
                return ReserveUploadResult.Rejected(503, "上一安装尚未确认结束，请核实后重启助手")
            }
            if (pendingOrder.size + activeReservations.size >= maxPendingJobs) {
                return ReserveUploadResult.Rejected(
                    429,
                    "车机安装队列已满（最多 $maxPendingJobs 个在途/排队任务），请等待当前任务完成"
                )
            }

            if (!stagingDir.exists()) {
                stagingDir.mkdirs()
            }
            val stagingUsable = spaceProvider(stagingDir)
            if (stagingUsable <= 0L) {
                return ReserveUploadResult.Rejected(507, "车机存储可用空间未知（usableSpace=$stagingUsable），已拒绝接收上传")
            }

            val inFlightBytes = totalInFlightBytesLocked()
            val projectedTotal = inFlightBytes + contentLength
            val effectiveTmpDir = tmpDir?.takeIf { it.exists() }
            val samePartition = effectiveTmpDir == null || samePartitionChecker(stagingDir, effectiveTmpDir)

            if (samePartition) {
                // 同分区计入 staging + /data/local/tmp 复制双份空间 + 安装余量
                val requiredBytes = projectedTotal * 2L + minFreeSpaceMarginBytes
                if (stagingUsable < requiredBytes) {
                    return ReserveUploadResult.Rejected(
                        507,
                        "车机可用存储空间不足（剩余 ${stagingUsable / (1024 * 1024)} MB，含临时副本与队列在途共需 ${requiredBytes / (1024 * 1024)} MB）"
                    )
                }
            } else {
                val tmpUsable = spaceProvider(effectiveTmpDir!!)
                if (tmpUsable <= 0L) {
                    return ReserveUploadResult.Rejected(507, "车机临时分区可用空间未知（usableSpace=$tmpUsable），已拒绝接收上传")
                }
                val requiredStaging = projectedTotal + minFreeSpaceMarginBytes
                val requiredTmp = projectedTotal + minFreeSpaceMarginBytes
                if (stagingUsable < requiredStaging || tmpUsable < requiredTmp) {
                    return ReserveUploadResult.Rejected(
                        507,
                        "车机可用存储空间不足（staging 剩余 ${stagingUsable / (1024 * 1024)} MB，tmp 剩余 ${tmpUsable / (1024 * 1024)} MB）"
                    )
                }
            }

            val resId = "rsv_" + UUID.randomUUID().toString().replace("-", "").take(12)
            val reservation = UploadReservation(
                reservationId = resId,
                contentLength = contentLength,
                pairingId = pairingId,
                authEpoch = authEpoch
            )
            activeReservations[resId] = reservation
            return ReserveUploadResult.Reserved(reservation)
        }
    }

    fun releaseReservation(reservationId: String?) {
        if (reservationId.isNullOrBlank()) return
        synchronized(lock) {
            activeReservations.remove(reservationId)
        }
    }

    fun findJobByRequestId(pairingId: String, requestId: String): InstallJobSnapshot? = synchronized(lock) {
        lookupByRequestIdLocked(pairingId, requestId)
    }

    fun enqueue(
        stagedFile: File,
        fileName: String,
        sha256: String,
        bytesReceived: Long,
        grantAllPermissions: Boolean,
        callerName: String,
        pairingId: String = "",
        authEpoch: Long = 0L,
        requestId: String? = null,
        reservationId: String? = null
    ): EnqueueJobResult {
        val preParsedManifest = if (!grantAllPermissions) null else try {
            manifestParser(stagedFile)
        } catch (_: Exception) {
            null
        }
        val pkgName = preParsedManifest?.packageName.orEmpty()
        val now = clockMs()
        val jobId = "job_" + UUID.randomUUID().toString().replace("-", "").take(12)

        var pendingLog: String? = null
        val result: EnqueueJobResult = synchronized(lock) {
            val hadReservation = reservationId != null && activeReservations.remove(reservationId) != null

            if (closed || closing || (reservationId != null && !hadReservation)) {
                return@synchronized EnqueueJobResult.Rejected(503, "安装队列已停止或上传预占已失效", deleteAndVerify(stagedFile))
            }
            if (!isAuthValid(pairingId, authEpoch)) {
                val cleaned = deleteAndVerify(stagedFile)
                return@synchronized EnqueueJobResult.Rejected(401, "配对凭证已撤销，已拒绝入队并清理临时文件", cleanedUp = cleaned)
            }

            if (!requestId.isNullOrBlank()) {
                val existing = lookupByRequestIdLocked(pairingId, requestId)
                if (existing != null) {
                    val cleaned = deleteAndVerify(stagedFile)
                    if (!existing.sha256.equals(sha256, ignoreCase = true) ||
                        existing.bytesReceived != bytesReceived
                    ) {
                        return@synchronized EnqueueJobResult.Rejected(409, "重复的请求 ID 但 APK 摘要或字节数不一致", cleanedUp = cleaned)
                    }
                    pendingLog = "[安装队列] 命中请求去重 requestId=$requestId -> 复用作业 ${existing.jobId} (重复文件已清理=$cleaned)"
                    return@synchronized EnqueueJobResult.Accepted(existing, deduplicated = true)
                }
            }

            if (unresolvedInstall) {
                val cleaned = deleteAndVerify(stagedFile)
                return@synchronized EnqueueJobResult.Rejected(503, "上一安装尚未确认结束，请核实后重启助手", cleanedUp = cleaned)
            }
            if (!hadReservation && (pendingOrder.size + activeReservations.size) >= maxPendingJobs) {
                val cleaned = deleteAndVerify(stagedFile)
                return@synchronized EnqueueJobResult.Rejected(
                    httpStatus = 429,
                    reason = "当前安装队列已满（最多 $maxPendingJobs 个排队任务），请稍候再试",
                    cleanedUp = cleaned
                )
            }

            pendingOrder.addLast(jobId)
            val pos = pendingOrder.size
            val snapshot = InstallJobSnapshot(
                jobId = jobId,
                status = InstallJobStatus.QUEUED,
                queuedPosition = pos,
                fileName = fileName.take(120),
                packageName = pkgName.take(160),
                grantAllPermissions = grantAllPermissions,
                via = "",
                exitCode = -1,
                output = "",
                installErrorCode = null,
                message = if (pos <= 1) "已入队，即将开始安装" else "已入队，前方还有 ${pos - 1} 个任务",
                error = "",
                sha256 = sha256,
                bytesReceived = bytesReceived,
                cleanedUp = false,
                createdAtMs = now,
                updatedAtMs = now,
                finishedAtMs = null,
                permissionReport = null
            )
            jobs[jobId] = snapshot
            queuedMetas[jobId] = QueuedMeta(jobId, stagedFile, pairingId, authEpoch, bytesReceived)
            activeJobBytes[jobId] = bytesReceived
            if (!requestId.isNullOrBlank()) {
                requestIdIndex[scopedRequestKey(pairingId, requestId)] = jobId
            }
            trimHistoryLocked()

            // T01: 入队记录与 worker.execute 放在同一锁内，保证严格 FIFO 派发顺序
            try {
                worker.execute {
                    executeJob(
                        jobId = jobId,
                        stagedFile = stagedFile,
                        preParsedManifest = preParsedManifest?.copy(sha256 = sha256),
                        grantAllPermissions = grantAllPermissions,
                        pairingId = pairingId,
                        authEpoch = authEpoch
                    )
                }
            } catch (e: Exception) {
                val cleaned = deleteAndVerify(stagedFile)
                pendingOrder.remove(jobId)
                queuedMetas.remove(jobId)
                activeJobBytes.remove(jobId)
                refreshQueuePositionsLocked()
                jobs[jobId]?.let { cur ->
                    jobs[jobId] = cur.copy(
                        status = InstallJobStatus.FAILED,
                        queuedPosition = 0,
                        error = boundText("安装队列已关闭或提交失败: ${e.message}", MAX_MESSAGE_CHARS),
                        message = "安装队列不可用",
                        cleanedUp = cleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
                return@synchronized EnqueueJobResult.Rejected(503, "安装队列服务不可用", cleanedUp = cleaned)
            }
            pendingLog = "[安装队列] 已入队 $jobId (来自 $callerName, 包=${pkgName.ifBlank { fileName }}, 全量赋权=$grantAllPermissions)"
            EnqueueJobResult.Accepted(snapshot, deduplicated = false)
        }

        pendingLog?.let(log)
        return result
    }

    fun getJob(jobId: String): InstallJobSnapshot? = synchronized(lock) { jobs[jobId] }

    /**
     * 重启只恢复接收新任务，保留历史和未确认安装阻断状态。
     */
    fun resumeAccepting() = synchronized(lock) {
        check(!closed)
        closing = false
    }

    fun stopAccepting() = cancelQueuedJobs("服务停止，未启动的排队安装任务已取消", stopping = true)

    fun cancelQueuedJobs(reason: String, onlyIfAuthRevoked: Boolean = false, stopping: Boolean = false): Int {
        val toCancel = mutableListOf<QueuedMeta>()
        synchronized(lock) {
            if (stopping) {
                closing = true
                activeReservations.clear()
            }
            val iter = pendingOrder.iterator()
            while (iter.hasNext()) {
                val id = iter.next()
                val snap = jobs[id]
                val meta = queuedMetas[id]
                if (snap != null && snap.status == InstallJobStatus.QUEUED && meta != null) {
                    if (!onlyIfAuthRevoked || !isAuthValid(meta.pairingId, meta.authEpoch)) {
                        iter.remove()
                        queuedMetas.remove(id)
                        activeJobBytes.remove(id)
                        jobs[id] = snap.copy(status = InstallJobStatus.FAILED, queuedPosition = 0,
                            message = boundText(reason, MAX_MESSAGE_CHARS), error = boundText(reason, MAX_MESSAGE_CHARS),
                            cleanedUp = false, updatedAtMs = clockMs(), finishedAtMs = clockMs())
                        toCancel.add(meta)
                    }
                }
            }
            refreshQueuePositionsLocked()
        }
        if (toCancel.isEmpty()) return 0
        for (meta in toCancel) {
            val cleaned = deleteAndVerify(meta.stagedFile)
            updateJob(meta.jobId) { it.copy(cleanedUp = cleaned) }
        }
        synchronized(lock) {
            trimHistoryLocked()
        }
        return toCancel.size
    }

    private fun executeJob(
        jobId: String,
        stagedFile: File,
        preParsedManifest: ApkManifestInfo?,
        grantAllPermissions: Boolean,
        pairingId: String,
        authEpoch: Long
    ) {
        // Cancellation and the worker compete for exclusive ownership of the staging file.
        synchronized(lock) {
            val meta = queuedMetas[jobId] ?: return
            val cur = jobs[jobId] ?: return
            if (closing || closed || cur.status != InstallJobStatus.QUEUED ||
                meta.stagedFile != stagedFile || meta.pairingId != pairingId || meta.authEpoch != authEpoch ||
                !pendingOrder.remove(jobId)) return
            queuedMetas.remove(jobId)
            jobs[jobId] = cur.copy(status = InstallJobStatus.INSTALLING, queuedPosition = 0)
            refreshQueuePositionsLocked()
        }
        val checkAuthStillValid = { isAuthValid(pairingId, authEpoch) }
        var knownTmpCleaned: Boolean? = true
        try {
            // S20: 队列开始派发安装前复核撤销代次
            if (!isAuthValid(pairingId, authEpoch)) {
                val cleaned = deleteAndVerify(stagedFile)
                val msg = "配对凭证已撤销，已取消未启动的安装任务"
                log("[安装队列] 🚫 $jobId 派发前检测到凭证撤销，已取消 (cleaned=$cleaned)")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.FAILED,
                        queuedPosition = 0,
                        message = msg,
                        error = msg,
                        cleanedUp = cleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
                return
            }

            if (unresolvedInstall) {
                val cleaned = deleteAndVerify(stagedFile)
                val msg = "上一安装尚未确认结束，已阻止派发，请核实后重启助手"
                log("[安装队列] 🚫 $jobId 因上一不确定任务阻断派发 (cleaned=$cleaned)")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.FAILED,
                        queuedPosition = 0,
                        message = msg,
                        error = msg,
                        cleanedUp = cleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
                return
            }

            updateJob(jobId) { cur ->
                cur.copy(
                    status = InstallJobStatus.INSTALLING,
                    queuedPosition = 0,
                    message = "车机正在安装与优化（大包可能耗时数分钟）...",
                    updatedAtMs = clockMs()
                )
            }

            val manifest = preParsedManifest
            val resolvedPkg = manifest?.packageName.orEmpty()

            log("[安装队列] $jobId 开始执行 pm install --user 0 -r -t -g ...")
            knownTmpCleaned = null // 进入 installRunner 后在返回前 tmp 状态未知
            val installRes = if (installRunnerWithEpoch != null) {
                val expectedEpoch = if (pairingId.isNotBlank()) authEpoch else null
                val epochFile = if (pairingId.isNotBlank()) authEpochFilePath else null
                installRunnerWithEpoch.invoke(stagedFile, checkAuthStillValid, expectedEpoch, epochFile)
            } else {
                installRunner(stagedFile, checkAuthStillValid)
            }
            if (installRes.uncertain || installRes.mayStillBeRunning) {
                synchronized(lock) { unresolvedInstall = true }
            }
            knownTmpCleaned = installRes.tmpCleanedUp

            val stagedCleaned = deleteAndVerify(stagedFile)
            val allCleaned = stagedCleaned && installRes.tmpCleanedUp
            val boundedOutput = boundOutputTail(installRes.output, MAX_JOB_OUTPUT_CHARS)

            if (installRes.uncertain) {
                val msg = boundText(
                    installRes.error ?: "安装命令已派发但中途断流或超时，结果未确认，请在车机核实",
                    MAX_MESSAGE_CHARS
                )
                log("[安装队列] ⚠️ $jobId UNCERTAIN (via=${installRes.via}, cleaned=$allCleaned): $msg")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.UNCERTAIN,
                        packageName = resolvedPkg.ifBlank { cur.packageName },
                        via = installRes.via,
                        exitCode = installRes.exitCode,
                        output = boundedOutput,
                        installErrorCode = installRes.installErrorCode,
                        message = msg,
                        error = msg,
                        cleanedUp = allCleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
                return
            }

            if (!installRes.ok) {
                val errCode = installRes.installErrorCode ?: InstallErrorTranslator.extractErrorCode(installRes.output)
                val friendlyErr = boundText(
                    installRes.error?.takeIf { it.isNotBlank() }
                        ?: InstallErrorTranslator.explain(errCode, installRes.output, installRes.exitCode),
                    MAX_MESSAGE_CHARS
                )
                log("[安装队列] ❌ $jobId FAILED (via=${installRes.via}, rc=${installRes.exitCode}, code=$errCode, cleaned=$allCleaned)")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.FAILED,
                        packageName = resolvedPkg.ifBlank { cur.packageName },
                        via = installRes.via,
                        exitCode = installRes.exitCode,
                        output = boundedOutput,
                        installErrorCode = errCode,
                        message = friendlyErr,
                        error = friendlyErr,
                        cleanedUp = allCleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
                return
            }

            // 安装成功：如勾选了赋予应用全部权限，则先复核撤销代次（S20），再串行执行 5 类赋权 + 回读
            var permReport: PermissionGrantReport? = null
            if (grantAllPermissions) {
                if (!isAuthValid(pairingId, authEpoch)) {
                    log("[安装队列] 🚫 $jobId 高级赋权前检测到配对凭证已撤销，已跳过高级权限授予（基础安装已完成）")
                    permReport = PermissionGrantReport(
                        packageName = resolvedPkg,
                        items = listOf(
                            PermissionGrantItem(
                                name = resolvedPkg.ifBlank { "auth" },
                                category = AppPermissionGrantEngine.CATEGORY_RUNTIME,
                                status = PermissionGrantStatus.FAILED,
                                detail = "配对凭证已撤销，已停止高级权限授予"
                            )
                        ),
                        needsAppRestartHint = false,
                        summary = "配对凭证已撤销，已停止高级权限授予（基础安装已完成）"
                    )
                } else {
                    updateJob(jobId) { cur ->
                        cur.copy(
                            status = InstallJobStatus.GRANTING_PERMISSIONS,
                            packageName = resolvedPkg.ifBlank { cur.packageName },
                            via = installRes.via,
                            exitCode = installRes.exitCode,
                            output = boundedOutput,
                            message = "安装成功，正在赋予应用全部权限并回读校验...",
                            cleanedUp = allCleaned,
                            updatedAtMs = clockMs()
                        )
                    }
                    permReport = if (manifest != null) {
                        try {
                            permissionGranter(manifest, checkAuthStillValid)
                        } catch (e: Exception) {
                            log("[安装队列] ⚠️ $jobId 赋权阶段异常: ${e.message}")
                            PermissionGrantReport(
                                packageName = resolvedPkg,
                                items = listOf(
                                    PermissionGrantItem(
                                        name = resolvedPkg.ifBlank { "unknown" },
                                        category = AppPermissionGrantEngine.CATEGORY_RUNTIME,
                                        status = PermissionGrantStatus.FAILED,
                                        detail = "赋权执行异常: ${e.message ?: e.javaClass.simpleName}"
                                    )
                                ),
                                needsAppRestartHint = false,
                                summary = "赋权执行异常: ${e.message ?: e.javaClass.simpleName}"
                            )
                        }
                    } else {
                        PermissionGrantReport(
                            packageName = resolvedPkg,
                            items = emptyList(),
                            needsAppRestartHint = false,
                            summary = "未能解析 APK 清单，已跳过高级权限自动授予（基础运行时权限已通过 -g 授予）"
                        )
                    }
                }
            }

            val finalMsg = boundText(
                buildString {
                    append("安装成功（via ${installRes.via.ifBlank { "adb_shell" }}）")
                    if (permReport != null) {
                        append("；权限：${permReport.summary}")
                    } else {
                        append("（默认仅授予基础运行时权限 -g）")
                    }
                },
                MAX_MESSAGE_CHARS
            )
            log("[安装队列] ✅ $jobId SUCCEEDED (cleaned=$allCleaned): $finalMsg")
            updateJob(jobId) { cur ->
                cur.copy(
                    status = InstallJobStatus.SUCCEEDED,
                    packageName = resolvedPkg.ifBlank { cur.packageName },
                    via = installRes.via,
                    exitCode = installRes.exitCode,
                    output = boundedOutput,
                    installErrorCode = null,
                    message = finalMsg,
                    error = "",
                    cleanedUp = allCleaned,
                    updatedAtMs = clockMs(),
                    finishedAtMs = clockMs(),
                    permissionReport = permReport
                )
            }
        } catch (e: Throwable) {
            val dispatchUnknown = knownTmpCleaned == null
            if (dispatchUnknown) synchronized(lock) { unresolvedInstall = true }
            val stagedCleaned = deleteAndVerify(stagedFile)
            val allCleaned = stagedCleaned && (knownTmpCleaned == true)
            val prefix = if (dispatchUnknown) "安装派发状态未知，已冻结队列，请核实后重启助手" else "安装作业执行异常"
            val errMsg = boundText("$prefix: ${e.message ?: e.javaClass.simpleName}", MAX_MESSAGE_CHARS)
            log("[安装队列] ❌ $jobId 异常 (cleaned=$allCleaned): $errMsg")
            updateJob(jobId) { cur ->
                cur.copy(
                    status = if (dispatchUnknown) InstallJobStatus.UNCERTAIN else InstallJobStatus.FAILED,
                    queuedPosition = 0,
                    message = errMsg,
                    error = errMsg,
                    cleanedUp = allCleaned,
                    updatedAtMs = clockMs(),
                    finishedAtMs = clockMs()
                )
            }
        } finally {
            deleteAndVerify(stagedFile)
            synchronized(lock) {
                pendingOrder.remove(jobId)
                queuedMetas.remove(jobId)
                activeJobBytes.remove(jobId)
                refreshQueuePositionsLocked()
                trimHistoryLocked()
            }
        }
    }

    private fun updateJob(jobId: String, transform: (InstallJobSnapshot) -> InstallJobSnapshot) {
        synchronized(lock) {
            val current = jobs[jobId] ?: return
            jobs[jobId] = transform(current)
        }
    }

    private fun refreshQueuePositionsLocked() {
        var pos = 1
        val now = clockMs()
        for (id in pendingOrder) {
            val cur = jobs[id]
            if (cur != null && cur.status == InstallJobStatus.QUEUED) {
                if (cur.queuedPosition != pos) {
                    jobs[id] = cur.copy(
                        queuedPosition = pos,
                        message = if (pos <= 1) "已入队，即将开始安装" else "已入队，前方还有 ${pos - 1} 个任务",
                        updatedAtMs = now
                    )
                }
                pos++
            }
        }
    }

    private fun totalInFlightBytesLocked(): Long {
        var total = 0L
        for (r in activeReservations.values) total += r.contentLength
        for (b in activeJobBytes.values) total += b
        return total
    }

    private fun lookupByRequestIdLocked(pairingId: String, requestId: String): InstallJobSnapshot? {
        val jobId = requestIdIndex[scopedRequestKey(pairingId, requestId)] ?: return null
        return jobs[jobId]
    }

    private fun scopedRequestKey(pairingId: String, requestId: String): String = "$pairingId|$requestId"

    private fun trimHistoryLocked() {
        var totalBytes = jobs.values.sumOf { estimateSnapshotBytes(it) }
        if (jobs.size <= maxHistorySize && totalBytes <= maxHistoryTotalBytes) return
        val iter = jobs.entries.iterator()
        while ((jobs.size > maxHistorySize || totalBytes > maxHistoryTotalBytes) && iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.status.isTerminal()) {
                totalBytes -= estimateSnapshotBytes(entry.value)
                val removedId = entry.key
                iter.remove()
                requestIdIndex.entries.removeAll { it.value == removedId }
            }
        }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        stopAccepting()
        worker.shutdown()
        try {
            if (!worker.awaitTermination(1_000, TimeUnit.MILLISECONDS)) {
                worker.shutdownNow()
            }
        } catch (_: InterruptedException) {
            worker.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY = 30
        const val DEFAULT_MAX_HISTORY_TOTAL_BYTES = 256 * 1024
        const val DEFAULT_MAX_PENDING_JOBS = 5
        const val MAX_JOB_OUTPUT_CHARS = 16 * 1024
        const val MAX_MESSAGE_CHARS = 1024
        private val DEFAULT_TMP_DIR = File("/data/local/tmp")
        private val JOB_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{4,40}$""")
        private val REQUEST_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{8,64}$""")

        fun isValidJobId(jobId: String): Boolean = JOB_ID_REGEX.matches(jobId)

        fun isValidRequestId(requestId: String): Boolean = REQUEST_ID_REGEX.matches(requestId)

        fun deleteAndVerify(file: File): Boolean {
            if (!file.exists()) return true
            return try {
                file.delete() && !file.exists()
            } catch (_: Exception) {
                !file.exists()
            }
        }

        internal fun isSameFileStore(a: File, b: File): Boolean {
            return try {
                Files.getFileStore(a.toPath()) == Files.getFileStore(b.toPath())
            } catch (_: Exception) {
                true
            }
        }

        internal fun boundOutputTail(raw: String, maxChars: Int): String {
            if (raw.length <= maxChars) return raw
            val prefix = "[输出过长已截断，仅保留尾部 $maxChars 字符]\n"
            val tailLen = (maxChars - prefix.length).coerceAtLeast(64)
            return prefix + raw.takeLast(tailLen)
        }

        internal fun boundText(raw: String, maxChars: Int): String {
            if (raw.length <= maxChars) return raw
            return raw.take(maxChars - 3) + "..."
        }

        internal fun estimateSnapshotBytes(snap: InstallJobSnapshot): Int {
            var size = 256 + snap.fileName.length + snap.packageName.length +
                snap.output.length * 2 + snap.message.length * 2 + snap.error.length * 2
            snap.permissionReport?.let { rep ->
                size += 128 + rep.summary.length * 2
                for (item in rep.items) {
                    size += 64 + item.name.length + item.detail.length * 2
                }
            }
            return size
        }
    }
}
