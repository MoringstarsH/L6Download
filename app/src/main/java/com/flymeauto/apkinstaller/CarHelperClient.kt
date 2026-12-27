package com.flymeauto.apkinstaller

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

data class CarHelperCapabilities(
    val apiVersion: Int = 1,
    val asyncInstall: Boolean = false,
    val grantAllPermissions: Boolean = false,
    val requestDedup: Boolean = false
)

data class CarHelperHealth(
    val service: String,
    val protocolVersion: Int,
    val pluginVersion: String,
    val apiVersion: Int = 1,
    val serverIdentity: String = "",
    val capabilities: CarHelperCapabilities = CarHelperCapabilities(),
    val ok: Boolean = false
)

data class CarHelperPairResponse(
    val token: String,
    val deviceId: String,
    val protocolVersion: Int,
    val androidId: String = "",
    val serverIdentity: String = "",
    val apiVersion: Int = 1,
    val capabilities: CarHelperCapabilities = CarHelperCapabilities()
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
    val adbLastError: String,
    val apiVersion: Int = 1,
    val serverIdentity: String = "",
    val capabilities: CarHelperCapabilities = CarHelperCapabilities()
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

open class CarHelperApiException(
    val statusCode: Int,
    message: String
) : IOException(message)

class CarHelperIdentityMismatchException(
    message: String,
    val afterAccepted: Boolean = false
) : CarHelperApiException(409, message)

/**
 * 手机端 L6Download 与车机端 L6Helper 受控 HTTP/JSON API 通信客户端：
 * - S01: 彻底移除裸 token 入口，全部鉴权接口强制绑定 CarHelperPairing（校验 host/port + 车机设备身份），严禁向未匹配目标发送凭证；
 * - S13: 上传前生成 X-Install-Request-Id 支持去重，丢 202 或轮询遇 401/403/404 均判 UNCERTAIN（401 并行触发重配），终态严格核对 jobId/sha256/bytes，缺失 status 绝不默认 FAILED；
 * - S14: 显式解析能力集，HTTP 202 缺有效 jobId 立即判异常，仅 SUCCEEDED 返回成功；
 * - S15: 摘要读取流与活跃 HttpURLConnection 纳入统一取消范围；
 * - T01: 轮询区分排队时限与执行时限。
 */
class CarHelperClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 25_000,
    private val installReadTimeoutMs: Int = 300_000,
    private val pollIntervalMs: Long = 1_500L,
    private val maxPollDurationMs: Long = 1_000_000L,
    private val maxQueueWaitDurationMs: Long = 600_000L,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    fun health(
        rawHost: String,
        port: Int,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperHealth {
        val resp = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/health"),
            pairing = null,
            body = null,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val json = resp.json
        val caps = parseCapabilities(json)
        val identity = json.optString("serverIdentity", resp.serverIdentityHeader).trim()
        val okFlag = json.opt("ok") == true
        if (!okFlag || json.has("error") || (resp.serverIdentityHeader.isNotBlank() &&
                !resp.serverIdentityHeader.equals(identity, ignoreCase = true))) {
            throw CarHelperIdentityMismatchException("车机身份预检响应异常，已拒绝发送配对凭证")
        }
        return CarHelperHealth(
            service = json.optString("service", ""),
            protocolVersion = json.optInt("protocolVersion", 0),
            pluginVersion = json.optString("pluginVersion", ""),
            apiVersion = json.optInt("apiVersion", caps.apiVersion),
            serverIdentity = identity,
            capabilities = caps,
            ok = okFlag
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
        val resp = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/pair"),
            pairing = null,
            body = payload,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val json = resp.json
        val token = json.optString("token", "")
        if (token.length < 32) {
            throw CarHelperApiException(500, "车机未返回有效 Bearer Token")
        }
        val androidId = json.optString("androidId", "").trim()
        val serverIdentity = json.optString("serverIdentity", resp.serverIdentityHeader).trim()
            .ifBlank { CarHelperPairing.computeServerIdentity(androidId) }
        val caps = parseCapabilities(json)
        return CarHelperPairResponse(
            token = token,
            deviceId = json.optString("deviceId", ""),
            protocolVersion = json.optInt("protocolVersion", 1),
            androidId = androidId,
            serverIdentity = serverIdentity,
            apiVersion = json.optInt("apiVersion", caps.apiVersion),
            capabilities = caps
        )
    }

    fun status(
        rawHost: String,
        port: Int,
        pairing: CarHelperPairing,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperStatus {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val resp = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/status"),
            pairing = pairing,
            body = null,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val status = parseStatus(resp.json, resp.serverIdentityHeader)
        verifyObservedIdentity(pairing, status.androidId, status.serverIdentity)
        return status
    }

    fun ensureAdbShell(
        rawHost: String,
        port: Int,
        pairing: CarHelperPairing,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperStatus {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val resp = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/adb-shell/ensure"),
            pairing = pairing,
            body = JSONObject(),
            customReadTimeoutMs = 60_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        val status = parseStatus(resp.json, resp.serverIdentityHeader)
        verifyObservedIdentity(pairing, status.androidId, status.serverIdentity)
        return status
    }

    fun listApps(
        rawHost: String,
        port: Int,
        pairing: CarHelperPairing,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): List<CarHelperAppInfo> {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val resp = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/apps"),
            pairing = pairing,
            body = null,
            customReadTimeoutMs = 45_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        verifyResponseIdentityHeader(pairing, resp.serverIdentityHeader)
        val arr = resp.json.optJSONArray("apps") ?: return emptyList()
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
        pairing: CarHelperPairing,
        packageName: String,
        allow: Boolean,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperOverlaySetResult {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("mode", if (allow) "allow" else "default")
        val resp = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/overlay/set"),
            pairing = pairing,
            body = payload,
            allowNon2xxJson = true,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        verifyResponseIdentityHeader(pairing, resp.serverIdentityHeader)
        val json = resp.json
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
        pairing: CarHelperPairing,
        packageName: String,
        permission: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperPermissionResult {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("permission", permission)
        val resp = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/permission/grant"),
            pairing = pairing,
            body = payload,
            allowNon2xxJson = true,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        verifyResponseIdentityHeader(pairing, resp.serverIdentityHeader)
        val json = resp.json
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
        pairing: CarHelperPairing,
        jobId: String,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): CarHelperInstallJobStatus {
        requireBoundPairing(rawHost, port, pairing)
        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val resp = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/install/jobs/$jobId"),
            pairing = pairing,
            body = null,
            customReadTimeoutMs = 15_000,
            onConnectionOpened = onConnectionOpened,
            onConnectionClosed = onConnectionClosed
        )
        verifyResponseIdentityHeader(pairing, resp.serverIdentityHeader)
        if (resp.statusCode != 200) throw java.net.ProtocolException("轮询安装任务要求 HTTP 200")
        return parseInstallJob(resp.json)
    }

    /**
     * 先本地流式计算 SHA-256 与精确字节数，再向 `/api/v1/install` 固定长度流式上传（附带 X-Install-Request-Id）；
     * 若车机返回 HTTP 202 + 合法 jobId，则轮询 `/api/v1/install/jobs/<jobId>` 直至终态。
     */
    fun installApk(
        rawHost: String,
        port: Int,
        pairing: CarHelperPairing,
        apkName: String,
        openStream: () -> InputStream?,
        grantAllPermissions: Boolean = false,
        isCancelled: () -> Boolean = { false },
        log: (String) -> Unit = {},
        onStageUpdate: (String) -> Unit = {},
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {},
        expectedSha256: String? = null,
        onUnauthorized: (() -> Unit)? = null,
        requestId: String = generateRequestId()
    ): CarHelperInstallResult {
        if (isCancelled()) throw CancellationException("任务已取消")
        requireBoundPairing(rawHost, port, pairing)

        log("[插件] 正在计算 APK 本地 SHA-256 摘要 ...")
        val (exactSize, sha256Hex) = computeSizeAndSha256(
            openStream = openStream,
            isCancelled = isCancelled,
            onStreamOpened = onConnectionOpened,
            onStreamClosed = onConnectionClosed
        )
        if (expectedSha256 != null && !expectedSha256.equals(sha256Hex, ignoreCase = true)) {
            throw IOException("快照摘要不符")
        }
        if (exactSize <= 0L) {
            throw IOException("所选 APK 文件为空或无法读取")
        }
        log("[插件] 摘要就绪: ${sha256Hex.take(12)}... (${exactSize} 字节, reqId=$requestId)，正在流式上传至车机插件 ...")
        onStageUpdate("正在上传 APK 至车机...")

        verifyPreflightIdentity(rawHost, port, pairing, onConnectionOpened, onConnectionClosed)
        val url = URL(buildUrl(rawHost, port, "/api/v1/install"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = installReadTimeoutMs
            doOutput = true
            setFixedLengthStreamingMode(exactSize)
            setRequestProperty("X-Async-Install", "1")
            setRequestProperty("Content-Type", "application/vnd.android.package-archive")
            setRequestProperty("X-Apk-Sha256", sha256Hex)
            setRequestProperty("X-Apk-Filename", apkName.replace("\r", "").replace("\n", "").take(120))
            setRequestProperty("X-Grant-All-Permissions", grantAllPermissions.toString())
            setRequestProperty("X-Install-Request-Id", requestId)
        }
        val handle = Closeable { conn.disconnect() }
        onConnectionOpened(handle)

        val responseCode: Int
        val responseJson: JSONObject
        val serverIdentityHeader: String
        var uploadCompleted = false
        try {
            val stream = openStream() ?: throw IOException("无法重新打开 APK 输入流")
            onConnectionOpened(stream)
            try {
                stream.use { inp ->
                    conn.authorize(pairing)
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
                        uploadCompleted = (sent == exactSize)
                    }
                }
            } finally {
                onConnectionClosed(stream)
            }

            log("[插件] 上传完成，正在等待车机端校验 SHA-256 ...")
            responseCode = try {
                conn.responseCode
            } catch (e: IOException) {
                if (uploadCompleted) {
                    // S13: 上传已完成但丢 202 响应 -> 返回 UNCERTAIN，绝不谎报未进安装
                    val msg = "APK 已上传完成，但等待车机受理回执 (HTTP 202) 时连接中断（requestId=$requestId）：${e.message ?: e.javaClass.simpleName}。任务可能已入队，请在车机核实。"
                    log("[插件] ⚠️ $msg")
                    return CarHelperInstallResult(
                        ok = false,
                        outcome = "UNCERTAIN",
                        exitCode = -1,
                        output = "",
                        error = msg,
                        via = "car_helper_queue",
                        sha256 = sha256Hex,
                        bytesReceived = exactSize,
                        cleanedUp = false,
                        uncertain = true
                    )
                }
                throw e
            }
            if (responseCode in 300..399) {
                throw CarHelperApiException(responseCode, "车机接口不允许跨源重定向 (HTTP $responseCode)")
            }
            serverIdentityHeader = conn.getHeaderField("X-Car-Server-Identity")?.trim().orEmpty()
            val bodyText = try {
                readResponseText(conn, responseCode)
            } catch (e: IOException) {
                if (uploadCompleted && responseCode == 202) {
                    val msg = "车机已受理安装 (HTTP 202) 但读取回执正文中断（requestId=$requestId）：${e.message}，请在车机核实。"
                    log("[插件] ⚠️ $msg")
                    return CarHelperInstallResult(
                        ok = false,
                        outcome = "UNCERTAIN",
                        exitCode = -1,
                        output = "",
                        error = msg,
                        via = "car_helper_queue",
                        sha256 = sha256Hex,
                        bytesReceived = exactSize,
                        cleanedUp = false,
                        uncertain = true
                    )
                }
                throw e
            }
            responseJson = try {
                JSONObject(bodyText)
            } catch (_: Exception) {
                JSONObject().put("error", bodyText.ifBlank { "HTTP $responseCode" })
            }
        } finally {
            onConnectionClosed(handle)
            conn.disconnect()
        }

        // S14 / S13: HTTP 202 表示车机已受理入队，此后任何身份/字段异常都必须保留为 UNCERTAIN，绝不可误报为未进入安装
        if (responseCode == 202) {
            val identityErr = try {
                verifyResponseIdentityHeader(pairing, serverIdentityHeader)
                val bodyIdentity = responseJson.optString("serverIdentity", "").trim()
                if (bodyIdentity.isNotEmpty()) {
                    verifyResponseIdentityHeader(pairing, bodyIdentity)
                }
                null
            } catch (e: CarHelperIdentityMismatchException) {
                onUnauthorized?.invoke()
                e.message ?: "车机响应身份标识不匹配"
            }
            if (identityErr != null) {
                val msg = "车机已返回 HTTP 202 受理入队，但响应身份校验异常（requestId=$requestId）：$identityErr。任务可能已入队，请在车机核实并重新配对。"
                log("[插件] ⚠️ $msg")
                return CarHelperInstallResult(
                    ok = false,
                    outcome = "UNCERTAIN",
                    exitCode = -1,
                    output = "",
                    error = msg,
                    via = "car_helper_queue",
                    sha256 = sha256Hex,
                    bytesReceived = exactSize,
                    cleanedUp = false,
                    jobId = responseJson.optString("jobId", "").trim().takeIf { JOB_ID_REGEX.matches(it) },
                    uncertain = true
                )
            }
            val jobId = responseJson.optString("jobId", "").trim()
            val rawStatus202 = responseJson.optString("status", "").trim().uppercase()
            val bodySha202 = responseJson.optString("sha256", "").trim()
            val bodyBytes202 = if (responseJson.has("bytesReceived") && !responseJson.isNull("bytesReceived")) {
                responseJson.optLong("bytesReceived", -1L)
            } else {
                null
            }
            val fieldAnomaly = when {
                !JOB_ID_REGEX.matches(jobId) -> "缺失有效 jobId"
                rawStatus202.isNotEmpty() && rawStatus202 !in VALID_JOB_STATUSES -> "status 字段异常 ($rawStatus202)"
                bodySha202.isNotEmpty() && !bodySha202.equals(sha256Hex, ignoreCase = true) -> "回执摘要不匹配"
                bodyBytes202 != null && bodyBytes202 != exactSize -> "回执字节数不匹配 ($bodyBytes202/$exactSize)"
                else -> null
            }
            if (fieldAnomaly != null) {
                val msg = "车机返回 HTTP 202 异步受理但响应字段异常（$fieldAnomaly, requestId=$requestId），结果未确认，请先升级车机插件并在车机核实。"
                log("[插件] ⚠️ $msg")
                return CarHelperInstallResult(
                    ok = false,
                    outcome = "UNCERTAIN",
                    exitCode = -1,
                    output = "",
                    error = msg,
                    via = "car_helper_queue",
                    sha256 = sha256Hex,
                    bytesReceived = exactSize,
                    cleanedUp = false,
                    jobId = jobId.takeIf { JOB_ID_REGEX.matches(it) },
                    uncertain = true
                )
            }
            val initialPos = responseJson.optInt("queuedPosition", 1)
            val initMsg = if (initialPos <= 1) "已上传，排队等待车机安装..." else "已上传，排队等待（第 $initialPos 位）..."
            log("[插件] $initMsg (jobId=$jobId)")
            onStageUpdate(initMsg)
            return try {
                pollInstallJobUntilTerminal(
                    rawHost = rawHost,
                    port = port,
                    pairing = pairing,
                    jobId = jobId,
                    expectedSha = sha256Hex,
                    exactSize = exactSize,
                    isCancelled = isCancelled,
                    log = log,
                    onStageUpdate = onStageUpdate,
                    onConnectionOpened = onConnectionOpened,
                    onConnectionClosed = onConnectionClosed,
                    onUnauthorized = onUnauthorized
                )
            } catch (e: Exception) {
                CarHelperInstallResult(
                    ok = false, outcome = "UNCERTAIN", exitCode = -1, output = "",
                    error = "车机已受理任务 ($jobId)，轮询异常，结果未确认，请在车机核实：${e.message}",
                    via = "car_helper_queue", sha256 = sha256Hex, bytesReceived = exactSize,
                    cleanedUp = false, jobId = jobId, uncertain = true
                )
            }
        }

        verifyResponseIdentityHeader(pairing, serverIdentityHeader)

        if (responseCode == 401 || responseCode == 403 || responseCode == 409 || responseCode == 429 || responseCode == 507) {
            throw CarHelperApiException(responseCode, responseJson.optString("error", "请求被车机拒绝 (HTTP $responseCode)"))
        }

        // 兼容旧版同步响应（L6Helper 1.0.x）：仅允许 HTTP 200 且明确 outcome=SUCCESS/SUCCEEDED + ok=true
        if (responseCode != 200) {
            val err = responseJson.optString("error", "车机返回异常 HTTP $responseCode")
            return CarHelperInstallResult(
                ok = false,
                outcome = "FAILED",
                exitCode = responseJson.optInt("exitCode", -1),
                output = responseJson.optString("output", ""),
                error = err,
                via = responseJson.optString("via", ""),
                sha256 = responseJson.optString("sha256", sha256Hex),
                bytesReceived = responseJson.optLong("bytesReceived", exactSize),
                cleanedUp = responseJson.optBoolean("cleanedUp", false),
                installErrorCode = InstallErrorTranslator.extractErrorCode(responseJson.optString("output", ""))
            )
        }

        val rawOutput = responseJson.optString("output", "")
        val rawOutcome = responseJson.optString("outcome", "").trim().uppercase()
        val rawStatus = responseJson.optString("status", "").trim().uppercase()
        if (rawStatus == "QUEUED" || rawStatus == "INSTALLING" || rawStatus == "GRANTING_PERMISSIONS") {
            val msg = "车机返回非终态响应 ($rawStatus)，请先升级车机插件后重试并在车机核实。"
            return CarHelperInstallResult(
                ok = false,
                outcome = "UNCERTAIN",
                exitCode = -1,
                output = rawOutput,
                error = msg,
                via = responseJson.optString("via", ""),
                sha256 = sha256Hex,
                bytesReceived = exactSize,
                cleanedUp = false,
                uncertain = true
            )
        }
        val errCode = InstallErrorTranslator.extractErrorCode(rawOutput)
        val ok = responseJson.optBoolean("ok", false) &&
            (rawOutcome == "SUCCESS" || rawOutcome == "SUCCEEDED" || rawStatus == "SUCCEEDED")
        if (grantAllPermissions && ok && !responseJson.has("permissionReport")) {
            log("[插件] ⚠️ 当前车机插件为旧版同步协议，不支持自动赋予应用全部权限，建议前往「车机插件」一键升级至新版 L6Helper。")
        }
        return CarHelperInstallResult(
            ok = ok,
            outcome = if (ok) "SUCCESS" else "FAILED",
            exitCode = responseJson.optInt("exitCode", if (ok) 0 else -1),
            output = rawOutput,
            error = responseJson.optString("error", if (ok) "" else "车机插件返回失败"),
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
        pairing: CarHelperPairing,
        jobId: String,
        expectedSha: String,
        exactSize: Long,
        isCancelled: () -> Boolean,
        log: (String) -> Unit,
        onStageUpdate: (String) -> Unit,
        onConnectionOpened: (Closeable) -> Unit,
        onConnectionClosed: (Closeable) -> Unit,
        onUnauthorized: (() -> Unit)? = null
    ): CarHelperInstallResult {
        // T01: 区分排队时限与执行时限
        val queueDeadline = clockMs() + maxQueueWaitDurationMs
        var executionDeadline: Long? = null
        var lastStatus = ""
        var lastQueuedPos = -1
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

            val now = clockMs()
            val execDl = executionDeadline
            if (execDl != null && now > execDl) {
                val msg = "轮询车机安装执行阶段 ($jobId) 超时，车机端可能仍在继续安装，请在车机核实"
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
            if (execDl == null && now > queueDeadline) {
                val msg = "等待车机安装队列排队 ($jobId) 超时，任务仍在车机队列中，请在车机核实"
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
                    pairing = pairing,
                    jobId = jobId,
                    onConnectionOpened = onConnectionOpened,
                    onConnectionClosed = onConnectionClosed
                )
                if (st.jobId != jobId) throw java.net.ProtocolException("轮询任务编号缺失或不匹配")
                consecutiveErrors = 0
                st
            } catch (e: CarHelperIdentityMismatchException) {
                val msg = "轮询安装任务 ($jobId) 时车机设备身份不匹配（${e.message}），已停止等待，请在车机核实并重新配对"
                log("[插件] ⚠️ $msg")
                onUnauthorized?.invoke()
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
            } catch (e: java.net.ProtocolException) {
                throw e
            } catch (e: CarHelperApiException) {
                if (e.statusCode in 200..299) throw e
                // S13: 任务已入队后轮询遇 401/403/404 均返回 UNCERTAIN（绝不谎报未进安装），401 并行触发重配
                if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 404) {
                    if (e.statusCode == 401) {
                        onUnauthorized?.invoke()
                    }
                    val detailHint = when (e.statusCode) {
                        401 -> "车机配对凭证已失效 (HTTP 401)，已触发重新配对"
                        403 -> "轮询进度被车机拒绝 (HTTP 403)"
                        else -> "车机未返回任务记录 (HTTP 404，可能服务已重启或记录已清理)"
                    }
                    val msg = "安装任务 ($jobId) 已在车机入队，但$detailHint，结果未确认，请在车机核实"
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
                    val msg = "轮询车机安装进度连接中断或响应异常（任务 $jobId 已在车机入队，结果未确认）: ${e.message}"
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
                // T01: 进入执行阶段后开始独立计算执行时限
                if (executionDeadline == null && job.status != "QUEUED") {
                    executionDeadline = clockMs() + maxPollDurationMs
                }

                val posChanged = job.status == "QUEUED" && job.queuedPosition != lastQueuedPos
                if (job.status != lastStatus || posChanged) {
                    lastStatus = job.status
                    lastQueuedPos = job.queuedPosition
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
                    // S13: 终态严格核对 jobId、摘要与字节数，任一不符判 UNCERTAIN
                    val idMatches = job.jobId == jobId
                    val shaMatches = job.sha256.equals(expectedSha, ignoreCase = true)
                    val bytesMatch = job.bytesReceived == exactSize
                    if (!idMatches || !shaMatches || !bytesMatch) {
                        val msg = "车机终态回执校验不匹配（jobId=${job.jobId}/$jobId, sha=${job.sha256.take(8)}/${expectedSha.take(8)}, bytes=${job.bytesReceived}/$exactSize），结果未确认，请在车机核实"
                        log("[插件] ⚠️ $msg")
                        return CarHelperInstallResult(
                            ok = false,
                            outcome = "UNCERTAIN",
                            exitCode = -1,
                            output = job.output,
                            error = msg,
                            via = job.via,
                            sha256 = expectedSha,
                            bytesReceived = exactSize,
                            cleanedUp = false,
                            jobId = jobId,
                            uncertain = true
                        )
                    }

                    // S14: 仅 SUCCEEDED 返回安装成功
                    val succeeded = job.status == "SUCCEEDED"
                    return CarHelperInstallResult(
                        ok = succeeded,
                        outcome = when (job.status) {
                            "SUCCEEDED" -> "SUCCESS"
                            "UNCERTAIN" -> "UNCERTAIN"
                            else -> "FAILED"
                        },
                        exitCode = job.exitCode,
                        output = job.output,
                        error = job.error.ifBlank { if (succeeded) "" else job.message },
                        via = job.via,
                        sha256 = job.sha256,
                        bytesReceived = job.bytesReceived,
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

    private fun requireBoundPairing(rawHost: String, port: Int, pairing: CarHelperPairing) {
        if (!pairing.matchesTarget(rawHost, port)) {
            throw CarHelperApiException(
                403,
                "目标地址 (${LocalApkHttpServer.normalizeHost(rawHost)}:$port) 与配对凭证 (${pairing.host}:${pairing.port}) 不匹配，已禁止发送凭证，请重新配对"
            )
        }
        val expectedIdentity = pairing.serverIdentity.ifBlank {
            CarHelperPairing.computeServerIdentity(pairing.carAndroidId)
        }
        if (!Regex("[0-9a-fA-F]{24}").matches(expectedIdentity) ||
            (pairing.carAndroidId.isNotBlank() &&
                !CarHelperPairing.computeServerIdentity(pairing.carAndroidId).equals(expectedIdentity, ignoreCase = true))) {
            throw CarHelperIdentityMismatchException("缺少车机身份，已拒绝发送配对凭证，请重新配对")
        }
    }

    /**
     * S01: 所有鉴权请求在发送 Bearer Token 前先通过无鉴权 /api/v1/health 复核车机身份；
     * 若目标 IP:端口已换为另一台车机，立即拒绝且绝不发送明文 Bearer Token。
     */
    private fun verifyPreflightIdentity(
        rawHost: String,
        port: Int,
        pairing: CarHelperPairing,
        onConnectionOpened: (Closeable) -> Unit,
        onConnectionClosed: (Closeable) -> Unit
    ) {
        val expectedIdentity = pairing.serverIdentity.ifBlank { CarHelperPairing.computeServerIdentity(pairing.carAndroidId) }
        val h = health(rawHost, port, onConnectionOpened, onConnectionClosed)
        if (!h.ok || !h.serverIdentity.equals(expectedIdentity, ignoreCase = true)) {
            throw CarHelperIdentityMismatchException(
                "目标车机设备身份不匹配（已拒绝发送配对凭证），疑似更换了车机或同 IP 被其他设备占用，请重新配对"
            )
        }
    }

    private fun verifyObservedIdentity(
        pairing: CarHelperPairing,
        observedAndroidId: String?,
        observedServerIdentity: String?
    ) {
        if (!pairing.matchesServerIdentity(observedAndroidId, observedServerIdentity)) {
            throw CarHelperIdentityMismatchException(
                "车机设备身份不匹配（期望 androidId=${pairing.carAndroidId.ifBlank { pairing.serverIdentity }}，实际=${observedAndroidId.orEmpty().ifBlank { observedServerIdentity.orEmpty() }}），请重新配对"
            )
        }
    }

    private fun verifyResponseIdentityHeader(pairing: CarHelperPairing, headerIdentity: String) {
        val expected = pairing.serverIdentity.ifBlank {
            CarHelperPairing.computeServerIdentity(pairing.carAndroidId)
        }
        if (expected.isNotBlank() && headerIdentity.isNotBlank() && !expected.equals(headerIdentity, ignoreCase = true)) {
            throw CarHelperIdentityMismatchException(
                "车机响应身份标识不匹配，已阻断当前操作，请重新配对"
            )
        }
    }

    private fun computeSizeAndSha256(
        openStream: () -> InputStream?,
        isCancelled: () -> Boolean,
        onStreamOpened: (Closeable) -> Unit = {},
        onStreamClosed: (Closeable) -> Unit = {}
    ): Pair<Long, String> {
        val stream = openStream() ?: throw IOException("无法打开 APK 输入流")
        onStreamOpened(stream)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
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
        } finally {
            onStreamClosed(stream)
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return total to hex
    }

    private data class JsonHttpResponse(
        val statusCode: Int,
        val json: JSONObject,
        val serverIdentityHeader: String
    )

    private fun HttpURLConnection.authorize(pairing: CarHelperPairing) {
        CarHelperStore.authorize(pairing) { token -> setRequestProperty("Authorization", "Bearer $token") }
    }

    private fun requestJson(
        method: String,
        urlStr: String,
        pairing: CarHelperPairing?,
        body: JSONObject?,
        customReadTimeoutMs: Int = readTimeoutMs,
        allowNon2xxJson: Boolean = false,
        onConnectionOpened: (Closeable) -> Unit = {},
        onConnectionClosed: (Closeable) -> Unit = {}
    ): JsonHttpResponse {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = customReadTimeoutMs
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
            if (pairing != null) conn.authorize(pairing)
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                throw CarHelperApiException(code, "车机接口不允许跨源重定向 (HTTP $code)")
            }
            val identityHeader = conn.getHeaderField("X-Car-Server-Identity")?.trim().orEmpty()
            val text = readResponseText(conn, code)
            val json = try {
                JSONObject(text)
            } catch (_: Exception) {
                if (code in 200..299) {
                    throw CarHelperApiException(code, "车机返回非 JSON 响应 (HTTP $code): ${text.take(120)}")
                }
                JSONObject().put("error", text.ifBlank { "HTTP $code" })
            }
            if (code !in 200..299 && (!allowNon2xxJson || code == 401 || code == 403 || code == 429)) {
                val err = json.optString("error", "请求失败 (HTTP $code)")
                throw CarHelperApiException(code, err)
            }
            JsonHttpResponse(code, json, identityHeader)
        } finally {
            onConnectionClosed(handle)
            conn.disconnect()
        }
    }

    internal fun parseInstallJob(json: JSONObject): CarHelperInstallJobStatus {
        // S13: 缺失或非法 status 绝不默认 FAILED，直接抛异常交由轮询判定异常/UNCERTAIN
        val rawStatus = json.opt("status") as? String ?: ""
        if (rawStatus !in VALID_JOB_STATUSES) {
            throw java.net.ProtocolException("车机安装任务响应缺少合法 status 字段: '${rawStatus.ifBlank { "<missing>" }}'")
        }
        fun invalid(field: String): Nothing = throw java.net.ProtocolException("轮询字段缺失或非法: $field")
        val jobId = (json.opt("jobId") as? String)?.takeIf { it.isNotBlank() } ?: invalid("jobId")
        val ok = json.opt("ok") as? Boolean ?: invalid("ok")
        val exitCode = json.opt("exitCode") as? Int ?: invalid("exitCode")
        val sha = (json.opt("sha256") as? String)?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
            ?: invalid("sha256")
        val bytes = when (val value = json.opt("bytesReceived")) {
            is Long -> value
            is Int -> value.toLong()
            else -> invalid("bytesReceived")
        }
        if (bytes <= 0) invalid("bytesReceived")
        val cleaned = json.opt("cleanedUp") as? Boolean ?: invalid("cleanedUp")
        if (json.has("queuedPosition") && json.opt("queuedPosition") !is Int) invalid("queuedPosition")
        if (rawStatus == "SUCCEEDED" && (!ok || exitCode != 0)) invalid("SUCCEEDED / ok / exitCode")
        val reportObj = json.optJSONObject("permissionReport")
        if (!json.isNull("permissionReport") && reportObj == null) {
            throw java.net.ProtocolException("permissionReport 格式异常")
        }
        val report = if (reportObj != null) {
            val itemsArr = reportObj.optJSONArray("items")
                ?: throw java.net.ProtocolException("permissionReport.items 缺失或格式异常")
            val items = mutableListOf<PermissionGrantReportItem>()
            for (i in 0 until itemsArr.length()) {
                val o = itemsArr.optJSONObject(i)
                    ?: throw java.net.ProtocolException("permissionReport.items[$i] 格式异常")
                fun field(key: String) = o.opt(key) as? String
                    ?: throw java.net.ProtocolException("permissionReport.items[$i].$key 缺失或格式异常")
                val item = PermissionGrantReportItem(
                    name = field("name"), category = field("category"),
                    status = field("status"), detail = field("detail")
                )
                if (i < MAX_REPORT_ITEMS) items.add(item)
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
            jobId = jobId,
            status = rawStatus,
            queuedPosition = json.optInt("queuedPosition", 0),
            packageName = json.optString("packageName", ""),
            via = json.optString("via", ""),
            exitCode = exitCode,
            output = json.optString("output", ""),
            installErrorCode = if (json.has("installErrorCode") && !json.isNull("installErrorCode")) {
                json.optString("installErrorCode").takeIf { it.isNotBlank() }
            } else null,
            message = json.optString("message", ""),
            error = json.optString("error", ""),
            sha256 = sha.lowercase(),
            bytesReceived = bytes,
            cleanedUp = cleaned,
            permissionReport = report
        )
    }

    private fun readResponseText(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun parseCapabilities(json: JSONObject): CarHelperCapabilities {
        val capObj = json.optJSONObject("capabilities")
        val topApi = json.optInt("apiVersion", 1)
        return if (capObj != null) {
            CarHelperCapabilities(
                apiVersion = capObj.optInt("apiVersion", topApi),
                asyncInstall = capObj.optBoolean("asyncInstall", false),
                grantAllPermissions = capObj.optBoolean("grantAllPermissions", false),
                requestDedup = capObj.optBoolean("requestDedup", false)
            )
        } else {
            CarHelperCapabilities(apiVersion = topApi)
        }
    }

    private fun parseStatus(json: JSONObject, identityHeader: String): CarHelperStatus {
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
        val caps = parseCapabilities(json)
        val androidId = json.optString("androidId", "").trim()
        val serverIdentity = json.optString("serverIdentity", identityHeader).trim()
            .ifBlank { CarHelperPairing.computeServerIdentity(androidId) }
        return CarHelperStatus(
            model = json.optString("model", "未知车机"),
            androidId = androidId,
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
            adbLastError = adbObj.optString("lastError", ""),
            apiVersion = json.optInt("apiVersion", caps.apiVersion),
            serverIdentity = serverIdentity,
            capabilities = caps
        )
    }

    companion object {
        private const val MAX_REPORT_ITEMS = 128
        private val JOB_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{4,40}$""")
        private val VALID_JOB_STATUSES = setOf(
            "QUEUED",
            "INSTALLING",
            "GRANTING_PERMISSIONS",
            "SUCCEEDED",
            "FAILED",
            "UNCERTAIN"
        )

        fun generateRequestId(): String = "req_" + UUID.randomUUID().toString().replace("-", "").take(16)

        fun buildUrl(rawHost: String, port: Int, path: String): String {
            val host = LocalApkHttpServer.formatHostForUrl(rawHost)
            return "http://$host:$port$path"
        }
    }
}
