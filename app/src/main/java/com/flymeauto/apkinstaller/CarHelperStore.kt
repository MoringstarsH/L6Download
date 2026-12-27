package com.flymeauto.apkinstaller

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

data class CarHelperPairing(
    val host: String,
    val port: Int,
    val token: String,
    val deviceId: String,
    val pairedAtMs: Long,
    val carAndroidId: String = "",
    val serverIdentity: String = computeServerIdentity(carAndroidId),
    internal val credentialPath: String? = null,
    internal val credentialEpoch: Long = 0L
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
class CarHelperStore internal constructor(
    private val file: File,
    private val renamer: (File, File) -> Boolean,
    private val deleter: (File) -> Boolean
) {
    constructor(file: File) : this(file, { src, dst -> src.renameTo(dst) }, { it.delete() })

    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    private val pathKey = file.canonicalPath

    private fun bind(pairing: CarHelperPairing) = pairing.copy(
        credentialPath = pathKey, credentialEpoch = epochs[pathKey] ?: 0L
    )

    private fun advanceEpoch() {
        epochs[pathKey] = (epochs[pathKey] ?: 0L) + 1
    }

    fun isClearBlocked(): Boolean = pathKey in blockedPaths

    fun load(): CarHelperPairing? = synchronized(blockedPaths) {
        if (isClearBlocked()) null else readFromDisk()?.let(::bind)
    }

    private fun readFromDisk(): CarHelperPairing? {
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

    fun loadForTarget(targetHost: String, targetPort: Int): CarHelperPairing? {
        val pairing = load() ?: return null
        return if (pairing.matchesTarget(targetHost, targetPort)) pairing else null
    }

    @Throws(IOException::class)
    fun save(pairing: CarHelperPairing): CarHelperPairing = synchronized(blockedPaths) {
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建配对凭证目录: ${parent.absolutePath}")
        }
        if (file.exists() && file.isDirectory) {
            throw IOException("配对凭证路径为目录，无法写入: ${file.absolutePath}")
        }
        val normalizedHost = LocalApkHttpServer.normalizeHost(pairing.host)
        val cleanAndroidId = pairing.carAndroidId.trim()
        val effectiveIdentity = pairing.serverIdentity.trim().ifBlank {
            CarHelperPairing.computeServerIdentity(cleanAndroidId)
        }
        val obj = JSONObject()
            .put("host", normalizedHost)
            .put("port", pairing.port)
            .put("token", pairing.token)
            .put("deviceId", pairing.deviceId)
            .put("pairedAtMs", pairing.pairedAtMs)
            .put("carAndroidId", cleanAndroidId)
            .put("serverIdentity", effectiveIdentity)

        val expected = CarHelperPairing(
            host = normalizedHost,
            port = pairing.port,
            token = pairing.token,
            deviceId = pairing.deviceId,
            pairedAtMs = pairing.pairedAtMs,
            carAndroidId = cleanAndroidId,
            serverIdentity = effectiveIdentity
        )

        val tmpFile = File(parent ?: File("."), "${file.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        try {
            java.io.FileOutputStream(tmpFile).use { stream ->
                AdbIdentityStore.restrictPermissions(tmpFile)
                stream.write(obj.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            if (!renamer(tmpFile, file)) throw IOException("原子替换配对凭证失败，旧凭证未更改")
            advanceEpoch()
            AdbIdentityStore.restrictPermissions(file)
            if (tmpFile.exists() || !file.isFile || readFromDisk() != expected) {
                throw IOException("配对凭证替换后回读校验失败")
            }
            blockedPaths.remove(pathKey)
            bind(expected)
        } catch (e: IOException) {
            val cleanupFailure = deleteTemporaryOrDescribe(tmpFile)
            if (cleanupFailure != null) {
                throw IOException("${e.message ?: "保存配对凭证失败"}；$cleanupFailure", e)
            }
            throw e
        } catch (e: Exception) {
            val cleanupFailure = deleteTemporaryOrDescribe(tmpFile)
            val suffix = cleanupFailure?.let { "；$it" }.orEmpty()
            throw IOException("保存配对凭证失败: ${e.message ?: e.javaClass.simpleName}$suffix", e)
        }
    }

    private fun deleteTemporaryOrDescribe(tmpFile: File): String? {
        if (!tmpFile.exists()) return null
        val deleted = try {
            deleter(tmpFile) && !tmpFile.exists()
        } catch (_: Exception) {
            false
        }
        return if (deleted && !tmpFile.exists()) {
            null
        } else {
            "临时凭证文件删除失败（仍残留于 ${tmpFile.absolutePath}）"
        }
    }

    @Throws(IOException::class)
    fun clear(): Unit = synchronized(blockedPaths) {
        advanceEpoch()
        if (!file.exists()) {
            blockedPaths.remove(pathKey)
            return
        }
        val deleted = try {
            deleter(file) && !file.exists()
        } catch (_: Exception) {
            false
        }
        if (!deleted || file.exists()) {
            blockedPaths.add(pathKey)
            throw IOException("清除旧配对凭证文件失败，已阻断继续复用: ${file.absolutePath}")
        }
        blockedPaths.remove(pathKey)
    }

    companion object {
        private val blockedPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val epochs = mutableMapOf<String, Long>()

        internal fun authorize(pairing: CarHelperPairing, writeHeader: (String) -> Unit) {
            synchronized(blockedPaths) {
                // The initial pairing probe uses a new token before it is persisted.
                val path = pairing.credentialPath
                if (path != null && (path in blockedPaths || pairing.credentialEpoch != (epochs[path] ?: 0L))) {
                    throw java.net.ProtocolException("配对凭证已清除、封锁或替换，已停止发送")
                }
                writeHeader(pairing.token)
            }
        }

        const val FILE_NAME = "car_helper_auth.json"
        const val DEFAULT_PORT = 18623
    }
}
