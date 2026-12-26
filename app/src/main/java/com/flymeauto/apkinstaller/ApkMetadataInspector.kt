package com.flymeauto.apkinstaller

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class ApkPackageMeta(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val displayName: String,
    val sizeBytes: Long
)

sealed class CarHelperApkValidation {
    data class Valid(val meta: ApkPackageMeta) : CarHelperApkValidation()
    data class Invalid(val reason: String, val meta: ApkPackageMeta? = null) : CarHelperApkValidation()
}

/**
 * 安装车机插件前校验 APK 元信息，核对包名 com.flymeauto.carhelper 与版本，防止误装普通应用。
 */
object ApkMetadataInspector {

    const val CAR_HELPER_PACKAGE = "com.flymeauto.carhelper"
    const val CAR_HELPER_MAIN_ACTIVITY = "com.flymeauto.carhelper/.MainActivity"

    fun validateCarHelperMeta(meta: ApkPackageMeta?): CarHelperApkValidation {
        if (meta == null) {
            return CarHelperApkValidation.Invalid("无法解析 APK 元信息，请确认选择的是有效的车机插件安装包。")
        }
        if (meta.packageName != CAR_HELPER_PACKAGE) {
            return CarHelperApkValidation.Invalid(
                reason = "包名不匹配：所选 APK 包名为 ${meta.packageName}，不是车机插件 ($CAR_HELPER_PACKAGE)，已阻止误装。",
                meta = meta
            )
        }
        if (meta.versionCode <= 0L) {
            return CarHelperApkValidation.Invalid("插件版本号无效 (versionCode=${meta.versionCode})。", meta)
        }
        return CarHelperApkValidation.Valid(meta)
    }

    fun inspectApkUri(context: Context, uri: Uri, displayName: String, sizeBytes: Long): ApkPackageMeta? {
        val tempFile = File(context.cacheDir, "inspect_${UUID.randomUUID().toString().take(8)}.apk")
        return try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(tempFile).use { fos ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
            } ?: return null

            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(tempFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(tempFile.absolutePath, 0)
            } ?: return null

            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            ApkPackageMeta(
                packageName = pkgInfo.packageName ?: return null,
                versionName = pkgInfo.versionName ?: "unknown",
                versionCode = verCode,
                displayName = displayName,
                sizeBytes = if (sizeBytes > 0L) sizeBytes else tempFile.length()
            )
        } catch (_: Exception) {
            null
        } finally {
            tempFile.delete()
        }
    }
}
