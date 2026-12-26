package com.flymeauto.carhelper.install

import com.flymeauto.carhelper.adb.PrivilegedOpResult
import org.json.JSONObject
import java.io.Closeable
import java.io.File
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
    data class Accepted(val job: InstallJobSnapshot) : EnqueueJobResult()
    data class Rejected(val httpStatus: Int, val reason: String) : EnqueueJobResult()
}

/**
 * 车机端异步串行安装作业队列管理器：
 * - 单线程串行执行 pm install 与可选全量赋权，彻底避免大包并发冲突与 HTTP 同步超时假失败；
 * - 有界历史作业表（默认保留最近 30 条）与排队配额限制（最多 5 个待处理作业）；
 * - 无论成功、失败或异常均确保 staging 临时文件清理并准确回报 cleanedUp。
 */
class InstallJobManager(
    private val installRunner: (stagedFile: File) -> PrivilegedOpResult,
    private val permissionGranter: (manifest: ApkManifestInfo) -> PermissionGrantReport,
    private val manifestParser: (apkFile: File) -> ApkManifestInfo? = { BinaryManifestParser.parseApkFile(it) },
    private val maxHistorySize: Int = DEFAULT_MAX_HISTORY,
    private val maxPendingJobs: Int = DEFAULT_MAX_PENDING_JOBS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {}
) : Closeable {

    @Volatile private var unresolvedInstall = false
    private val lock = Any()
    private val jobs = LinkedHashMap<String, InstallJobSnapshot>()
    private val pendingOrder = ArrayDeque<String>()

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "L6InstallQueueWorker").apply { isDaemon = true }
    }

    fun pendingCount(): Int = synchronized(lock) { pendingOrder.size }

    fun canAcceptNewJob(): Boolean = synchronized(lock) { !unresolvedInstall && pendingOrder.size < maxPendingJobs }

    fun enqueue(
        stagedFile: File,
        fileName: String,
        sha256: String,
        bytesReceived: Long,
        grantAllPermissions: Boolean,
        callerName: String
    ): EnqueueJobResult {
        val preParsedManifest = if (!grantAllPermissions) null else try {
            manifestParser(stagedFile)
        } catch (_: Exception) {
            null
        }
        val pkgName = preParsedManifest?.packageName.orEmpty()
        val now = clockMs()
        val jobId = "job_" + UUID.randomUUID().toString().replace("-", "").take(12)

        val snapshot: InstallJobSnapshot
        synchronized(lock) {
            if (unresolvedInstall) return EnqueueJobResult.Rejected(503, "上一安装尚未确认结束，请核实后重启助手")
            if (pendingOrder.size >= maxPendingJobs) {
                return EnqueueJobResult.Rejected(
                    httpStatus = 429,
                    reason = "当前安装队列已满（最多 $maxPendingJobs 个排队任务），请稍候再试"
                )
            }
            pendingOrder.addLast(jobId)
            val pos = pendingOrder.size
            snapshot = InstallJobSnapshot(
                jobId = jobId,
                status = InstallJobStatus.QUEUED,
                queuedPosition = pos,
                fileName = fileName,
                packageName = pkgName,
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
            trimHistoryLocked()
        }

        log("[安装队列] 已入队 $jobId (来自 $callerName, 包=${pkgName.ifBlank { fileName }}, 全量赋权=$grantAllPermissions)")
        try {
            worker.execute {
                executeJob(jobId, stagedFile, preParsedManifest?.copy(sha256 = sha256), grantAllPermissions)
            }
        } catch (e: Exception) {
            val cleaned = !stagedFile.exists() || stagedFile.delete()
            synchronized(lock) {
                pendingOrder.remove(jobId)
                refreshQueuePositionsLocked()
                jobs[jobId]?.let { cur ->
                    jobs[jobId] = cur.copy(
                        status = InstallJobStatus.FAILED,
                        queuedPosition = 0,
                        error = "安装队列已关闭或提交失败: ${e.message}",
                        message = "安装队列不可用",
                        cleanedUp = cleaned,
                        updatedAtMs = clockMs(),
                        finishedAtMs = clockMs()
                    )
                }
            }
            return EnqueueJobResult.Rejected(503, "安装队列服务不可用")
        }

        return EnqueueJobResult.Accepted(snapshot)
    }

    fun getJob(jobId: String): InstallJobSnapshot? = synchronized(lock) { jobs[jobId] }

    private fun executeJob(
        jobId: String,
        stagedFile: File,
        preParsedManifest: ApkManifestInfo?,
        grantAllPermissions: Boolean
    ) {
        try {
            updateJob(jobId) { cur ->
                cur.copy(
                    status = InstallJobStatus.INSTALLING,
                    queuedPosition = 0,
                    message = "车机正在安装与优化（大包可能耗时数分钟）...",
                    updatedAtMs = clockMs()
                )
            }
            synchronized(lock) {
                pendingOrder.remove(jobId)
                refreshQueuePositionsLocked()
            }

            check(!unresolvedInstall) { "上一安装尚未确认结束，已阻止派发，请核实后重启助手" }
            val manifest = preParsedManifest
            val resolvedPkg = manifest?.packageName.orEmpty()

            log("[安装队列] $jobId 开始执行 pm install --user 0 -r -t -g ...")
            val installRes = installRunner(stagedFile)
            unresolvedInstall = installRes.mayStillBeRunning
            val stagedCleaned = !stagedFile.exists() || stagedFile.delete()
            val allCleaned = stagedCleaned && installRes.tmpCleanedUp

            if (installRes.uncertain) {
                val msg = installRes.error ?: "安装命令已派发但中途断流或超时，结果未确认，请在车机核实"
                log("[安装队列] ⚠️ $jobId UNCERTAIN (via=${installRes.via}, cleaned=$allCleaned): $msg")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.UNCERTAIN,
                        packageName = resolvedPkg.ifBlank { cur.packageName },
                        via = installRes.via,
                        exitCode = installRes.exitCode,
                        output = installRes.output,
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
                val friendlyErr = installRes.error?.takeIf { it.isNotBlank() }
                    ?: InstallErrorTranslator.explain(errCode, installRes.output, installRes.exitCode)
                log("[安装队列] ❌ $jobId FAILED (via=${installRes.via}, rc=${installRes.exitCode}, code=$errCode, cleaned=$allCleaned)")
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.FAILED,
                        packageName = resolvedPkg.ifBlank { cur.packageName },
                        via = installRes.via,
                        exitCode = installRes.exitCode,
                        output = installRes.output,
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

            // 安装成功：如勾选了赋予应用全部权限，则串行执行 5 类赋权 + 回读
            var permReport: PermissionGrantReport? = null
            if (grantAllPermissions) {
                updateJob(jobId) { cur ->
                    cur.copy(
                        status = InstallJobStatus.GRANTING_PERMISSIONS,
                        packageName = resolvedPkg.ifBlank { cur.packageName },
                        via = installRes.via,
                        exitCode = installRes.exitCode,
                        output = installRes.output,
                        message = "安装成功，正在赋予应用全部权限并回读校验...",
                        cleanedUp = allCleaned,
                        updatedAtMs = clockMs()
                    )
                }
                permReport = if (manifest != null) {
                    try {
                        permissionGranter(manifest)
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

            val finalMsg = buildString {
                append("安装成功（via ${installRes.via.ifBlank { "adb_shell" }}）")
                if (permReport != null) {
                    append("；权限：${permReport.summary}")
                } else {
                    append("（默认仅授予基础运行时权限 -g）")
                }
            }
            log("[安装队列] ✅ $jobId SUCCEEDED (cleaned=$allCleaned): $finalMsg")
            updateJob(jobId) { cur ->
                cur.copy(
                    status = InstallJobStatus.SUCCEEDED,
                    packageName = resolvedPkg.ifBlank { cur.packageName },
                    via = installRes.via,
                    exitCode = installRes.exitCode,
                    output = installRes.output,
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
            val cleaned = !stagedFile.exists() || stagedFile.delete()
            val errMsg = "安装作业执行异常: ${e.message ?: e.javaClass.simpleName}"
            log("[安装队列] ❌ $jobId 异常: $errMsg")
            updateJob(jobId) { cur ->
                cur.copy(
                    status = InstallJobStatus.FAILED,
                    queuedPosition = 0,
                    message = errMsg,
                    error = errMsg,
                    cleanedUp = cleaned,
                    updatedAtMs = clockMs(),
                    finishedAtMs = clockMs()
                )
            }
        } finally {
            if (stagedFile.exists()) {
                stagedFile.delete()
            }
            synchronized(lock) {
                pendingOrder.remove(jobId)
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
        for (id in pendingOrder) {
            val cur = jobs[id]
            if (cur != null && cur.status == InstallJobStatus.QUEUED) {
                jobs[id] = cur.copy(
                    queuedPosition = pos,
                    message = if (pos <= 1) "已入队，即将开始安装" else "已入队，前方还有 ${pos - 1} 个任务"
                )
            }
            pos++
        }
    }

    private fun trimHistoryLocked() {
        if (jobs.size <= maxHistorySize) return
        val iter = jobs.entries.iterator()
        while (jobs.size > maxHistorySize && iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.status.isTerminal()) {
                iter.remove()
            }
        }
    }

    override fun close() {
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
        const val DEFAULT_MAX_PENDING_JOBS = 5
        private val JOB_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{4,40}$""")

        fun isValidJobId(jobId: String): Boolean = JOB_ID_REGEX.matches(jobId)
    }
}
