package com.flymeauto.carhelper.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID

data class PairingCodeState(
    val code: String,
    val expiresAtMs: Long,
    val remainingSeconds: Long
)

data class PairedDeviceRecord(
    val deviceId: String,
    val deviceName: String,
    val token: String,
    val pairedAtMs: Long
)

sealed class PairAttemptResult {
    data class Success(val record: PairedDeviceRecord) : PairAttemptResult()
    data class InvalidCode(val reason: String) : PairAttemptResult()
    data class RateLimited(val retryAfterSeconds: Long) : PairAttemptResult()
    data class StorageError(val reason: String) : PairAttemptResult()
}

/**
 * 一次性 6 位数字配对码 + 持久 256-bit Bearer Token 鉴权管理器：
 * - 配对码具备有效期（默认 5 分钟）、单次消费与防爆破限频（每 IP 60 秒最多 5 次失败，超限返回 429 并轮换配对码）；
 * - 所有已配对 Token 持久化于 noBackupFilesDir（0600 权限），支持一键撤销全部设备；
 * - 全部验证码与 Token 比对采用恒定时间比较。
 */
class PairingAuthManager(
    private val storageFile: File,
    private val codeTtlMs: Long = DEFAULT_CODE_TTL_MS,
    private val maxFailuresPerWindow: Int = DEFAULT_MAX_FAILURES,
    private val failureWindowMs: Long = DEFAULT_FAILURE_WINDOW_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom()
) {
    private val devices = mutableListOf<PairedDeviceRecord>()
    private val failureTimestampsByIp = mutableMapOf<String, MutableList<Long>>()

    val revocationEpochFile: File = File(
        storageFile.parentFile ?: File("."),
        "${storageFile.nameWithoutExtension}.revocation_epoch"
    )

    @Volatile
    private var revocationEpoch: Long = 0L

    @Volatile
    private var currentCode: String = ""
    @Volatile
    private var codeExpiresAtMs: Long = 0L

    init {
        loadFromDisk()
        ensureRevocationEpochFileQuietly()
        rotatePairingCodeLocked()
    }

    @Synchronized
    fun getPairingCodeState(): PairingCodeState {
        val now = clockMs()
        if (currentCode.isEmpty() || now >= codeExpiresAtMs) {
            rotatePairingCodeLocked()
        }
        val rem = ((codeExpiresAtMs - now) / 1000L).coerceAtLeast(0L)
        return PairingCodeState(currentCode, codeExpiresAtMs, rem)
    }

    @Synchronized
    fun refreshPairingCode(): PairingCodeState {
        rotatePairingCodeLocked()
        return getPairingCodeState()
    }

    @Synchronized
    fun pairedCount(): Int = devices.size

    @Synchronized
    fun currentRevocationEpoch(): Long = revocationEpoch

    @Synchronized
    fun isPairingActive(pairingId: String, expectedEpoch: Long): Boolean {
        if (revocationEpoch != expectedEpoch) return false
        if (pairingId.isBlank()) return false
        return devices.any { it.deviceId == pairingId }
    }

    @Synchronized
    fun attemptPair(submittedCode: String, deviceName: String, remoteIp: String): PairAttemptResult {
        val now = clockMs()
        val ipKey = remoteIp.ifBlank { "unknown" }
        val failures = failureTimestampsByIp.getOrPut(ipKey) { mutableListOf() }
        failures.removeAll { now - it > failureWindowMs }
        if (failures.size >= maxFailuresPerWindow) {
            val oldest = failures.minOrNull() ?: now
            val retrySec = (((oldest + failureWindowMs) - now) / 1000L).coerceAtLeast(1L)
            return PairAttemptResult.RateLimited(retrySec)
        }

        if (currentCode.isEmpty() || now >= codeExpiresAtMs) {
            rotatePairingCodeLocked()
            failures.add(now)
            return PairAttemptResult.InvalidCode("配对码已过期，请查看车机屏幕新配对码")
        }

        val cleanCode = submittedCode.trim()
        if (cleanCode.length != 6 || !cleanCode.all { it.isDigit() } || !constantTimeEquals(cleanCode, currentCode)) {
            failures.add(now)
            if (failures.size >= maxFailuresPerWindow) {
                rotatePairingCodeLocked()
            }
            return PairAttemptResult.InvalidCode("配对码错误，请核对车机屏幕 6 位数字")
        }

        // 配对成功：消耗本次一次性配对码并立刻轮换
        failures.clear()
        val token = generateBearerToken()
        val deviceId = "dev_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val safeName = deviceName.trim().take(64).ifBlank { "L6Download" }
        val record = PairedDeviceRecord(
            deviceId = deviceId,
            deviceName = safeName,
            token = token,
            pairedAtMs = now
        )
        devices.add(record)
        try {
            saveToDisk()
            saveRevocationEpochToDisk(revocationEpoch)
        } catch (e: IOException) {
            devices.remove(record)
            return PairAttemptResult.StorageError("配对凭证写盘失败: ${e.message ?: e.javaClass.simpleName}")
        }
        rotatePairingCodeLocked()
        return PairAttemptResult.Success(record)
    }

    @Synchronized
    fun verifyAuthorizationHeader(authHeader: String?): PairedDeviceRecord? {
        return verifyAuthorizationWithEpoch(authHeader)?.first
    }

    @Synchronized
    fun verifyAuthorizationWithEpoch(authHeader: String?): Pair<PairedDeviceRecord, Long>? {
        if (authHeader.isNullOrBlank()) return null
        if (!authHeader.startsWith("Bearer ", ignoreCase = true)) return null
        val token = authHeader.substring(7).trim()
        if (token.length < 32) return null
        var matched: PairedDeviceRecord? = null
        for (rec in devices) {
            if (constantTimeEquals(token, rec.token)) {
                matched = rec
            }
        }
        if (matched != null && !revocationEpochFile.exists()) {
            ensureRevocationEpochFileQuietly()
        }
        return matched?.let { it to revocationEpoch }
    }

    @Synchronized
    @Throws(IOException::class)
    fun revokeAll(): Int {
        val snapshot = devices.toList()
        val count = snapshot.size
        val nextEpoch = revocationEpoch + 1
        devices.clear()
        try {
            saveToDisk()
            saveRevocationEpochToDisk(nextEpoch)
        } catch (e: IOException) {
            devices.clear()
            devices.addAll(snapshot)
            try {
                saveToDisk()
            } catch (_: Exception) {
            }
            throw IOException("撤销配对写盘失败，原凭证仍保留: ${e.message}", e)
        }
        revocationEpoch = nextEpoch
        failureTimestampsByIp.clear()
        rotatePairingCodeLocked()
        return count
    }

    private fun rotatePairingCodeLocked() {
        val n = random.nextInt(1_000_000)
        currentCode = "%06d".format(n)
        codeExpiresAtMs = clockMs() + codeTtlMs
    }

    private fun generateBearerToken(): String {
        val bytes = ByteArray(32) // 256-bit
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun loadFromDisk() {
        if (revocationEpochFile.isFile) {
            try {
                val parsed = revocationEpochFile.readText(Charsets.UTF_8).trim().toLongOrNull()
                if (parsed != null && parsed >= 0L) {
                    revocationEpoch = parsed
                }
            } catch (_: Exception) {
            }
        }
        if (!storageFile.exists()) return
        try {
            val text = storageFile.readText(Charsets.UTF_8)
            if (text.isBlank()) return
            val arr = JSONArray(text)
            devices.clear()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val token = obj.optString("token", "")
                if (token.length >= 32) {
                    devices.add(
                        PairedDeviceRecord(
                            deviceId = obj.optString("deviceId", "dev_$i"),
                            deviceName = obj.optString("deviceName", "L6Download"),
                            token = token,
                            pairedAtMs = obj.optLong("pairedAtMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureRevocationEpochFileQuietly() {
        if (storageFile.exists() && storageFile.isDirectory) return
        if (revocationEpochFile.isFile) return
        try {
            saveRevocationEpochToDisk(revocationEpoch)
        } catch (_: Exception) {
        }
    }

    @Throws(IOException::class)
    private fun saveRevocationEpochToDisk(epoch: Long) {
        val parent = revocationEpochFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建撤销代次目录: ${parent.absolutePath}")
        }
        if (revocationEpochFile.exists() && revocationEpochFile.isDirectory) {
            throw IOException("撤销代次路径是目录，无法写入: ${revocationEpochFile.absolutePath}")
        }
        val tmpFile = File(parent ?: File("."), "${revocationEpochFile.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        try {
            java.io.FileOutputStream(tmpFile).use { fos ->
                tmpFile.setReadable(false, false)
                tmpFile.setReadable(true, true)
                tmpFile.setWritable(false, false)
                tmpFile.setWritable(true, true)
                fos.write(epoch.toString().toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    revocationEpochFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    revocationEpochFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            revocationEpochFile.setReadable(false, false)
            revocationEpochFile.setReadable(true, true)
            revocationEpochFile.setWritable(false, false)
            revocationEpochFile.setWritable(true, true)
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            throw IOException(e.message ?: e.javaClass.simpleName, e)
        }
    }

    @Throws(IOException::class)
    private fun saveToDisk() {
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建凭证目录: ${parent.absolutePath}")
        }
        if (storageFile.exists() && storageFile.isDirectory) {
            throw IOException("凭证目标路径是目录，无法写入: ${storageFile.absolutePath}")
        }
        val arr = JSONArray()
        for (rec in devices) {
            val obj = JSONObject()
            obj.put("deviceId", rec.deviceId)
            obj.put("deviceName", rec.deviceName)
            obj.put("token", rec.token)
            obj.put("pairedAtMs", rec.pairedAtMs)
            arr.put(obj)
        }
        val tmpFile = File(parent ?: File("."), "${storageFile.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        try {
            tmpFile.writeText(arr.toString(), Charsets.UTF_8)
            tmpFile.setReadable(false, false)
            tmpFile.setReadable(true, true)
            tmpFile.setWritable(false, false)
            tmpFile.setWritable(true, true)
            try {
                Files.move(
                    tmpFile.toPath(),
                    storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            storageFile.setReadable(false, false)
            storageFile.setReadable(true, true)
            storageFile.setWritable(false, false)
            storageFile.setWritable(true, true)
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            throw IOException(e.message ?: e.javaClass.simpleName, e)
        }
    }

    companion object {
        const val DEFAULT_CODE_TTL_MS = 5 * 60 * 1000L
        const val DEFAULT_MAX_FAILURES = 5
        const val DEFAULT_FAILURE_WINDOW_MS = 60 * 1000L

        internal fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].code xor b[i].code)
            }
            return diff == 0
        }
    }
}
