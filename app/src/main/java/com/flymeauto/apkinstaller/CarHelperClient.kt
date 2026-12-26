package com.flymeauto.apkinstaller

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

data class CarHelperHealth(
    val service: String,
    val protocolVersion: Int,
    val pluginVersion: String
)

data class CarHelperPairResponse(
    val token: String,
    val deviceId: String,
    val protocolVersion: Int
)

data class CarHelperStatus(
    val model: String,
    val androidId: String,
    val pluginVersion: String,
    val port: Int,
    val lanAddresses: List<String>,
    val pairedCount: Int,
    val rootServiceState: String,
    val rootServiceUid: Int?,
    val adbConnected: Boolean,
    val tlsPort: Int?,
    val hasPersistentKey: Boolean,
    val adbKeysState: String,
    val adbShellUid: Int?,
    val adbStage: String,
    val adbLastError: String
) {
    fun toDisplaySummary(): String {
        val rootStr = if (rootServiceState == "CONNECTED") {
            "RootService 已连接 (UID ${rootServiceUid ?: 0})"
        } else {
            "RootService: $rootServiceState"
        }
        val adbStr = if (adbConnected) {
            "本机无线 ADB Shell 已就绪 · 127.0.0.1:${tlsPort ?: "?"} (TLS) · uid=${adbShellUid ?: "?"}"
        } else {
            "本机无线 ADB Shell 未就绪（$adbStage）"
        }
        val keyStr = (if (hasPersistentKey) "持久密钥" else "待生成密钥") + " · adb_keys=$adbKeysState"
        val errLine = if (adbLastError.isNotBlank()) "\n最近错误：$adbLastError" else ""
        val lanLine = if (lanAddresses.isNotEmpty()) "\n车机地址：${lanAddresses.joinToString(" / ")}:$port" else ""
        return "插件 L6Helper v$pluginVersion · $model\n$rootStr\n$adbStr\n$keyStr$lanLine$errLine"
    }
}

data class CarHelperAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val uid: Int,
    val declaresOverlay: Boolean,
    val overlayMode: String
)

data class CarHelperOverlaySetResult(
    val ok: Boolean,
    val packageName: String,
    val beforeMode: String,
    val afterMode: String,
    val verified: Boolean,
    val via: String,
    val message: String
)

data class CarHelperPermissionResult(
    val ok: Boolean,
    val packageName: String,
    val permission: String,
    val granted: Boolean,
    val via: String,
    val message: String
)

data class CarHelperInstallResult(
    val ok: Boolean,
    val outcome: String,
    val exitCode: Int,
    val output: String,
    val error: String,
    val via: String,
    val sha256: String,
    val bytesReceived: Long,
    val cleanedUp: Boolean,
    val jobId: String? = null,
    val packageName: String = "",
    val installErrorCode: String? = null,
    val uncertain: Boolean = false,
    val permissionReport: PermissionGrantReportSummary? = null
)

data class CarHelperInstallJobStatus(
    val jobId: String,
    val status: String, // QUEUED / INSTALLING / GRANTING_PERMISSIONS / SUCCEEDED / FAILED / UNCERTAIN
    val queuedPosition: Int,
    val packageName: String,
    val via: String,
    val exitCode: Int,
    val output: String,
    val installErrorCode: String?,
    val message: String,
    val error: String,
    val sha256: String,
    val bytesReceived: Long,
    val cleanedUp: Boolean,
    val permissionReport: PermissionGrantReportSummary?
) {
    fun isTerminal(): Boolean = status == "SUCCEEDED" || status == "FAILED" || status == "UNCERTAIN"
}

class CarHelperApiException(
    val statusCode: Int,
    message: String
) : IOException(message)

/**
 * 手机端 L6Download 与车机端 L6Helper 受控 HTTP/JSON API 通信客户端：
 * - 强制禁用 HTTP 跨源重定向（instanceFollowRedirects = false），防 Bearer Token 泄露；
 * - 活跃 HttpURLConnection 支持外部注册为可取消资源，任务取消时立即断开阻塞连接；
 * - 支持 L6Helper 1.1.0+ 异步串行安装队列（HTTP 202 + jobId 轮询）并兼容旧版同步响应。
 */
class CarHelperClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 25_000,
    private val installReadTimeoutMs: Int = 300_000,
    private val pollIntervalMs: Long = 1_500L,
    private val maxPollDurationMs: Long = 1_000_000L,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) }
) {

    fun health(
        rawHost: String,
        port: Int,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperHealth {
        val (_, json) = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/health"),
            token = null,
            body = null,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        return CarHelperHealth(
            service = json.optString("service", ""),
            protocolVersion = json.optInt("protocolVersion", 0),
            pluginVersion = json.optString("pluginVersion", "")
        )
    }

    fun pair(
        rawHost: String,
        port: Int,
        code: String,
        deviceName: String = "L6Download",
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperPairResponse {
        val payload = JSONObject()
            .put("code", code.trim())
            .put("deviceName", deviceName)
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/pair"),
            token = null,
            body = payload,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val token = json.optString("token", "")
        if (token.length < 32) {
            throw CarHelperApiException(500, "车机未返回有效 Bearer Token")
        }
        return CarHelperPairResponse(
            token = token,
            deviceId = json.optString("deviceId", ""),
            protocolVersion = json.optInt("protocolVersion", 1)
        )
    }

    fun status(
        rawHost: String,
        port: Int,
        token: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperStatus {
        val (_, json) = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/status"),
            token = token,
            body = null,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        return parseStatus(json)
    }

    fun ensureAdbShell(
        rawHost: String,
        port: Int,
        token: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperStatus {
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/adb-shell/ensure"),
            token = token,
            body = JSONObject(),
            customReadTimeoutMs = 60_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        return parseStatus(json)
    }

    fun listApps(
        rawHost: String,
        port: Int,
        token: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): List<CarHelperAppInfo> {
        val (_, json) = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/apps"),
            token = token,
            body = null,
            customReadTimeoutMs = 45_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val arr = json.optJSONArray("apps") ?: return emptyList()
        val result = mutableListOf<CarHelperAppInfo>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            result.add(
                CarHelperAppInfo(
                    packageName = o.optString("packageName", ""),
                    label = o.optString("label", o.optString("packageName", "")),
                    versionName = o.optString("versionName", ""),
                    versionCode = o.optLong("versionCode", 0L),
                    uid = o.optInt("uid", 0),
                    declaresOverlay = o.optBoolean("declaresOverlay", false),
                    overlayMode = o.optString("overlayMode", "unknown")
                )
            )
        }
        return result
    }

    fun setOverlay(
        rawHost: String,
        port: Int,
        token: String,
        packageName: String,
        allow: Boolean,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperOverlaySetResult {
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("mode", if (allow) "allow" else "default")
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/overlay/set"),
            token = token,
            body = payload,
            allowNon2xxJson = true,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        return CarHelperOverlaySetResult(
            ok = json.optBoolean("ok", false),
            packageName = json.optString("packageName", packageName),
            beforeMode = json.optString("beforeMode", "unknown"),
            afterMode = json.optString("afterMode", "unknown"),
            verified = json.optBoolean("verified", false),
            via = json.optString("via", ""),
            message = json.optString("message", json.optString("error", ""))
        )
    }

    fun grantPermission(
        rawHost: String,
        port: Int,
        token: String,
        packageName: String,
        permission: String
    ): CarHelperPermissionResult {
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("permission", permission)
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/permission/grant"),
            token = token,
            body = payload,
            allowNon2xxJson = true
        )
        return CarHelperPermissionResult(
            ok = json.optBoolean("ok", false),
            packageName = json.optString("packageName", packageName),
            permission = json.optString("permission", permission),
            granted = json.optBoolean("granted", false),
            via = json.optString("via", ""),
            message = json.optString("message", json.optString("error", ""))
        )
    }

    fun queryInstallJob(
        rawHost: String,
        port: Int,
        token: String,
        jobId: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperInstallJobStatus {
        val (_, json) = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/install/jobs/$jobId"),
            token = token,
            body = null,
            customReadTimeoutMs = 15_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        return parseInstallJob(json)
    }

    /**
     * 先本地流式计算 SHA-256 与精确字节数，再向 `/api/v1/install` 固定长度流式上传；
     * 若车机返回 HTTP 202 + jobId，则每 1.5s 轮询 `/api/v1/install/jobs/<jobId>` 直至终态。
     */
    fun installApk(
        rawHost: String,
        port: Int,
        token: String,
        apkName: String,
        openStream: () -> InputStream?,
        grantAllPermissions: Boolean = false,
        isCancelled: () -> Boolean = { false },
        log: (String) -> Unit = {},
        onStageUpdate: (String) -> Unit = {},
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {},
        expectedSha256: String? = null
    ): CarHelperInstallResult {
        if (isCancelled()) throw CancellationException("任务已取消")

        log("[插件] 正在计算 APK 本地 SHA-256 摘要 ...")
        val (exactSize, sha256Hex) = computeSizeAndSha256(openStream, isCancelled)
        if (expectedSha256 != null && expectedSha256 != sha256Hex) throw IOException("快照摘要不符")
        if (exactSize <= 0L) {
            throw IOException("所选 APK 文件为空或无法读取")
        }
        log("[插件] 摘要就绪: ${sha256Hex.take(12)}... (${exactSize} 字节)，正在流式上传至车机插件 ...")
        onStageUpdate("正在上传 APK 至车机...")

        val url = URL(buildUrl(rawHost, port, "/api/v1/install"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = installReadTimeoutMs
            doOutput = true
            setFixedLengthStreamingMode(exactSize)
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/vnd.android.package-archive")
            setRequestProperty("X-Apk-Sha256", sha256Hex)
            setRequestProperty("X-Apk-Filename", apkName.replace("\r", "").replace("\n", "").take(120))
            setRequestProperty("X-Grant-All-Permissions", grantAllPermissions.toString())
        }
        val handle = Closeable { conn.disconnect() }
        onConnectionOpened(handle)

        val responseCode: Int
        val responseJson: JSONObject
        try {
            val stream = openStream() ?: throw IOException("无法重新打开 APK 输入流")
            stream.use { inp ->
                conn.outputStream.use { out ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    var nextLog = 2L * 1024 * 1024
                    while (true) {
                        if (isCancelled()) throw CancellationException("任务已取消")
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        sent += n
                        if (sent >= nextLog) {
                            val mb = sent / (1024.0 * 1024.0)
                            val pct = (sent * 100 / exactSize).coerceAtMost(100)
                            log("[插件] 上传进度: ${"%.1f".format(mb)} MB ($pct%)")
                            nextLog += 2L * 1024 * 1024
                        }
                    }
                    out.flush()
                }
            }

            log("[插件] 上传完成，正在等待车机端校验 SHA-256 ...")
            responseCode = conn.responseCode
            if (responseCode in 300..399) {
                throw CarHelperApiException(responseCode, "车机接口不允许跨源重定向 (HTTP $responseCode)")
            }
            val bodyText = readResponseText(conn, responseCode)
            responseJson = try {
                JSONObject(bodyText)
            } catch (_: Exception) {
                JSONObject().put("error", bodyText.ifBlank { "HTTP $responseCode" })
            }
        } finally {
            onConnectionClosed(handle)
            conn.disconnect()
        }

        if (responseCode == 401 || responseCode == 403 || responseCode == 429 || responseCode == 507) {
            throw CarHelperApiException(responseCode, responseJson.optString("error", "请求被车机拒绝 (HTTP $responseCode)"))
        }

        // L6Helper 1.1.0+ 异步串行队列：HTTP 202 + jobId
        val jobId = responseJson.optString("jobId", "").trim()
        if (responseCode == 202 && jobId.isNotEmpty()) {
            val initialPos = responseJson.optInt("queuedPosition", 1)
            val initMsg = if (initialPos <= 1) "已上传，排队等待车机安装..." else "已上传，排队等待（第 $initialPos 位）..."
            log("[插件] $initMsg (jobId=$jobId)")
            onStageUpdate(initMsg)
            return pollInstallJobUntilTerminal(
                rawHost = rawHost,
                port = port,
                token = token,
                jobId = jobId,
                expectedSha = sha256Hex,
                exactSize = exactSize,
                isCancelled = isCancelled,
                log = log,
                onStageUpdate = onStageUpdate,
                onConnectionOpened = onConnectionOpened,
                onConnectionClosed = onConnectionClosed
            )
        }

        // 兼容旧版同步响应（L6Helper 1.0.x）
        val rawOutput = responseJson.optString("output", "")
        val errCode = InstallErrorTranslator.extractErrorCode(rawOutput)
        val ok = responseCode in 200..299 && responseJson.optBoolean("ok", false)
        return CarHelperInstallResult(
            ok = ok,
            outcome = responseJson.optString("outcome", if (ok) "SUCCESS" else "FAILED"),
            exitCode = responseJson.optInt("exitCode", if (ok) 0 else -1),
            output = rawOutput,
            error = responseJson.optString("error", ""),
            via = responseJson.optString("via", ""),
            sha256 = responseJson.optString("sha256", sha256Hex),
            bytesReceived = responseJson.optLong("bytesReceived", exactSize),
            cleanedUp = responseJson.optBoolean("cleanedUp", false),
            installErrorCode = errCode
        )
    }

    private fun pollInstallJobUntilTerminal(
        rawHost: String,
        port: Int,
        token: String,
        jobId: String,
        expectedSha: String,
        exactSize: Long,
        isCancelled: () -> Boolean,
        log: (String) -> Unit,
        onStageUpdate: (String) -> Unit,
        onConnectionOpened: (Closeable) -> Unit,
        onConnectionClosed: (Closeable) -> Unit
    ): CarHelperInstallResult {
        val deadline = System.currentTimeMillis() + maxPollDurationMs
        var lastStatus = ""
        var consecutiveErrors = 0

        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                val msg = "已停止手机端等待，车机安装队列中的任务 ($jobId) 可能仍在后台继续执行，请在车机核实"
                log("[插件] ⚠️ $msg")
                return CarHelperInstallResult(
                    ok = false,
                    outcome = "UNCERTAIN",
                    exitCode = -1,
                    output = "",
                    error = msg,
                    via = "car_helper_queue",
                    sha256 = expectedSha,
                    bytesReceived = exactSize,
                    cleanedUp = false,
                    jobId = jobId,
                    uncertain = true
                )
            }

            if (System.currentTimeMillis() > deadline) {
                val msg = "轮询车机安装任务 ($jobId) 超时，车机端可能仍在继续安装，请在车机核实"
                return CarHelperInstallResult(
                    ok = false,
                    outcome = "UNCERTAIN",
                    exitCode = -1,
                    output = "",
                    error = msg,
                    via = "car_helper_queue",
                    sha256 = expectedSha,
                    bytesReceived = exactSize,
                    cleanedUp = false,
                    jobId = jobId,
                    uncertain = true
                )
            }

            val job = try {
                val st = queryInstallJob(
                    rawHost = rawHost,
                    port = port,
                    token = token,
                    jobId = jobId,
                    onConnectionOpened = onConnectionOpened,
                    onConnectionClosed = onConnectionClosed
                )
                consecutiveErrors = 0
                st
            } catch (e: CarHelperApiException) {
                if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 404) {
                    throw e
                }
                consecutiveErrors++
                if (consecutiveErrors >= 5) {
                    val msg = "连续 $consecutiveErrors 次查询安装进度失败（任务 $jobId 已在车机入队，结果未确认）: ${e.message}"
                    return CarHelperInstallResult(
                        ok = false,
                        outcome = "UNCERTAIN",
                        exitCode = -1,
                        output = "",
                        error = msg,
                        via = "car_helper_queue",
                        sha256 = expectedSha,
                        bytesReceived = exactSize,
                        cleanedUp = false,
                        jobId = jobId,
                        uncertain = true
                    )
                }
                null
            } catch (e: IOException) {
                if (isCancelled()) {
                    val msg = "已停止手机端等待，车机安装任务 ($jobId) 可能仍在后台继续执行，请在车机核实"
                    return CarHelperInstallResult(
                        ok = false,
                        outcome = "UNCERTAIN",
                        exitCode = -1,
                        output = "",
                        error = msg,
                        via = "car_helper_queue",
                        sha256 = expectedSha,
                        bytesReceived = exactSize,
                        cleanedUp = false,
                        jobId = jobId,
                        uncertain = true
                    )
                }
                consecutiveErrors++
                if (consecutiveErrors >= 5) {
                    val msg = "轮询车机安装进度连接中断（任务 $jobId 已在车机入队，结果未确认）: ${e.message}"
                    return CarHelperInstallResult(
                        ok = false,
                        outcome = "UNCERTAIN",
                        exitCode = -1,
                        output = "",
                        error = msg,
                        via = "car_helper_queue",
                        sha256 = expectedSha,
                        bytesReceived = exactSize,
                        cleanedUp = false,
                        jobId = jobId,
                        uncertain = true
                    )
                }
                null
            }

            if (job != null) {
                if (job.status != lastStatus) {
                    lastStatus = job.status
                    val stageText = when (job.status) {
                        "QUEUED" -> if (job.queuedPosition <= 1) "已上传，排队等待..." else "已上传，排队等待（第 ${job.queuedPosition} 位）..."
                        "INSTALLING" -> "车机正在安装与优化..."
                        "GRANTING_PERMISSIONS" -> "正在赋予应用权限并回读..."
                        "SUCCEEDED" -> "安装完成"
                        "UNCERTAIN" -> "安装结果未确认"
                        "FAILED" -> "安装失败"
                        else -> job.message.ifBlank { job.status }
                    }
                    log("[插件] 阶段更新: $stageText")
                    onStageUpdate(stageText)
                }

                if (job.isTerminal()) {
                    return CarHelperInstallResult(
                        ok = job.status == "SUCCEEDED",
                        outcome = when (job.status) {
                            "SUCCEEDED" -> "SUCCESS"
                            "UNCERTAIN" -> "UNCERTAIN"
                            else -> "FAILED"
                        },
                        exitCode = job.exitCode,
                        output = job.output,
                        error = job.error.ifBlank { if (job.status == "SUCCEEDED") "" else job.message },
                        via = job.via,
                        sha256 = job.sha256.ifBlank { expectedSha },
                        bytesReceived = if (job.bytesReceived > 0L) job.bytesReceived else exactSize,
                        cleanedUp = job.cleanedUp,
                        jobId = job.jobId,
                        packageName = job.packageName,
                        installErrorCode = job.installErrorCode,
                        uncertain = job.status == "UNCERTAIN",
                        permissionReport = job.permissionReport
                    )
                }
            }

            try {
                sleepFn(pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun computeSizeAndSha256(
        openStream: () -> InputStream?,
        isCancelled: () -> Boolean
    ): Pair<Long, String> {
        val stream = openStream() ?: throw IOException("无法打开 APK 输入流")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        stream.use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (isCancelled()) throw CancellationException("任务已取消")
                val n = inp.read(buf)
                if (n < 0) break
                if (n == 0) continue
                digest.update(buf, 0, n)
                total += n
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return total to hex
    }

    private fun requestJson(
        method: String,
        urlStr: String,
        token: String?,
        body: JSONObject?,
        customReadTimeoutMs: Int = readTimeoutMs,
        allowNon2xxJson: Boolean = false,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): Pair<Int, JSONObject> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = customReadTimeoutMs
            if (!token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (body != null) {
                doOutput = true
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        val handle = Closeable { conn.disconnect() }
        onConnectionOpened(handle)
        return try {
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                throw CarHelperApiException(code, "车机接口不允许跨源重定向 (HTTP $code)")
            }
            val text = readResponseText(conn, code)
            val json = try {
                JSONObject(text)
            } catch (_: Exception) {
                JSONObject().put("error", text.ifBlank { "HTTP $code" })
            }
            if (code !in 200..299 && (!allowNon2xxJson || code == 401 || code == 403 || code == 429)) {
                val err = json.optString("error", "请求失败 (HTTP $code)")
                throw CarHelperApiException(code, err)
            }
            code to json
        } finally {
            onConnectionClosed(handle)
            conn.disconnect()
        }
    }

    private fun parseInstallJob(json: JSONObject): CarHelperInstallJobStatus {
        val reportObj = json.optJSONObject("permissionReport")
        val report = if (reportObj != null) {
            val itemsArr = reportObj.optJSONArray("items")
            val items = mutableListOf<PermissionGrantReportItem>()
            if (itemsArr != null) {
                for (i in 0 until itemsArr.length()) {
                    val o = itemsArr.getJSONObject(i)
                    items.add(
                        PermissionGrantReportItem(
                            name = o.optString("name", ""),
                            category = o.optString("category", ""),
                            status = o.optString("status", ""),
                            detail = o.optString("detail", "")
                        )
                    )
                }
            }
            PermissionGrantReportSummary(
                packageName = reportObj.optString("packageName", ""),
                grantedCount = reportObj.optInt("grantedCount", 0),
                skippedCount = reportObj.optInt("skippedCount", 0),
                manualCount = reportObj.optInt("manualCount", 0),
                failedCount = reportObj.optInt("failedCount", 0),
                needsAppRestartHint = reportObj.optBoolean("needsAppRestartHint", false),
                summary = reportObj.optString("summary", ""),
                items = items
            )
        } else {
            null
        }
        return CarHelperInstallJobStatus(
            jobId = json.optString("jobId", ""),
            status = json.optString("status", "FAILED"),
            queuedPosition = json.optInt("queuedPosition", 0),
            packageName = json.optString("packageName", ""),
            via = json.optString("via", ""),
            exitCode = json.optInt("exitCode", -1),
            output = json.optString("output", ""),
            installErrorCode = if (json.has("installErrorCode") && !json.isNull("installErrorCode")) {
                json.optString("installErrorCode").takeIf { it.isNotBlank() }
            } else null,
            message = json.optString("message", ""),
            error = json.optString("error", ""),
            sha256 = json.optString("sha256", ""),
            bytesReceived = json.optLong("bytesReceived", 0L),
            cleanedUp = json.optBoolean("cleanedUp", false),
            permissionReport = report
        )
    }

    private fun readResponseText(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun parseStatus(json: JSONObject): CarHelperStatus {
        val rootObj = json.optJSONObject("rootService") ?: JSONObject()
        val adbObj = json.optJSONObject("adbShell") ?: JSONObject()
        val lanArr = json.optJSONArray("lanAddresses")
        val lanList = mutableListOf<String>()
        if (lanArr != null) {
            for (i in 0 until lanArr.length()) {
                val ip = lanArr.optString(i, "")
                if (ip.isNotBlank()) lanList.add(ip)
            }
        }
        return CarHelperStatus(
            model = json.optString("model", "未知车机"),
            androidId = json.optString("androidId", ""),
            pluginVersion = json.optString("pluginVersion", "1.0.0"),
            port = json.optInt("port", CarHelperStore.DEFAULT_PORT),
            lanAddresses = lanList,
            pairedCount = json.optInt("pairedCount", 0),
            rootServiceState = rootObj.optString("state", "DISCONNECTED"),
            rootServiceUid = if (rootObj.has("uid") && !rootObj.isNull("uid")) rootObj.optInt("uid") else null,
            adbConnected = adbObj.optBoolean("connected", false),
            tlsPort = if (adbObj.has("tlsPort") && !adbObj.isNull("tlsPort")) adbObj.optInt("tlsPort") else null,
            hasPersistentKey = adbObj.optBoolean("hasPersistentKey", false),
            adbKeysState = adbObj.optString("adbKeysState", "PENDING"),
            adbShellUid = if (adbObj.has("uid") && !adbObj.isNull("uid")) adbObj.optInt("uid") else null,
            adbStage = adbObj.optString("stage", "未知"),
            adbLastError = adbObj.optString("lastError", "")
        )
    }

    companion object {
        fun buildUrl(rawHost: String, port: Int, path: String): String {
            val host = LocalApkHttpServer.formatHostForUrl(rawHost)
            return "http://$host:$port$path"
        }
    }
}
