package com.flymeauto.apkinstaller

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

data class CarHelperPairing(
    val host: String,
    val port: Int,
    val token: String,
    val deviceId: String,
    val pairedAtMs: Long,
    val carAndroidId: String = "",
    val serverIdentity: String = computeServerIdentity(carAndroidId)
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

    /**
     * S01: 核对车机返回的真实 androidId / serverIdentity 是否与配对时记录的目标车机一致。
     * 若配对凭证已记录服务端身份但实测不匹配（如 DHCP 复用同 IP 换了另一台车机），必须拒绝继续操作并要求重配。
     */
    fun matchesServerIdentity(observedAndroidId: String?, observedServerIdentity: String? = null): Boolean {
        val expectedIdentity = serverIdentity.ifBlank { computeServerIdentity(carAndroidId) }
        val cleanObservedIdentity = observedServerIdentity?.trim().orEmpty()
        val cleanObservedAndroidId = observedAndroidId?.trim().orEmpty()

        if (carAndroidId.isNotBlank()) {
            if (cleanObservedAndroidId.isNotEmpty()) {
                if (!carAndroidId.equals(cleanObservedAndroidId, ignoreCase = true)) return false
            } else if (cleanObservedIdentity.isNotEmpty() && expectedIdentity.isNotEmpty()) {
                if (!expectedIdentity.equals(cleanObservedIdentity, ignoreCase = true)) return false
            } else {
                return false
            }
        }
        if (expectedIdentity.isNotBlank() && cleanObservedIdentity.isNotEmpty()) {
            if (!expectedIdentity.equals(cleanObservedIdentity, ignoreCase = true)) return false
        }
        return true
    }

    companion object {
        fun computeServerIdentity(androidId: String): String {
            val clean = androidId.trim()
            if (clean.isEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("l6helper-car:$clean".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(24)
        }
    }
}

/**
 * 持久化车机插件（L6Helper）配对凭证于 noBackupFilesDir（禁止云备份与换机迁移，0600 权限）。
 * S17: 写入采用同目录临时文件原子替换；clear() 严格校验删除结果，失败明确抛错并阻断继续复用旧凭证。
 */
class CarHelperStore(
    private val file: File
) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    @Volatile
    private var clearFailedBlocked = false

    fun isClearBlocked(): Boolean = clearFailedBlocked

    @Synchronized
    fun load(): CarHelperPairing? {
        if (clearFailedBlocked) return null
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
            val carAndroidId = obj.optString("carAndroidId", "").trim()
            val serverIdentity = obj.optString("serverIdentity", "").trim()
                .ifBlank { CarHelperPairing.computeServerIdentity(carAndroidId) }
            if (token.length < 32 || port !in 1..65535 || deviceId.isBlank()) return null
            CarHelperPairing(host, port, token, deviceId, pairedAtMs, carAndroidId, serverIdentity)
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
    @Throws(IOException::class)
    fun save(pairing: CarHelperPairing) {
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建配对凭证目录: ${parent.absolutePath}")
        }
        if (file.exists() && file.isDirectory) {
            throw IOException("配对凭证路径为目录，无法写入: ${file.absolutePath}")
        }
        val effectiveIdentity = pairing.serverIdentity.ifBlank {
            CarHelperPairing.computeServerIdentity(pairing.carAndroidId)
        }
        val obj = JSONObject()
            .put("host", LocalApkHttpServer.normalizeHost(pairing.host))
            .put("port", pairing.port)
            .put("token", pairing.token)
            .put("deviceId", pairing.deviceId)
            .put("pairedAtMs", pairing.pairedAtMs)
            .put("carAndroidId", pairing.carAndroidId)
            .put("serverIdentity", effectiveIdentity)

        val tmpFile = File(parent ?: File("."), "${file.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        try {
            tmpFile.writeText(obj.toString(), Charsets.UTF_8)
            AdbIdentityStore.restrictPermissions(tmpFile)
            try {
                Files.move(
                    tmpFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            AdbIdentityStore.restrictPermissions(file)
            clearFailedBlocked = false
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            throw IOException("保存配对凭证失败: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun clear() {
        if (!file.exists()) {
            clearFailedBlocked = false
            return
        }
        val deleted = try {
            file.delete() && !file.exists()
        } catch (_: Exception) {
            false
        }
        if (!deleted || file.exists()) {
            clearFailedBlocked = true
            throw IOException("清除旧配对凭证文件失败，已阻断继续复用: ${file.absolutePath}")
        }
        clearFailedBlocked = false
    }

    companion object {
        const val FILE_NAME = "car_helper_auth.json"
        const val DEFAULT_PORT = 18623
    }
}
