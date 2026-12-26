package com.flymeauto.apkinstaller

import android.content.Context
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

data class EmbeddedCarHelperMeta(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sha256: String,
    val sizeBytes: Long
)

data class PreparedEmbeddedApk(
    val meta: EmbeddedCarHelperMeta,
    val file: File
) : Closeable {
    override fun close() {
        if (file.exists()) {
            file.delete()
        }
    }
}

/**
 * 读取并校验随 :app 内置打包的车机插件（L6Helper）APK 与元数据，
 * 按需解压到应用私有缓存目录并在使用完毕后自动清理。
 */
class EmbeddedCarHelperProvider internal constructor(
    private val openAsset: (String) -> InputStream,
    private val cacheDirProvider: () -> File
) {
    constructor(context: Context) : this(
        openAsset = { path -> context.applicationContext.assets.open(path) },
        cacheDirProvider = { context.applicationContext.cacheDir }
    )

    fun readMeta(): EmbeddedCarHelperMeta {
        val raw = try {
            openAsset(ASSET_META_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            throw IllegalStateException("内置车机插件元数据缺失或无法读取", e)
        }
        return parseAndValidateMeta(raw)
    }

    fun readMetaOrNull(): EmbeddedCarHelperMeta? = try {
        readMeta()
    } catch (_: Exception) {
        null
    }

    fun cleanupStaleCacheFiles() {
        val dir = cacheDirProvider()
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(CACHE_PREFIX) && file.name.endsWith(".apk")) {
                file.delete()
            }
        }
    }

    /**
     * 将内置 APK 提取至应用私有缓存目录并执行字节数 + SHA-256 完整性校验。
     * 调用方应在使用结束后调用 close()（或使用 use {}）立即清理缓存文件。
     */
    fun prepareApkFile(): PreparedEmbeddedApk {
        val meta = readMeta()
        cleanupStaleCacheFiles()

        val cacheDir = cacheDirProvider().apply { mkdirs() }
        val tempFile = File(cacheDir, "${CACHE_PREFIX}${UUID.randomUUID().toString().take(8)}.apk")

        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            openAsset(ASSET_APK_PATH).use { inp ->
                FileOutputStream(tempFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        fos.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        written += n
                    }
                    fos.flush()
                }
            }

            if (written != meta.sizeBytes) {
                throw IllegalStateException(
                    "内置车机插件大小校验失败：期望 ${meta.sizeBytes} 字节，实际 $written 字节"
                )
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(meta.sha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "内置车机插件摘要校验失败：期望 ${meta.sha256.take(12)}...，实际 ${actualSha.take(12)}..."
                )
            }
            return PreparedEmbeddedApk(meta = meta, file = tempFile)
        } catch (e: Throwable) {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            if (e is IllegalStateException) throw e
            throw IllegalStateException("提取内置车机插件失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    companion object {
        const val ASSET_APK_PATH = "embedded/l6helper.apk"
        const val ASSET_META_PATH = "embedded/l6helper-meta.json"
        private const val CACHE_PREFIX = "embedded_l6helper_"
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

        fun parseAndValidateMeta(jsonText: String): EmbeddedCarHelperMeta {
            val obj = try {
                JSONObject(jsonText)
            } catch (e: Exception) {
                throw IllegalStateException("内置车机插件元数据格式错误", e)
            }

            val packageName = obj.optString("packageName", "").trim()
            val versionName = obj.optString("versionName", "").trim()
            val versionCode = obj.optLong("versionCode", -1L)
            val sha256 = obj.optString("sha256", "").trim().lowercase()
            val sizeBytes = obj.optLong("sizeBytes", -1L)

            if (packageName != ApkMetadataInspector.CAR_HELPER_PACKAGE) {
                throw IllegalStateException("内置插件包名异常：$packageName")
            }
            if (versionName.isBlank()) {
                throw IllegalStateException("内置插件版本号缺失")
            }
            if (versionCode <= 0L) {
                throw IllegalStateException("内置插件版本码无效：$versionCode")
            }
            if (!SHA256_REGEX.matches(sha256)) {
                throw IllegalStateException("内置插件 SHA-256 摘要格式无效")
            }
            if (sizeBytes <= 0L) {
                throw IllegalStateException("内置插件文件大小无效：$sizeBytes")
            }

            return EmbeddedCarHelperMeta(
                packageName = packageName,
                versionName = versionName,
                versionCode = versionCode,
                sha256 = sha256,
                sizeBytes = sizeBytes
            )
        }
    }
}
