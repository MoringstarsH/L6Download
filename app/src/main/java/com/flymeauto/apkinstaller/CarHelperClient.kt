package com.flymeauto.apkinstaller

import org.json.JSONObject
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
            "EVCC 本机 ADB Shell 已就绪 · 127.0.0.1:${tlsPort ?: "?"} (TLS) · uid=${adbShellUid ?: "?"}"
        } else {
            "EVCC 本机 ADB Shell 未就绪（$adbStage）"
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
    val cleanedUp: Boolean
)

class CarHelperApiException(
    val statusCode: Int,
    message: String
) : IOException(message)

/**
 * 手机端 L6Download 与车机端 L6Helper 受控 HTTP/JSON API 通信客户端。
 */
class CarHelperClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 25_000,
    private val installReadTimeoutMs: Int = 300_000
) {

    fun health(rawHost: String, port: Int): CarHelperHealth {
        val (_, json) = requestJson("GET", buildUrl(rawHost, port, "/api/v1/health"), token = null, body = null)
        return CarHelperHealth(
            service = json.optString("service", ""),
            protocolVersion = json.optInt("protocolVersion", 0),
            pluginVersion = json.optString("pluginVersion", "")
        )
    }

    fun pair(rawHost: String, port: Int, code: String, deviceName: String = "L6Download"): CarHelperPairResponse {
        val payload = JSONObject()
            .put("code", code.trim())
            .put("deviceName", deviceName)
        val (_, json) = requestJson("POST", buildUrl(rawHost, port, "/api/v1/pair"), token = null, body = payload)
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

    fun status(rawHost: String, port: Int, token: String): CarHelperStatus {
        val (_, json) = requestJson("GET", buildUrl(rawHost, port, "/api/v1/status"), token = token, body = null)
        return parseStatus(json)
    }

    fun ensureAdbShell(rawHost: String, port: Int, token: String): CarHelperStatus {
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/adb-shell/ensure"),
            token = token,
            body = JSONObject(),
            customReadTimeoutMs = 60_000
        )
        return parseStatus(json)
    }

    fun listApps(rawHost: String, port: Int, token: String): List<CarHelperAppInfo> {
        val (_, json) = requestJson(
            method = "GET",
            urlStr = buildUrl(rawHost, port, "/api/v1/apps"),
            token = token,
            body = null,
            customReadTimeoutMs = 45_000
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
        allow: Boolean
    ): CarHelperOverlaySetResult {
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("mode", if (allow) "allow" else "default")
        val (_, json) = requestJson(
            method = "POST",
            urlStr = buildUrl(rawHost, port, "/api/v1/overlay/set"),
            token = token,
            body = payload,
            allowNon2xxJson = true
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

    /**
     * 先本地流式计算 SHA-256 与精确字节数，再向 `/api/v1/install` 固定长度流式上传并带进度回报。
     */
    fun installApk(
        rawHost: String,
        port: Int,
        token: String,
        apkName: String,
        openStream: () -> InputStream?,
        isCancelled: () -> Boolean = { false },
        log: (String) -> Unit = {}
    ): CarHelperInstallResult {
        if (isCancelled()) throw CancellationException("任务已取消")

        log("[插件] 正在计算 APK 本地 SHA-256 摘要 ...")
        val (exactSize, sha256Hex) = computeSizeAndSha256(openStream, isCancelled)
        if (exactSize <= 0L) {
            throw IOException("所选 APK 文件为空或无法读取")
        }
        log("[插件] 摘要就绪: ${sha256Hex.take(12)}... (${exactSize} 字节)，正在流式上传至车机插件 ...")

        val url = URL(buildUrl(rawHost, port, "/api/v1/install"))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = installReadTimeoutMs
            doOutput = true
            setFixedLengthStreamingMode(exactSize)
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/vnd.android.package-archive")
            setRequestProperty("X-Apk-Sha256", sha256Hex)
            setRequestProperty("X-Apk-Filename", apkName.replace("\r", "").replace("\n", "").take(120))
        }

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

            log("[插件] 上传完成，正在等待车机端校验 SHA-256 并执行 pm install ...")
            val code = conn.responseCode
            val bodyText = readResponseText(conn, code)
            val json = try {
                JSONObject(bodyText)
            } catch (_: Exception) {
                JSONObject().put("error", bodyText.ifBlank { "HTTP $code" })
            }
            if (code == 401 || code == 403) {
                throw CarHelperApiException(code, json.optString("error", "鉴权或访问被拒绝 (HTTP $code)"))
            }
            return CarHelperInstallResult(
                ok = code in 200..299 && json.optBoolean("ok", false),
                outcome = json.optString("outcome", if (code in 200..299) "SUCCESS" else "FAILED"),
                exitCode = json.optInt("exitCode", if (code in 200..299) 0 else -1),
                output = json.optString("output", ""),
                error = json.optString("error", ""),
                via = json.optString("via", ""),
                sha256 = json.optString("sha256", sha256Hex),
                bytesReceived = json.optLong("bytesReceived", exactSize),
                cleanedUp = json.optBoolean("cleanedUp", false)
            )
        } finally {
            conn.disconnect()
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
        allowNon2xxJson: Boolean = false
    ): Pair<Int, JSONObject> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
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
                outputStream.use { it.write(bytes) }
            }
        }
        return try {
            val code = conn.responseCode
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
            conn.disconnect()
        }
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
