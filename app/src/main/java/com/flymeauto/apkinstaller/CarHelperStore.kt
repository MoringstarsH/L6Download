package com.flymeauto.apkinstaller

import android.content.Context
import org.json.JSONObject
import java.io.File

data class CarHelperPairing(
    val host: String,
    val port: Int,
    val token: String,
    val deviceId: String,
    val pairedAtMs: Long
) {
    /**
     * 严格校验当前配对凭证是否绑定到目标车机的地址与端口，防止切车或切端口时误发旧 Bearer Token。
     */
    fun matchesTarget(targetHost: String, targetPort: Int): Boolean {
        val boundHost = LocalApkHttpServer.normalizeHost(host).lowercase()
        val desiredHost = LocalApkHttpServer.normalizeHost(targetHost).lowercase()
        return boundHost.isNotBlank() &&
            boundHost == desiredHost &&
            port == targetPort &&
            token.length >= 32 &&
            deviceId.isNotBlank()
    }
}

/**
 * 持久化车机插件（L6Helper）配对凭证于 noBackupFilesDir（禁止云备份与换机迁移，0600 权限）。
 */
class CarHelperStore(
    private val file: File
) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    @Synchronized
    fun load(): CarHelperPairing? {
        if (!file.exists()) return null
        return try {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) return null
            val obj = JSONObject(text)
            val host = LocalApkHttpServer.normalizeHost(obj.optString("host", ""))
            val port = obj.optInt("port", DEFAULT_PORT)
            val token = obj.optString("token", "")
            val deviceId = obj.optString("deviceId", "")
            val pairedAtMs = obj.optLong("pairedAtMs", 0L)
            if (token.length < 32 || port !in 1..65535) return null
            CarHelperPairing(host, port, token, deviceId, pairedAtMs)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun loadForTarget(targetHost: String, targetPort: Int): CarHelperPairing? {
        val pairing = load() ?: return null
        return if (pairing.matchesTarget(targetHost, targetPort)) pairing else null
    }

    @Synchronized
    fun save(pairing: CarHelperPairing) {
        file.parentFile?.mkdirs()
        val obj = JSONObject()
            .put("host", LocalApkHttpServer.normalizeHost(pairing.host))
            .put("port", pairing.port)
            .put("token", pairing.token)
            .put("deviceId", pairing.deviceId)
            .put("pairedAtMs", pairing.pairedAtMs)
        file.writeText(obj.toString(), Charsets.UTF_8)
        AdbIdentityStore.restrictPermissions(file)
    }

    @Synchronized
    fun clear() {
        if (file.exists()) {
            file.delete()
        }
    }

    companion object {
        const val FILE_NAME = "car_helper_auth.json"
        const val DEFAULT_PORT = 18623
    }
}
