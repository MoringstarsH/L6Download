package com.flymeauto.apkinstaller

import android.content.Context
import dadb.AdbKeyPair
import java.io.File

/**
 * 统一管理两套独立的 ADB 身份密钥，存放于 noBackupFilesDir（排除云备份与换机迁移）：
 * 1. 车机 ADB 身份（adbkey / adbkey.pub）：连接测试与实际推送安装共用同一套身份；
 * 2. 本机无线调试身份（local_wadb_key.pk8 / local_wadb_cert.der）：仅用于本机只读邻居表。
 * 兼容旧版 v1.3.1：若旧 filesDir 中已有密钥，首次读取时安全迁移至 noBackupFilesDir。
 */
object AdbIdentityStore {

    private const val CAR_PRIV_KEY = "adbkey"
    private const val CAR_PUB_KEY = "adbkey.pub"
    private const val LOCAL_WADB_KEY = "local_wadb_key.pk8"
    private const val LOCAL_WADB_CERT = "local_wadb_cert.der"

    @Synchronized
    fun loadOrGenerateCarAdbKeyPair(context: Context, log: (String) -> Unit = {}): AdbKeyPair {
        val appCtx = context.applicationContext
        val baseDir = appCtx.noBackupFilesDir
        val privKey = File(baseDir, CAR_PRIV_KEY)
        val pubKey = File(baseDir, CAR_PUB_KEY)

        migratePairIfNeeded(
            legacyPriv = File(appCtx.filesDir, CAR_PRIV_KEY),
            legacyPub = File(appCtx.filesDir, CAR_PUB_KEY),
            targetPriv = privKey,
            targetPub = pubKey,
            label = "车机 ADB",
            log = log
        )

        if (!privKey.exists() || !pubKey.exists()) {
            log("[ADB] 首次运行，正在生成本地车机 ADB RSA 密钥对 ...")
            AdbKeyPair.generate(privKey, pubKey)
            restrictPermissions(privKey)
        }
        return AdbKeyPair.read(privKey, pubKey)
    }

    @Synchronized
    fun resolveLocalWadbIdentityFiles(context: Context, log: (String) -> Unit = {}): Pair<File, File> {
        val appCtx = context.applicationContext
        val baseDir = appCtx.noBackupFilesDir
        val keyFile = File(baseDir, LOCAL_WADB_KEY)
        val certFile = File(baseDir, LOCAL_WADB_CERT)

        migratePairIfNeeded(
            legacyPriv = File(appCtx.filesDir, LOCAL_WADB_KEY),
            legacyPub = File(appCtx.filesDir, LOCAL_WADB_CERT),
            targetPriv = keyFile,
            targetPub = certFile,
            label = "本机无线调试",
            log = log
        )

        return keyFile to certFile
    }

    internal fun migratePairIfNeeded(
        legacyPriv: File,
        legacyPub: File,
        targetPriv: File,
        targetPub: File,
        label: String,
        log: (String) -> Unit = {}
    ): Boolean {
        if (targetPriv.exists() && targetPub.exists()) {
            // 若旧位置仍残留副本，安全清理避免被系统备份
            if (legacyPriv.exists()) legacyPriv.delete()
            if (legacyPub.exists()) legacyPub.delete()
            return false
        }
        if (!legacyPriv.exists() || !legacyPub.exists()) return false

        return try {
            targetPriv.parentFile?.mkdirs()
            val privBytes = legacyPriv.readBytes()
            val pubBytes = legacyPub.readBytes()
            if (privBytes.isEmpty() || pubBytes.isEmpty()) return false

            targetPriv.writeBytes(privBytes)
            targetPub.writeBytes(pubBytes)
            restrictPermissions(targetPriv)

            if (targetPriv.length() == privBytes.size.toLong() && targetPub.length() == pubBytes.size.toLong()) {
                legacyPriv.delete()
                legacyPub.delete()
                log("[安全] 已将旧版${label}身份安全迁移至不备份目录。")
                true
            } else {
                false
            }
        } catch (e: Exception) {
            log("[安全] 迁移旧版${label}身份失败（将继续尝试兼容读取）: ${e.message}")
            false
        }
    }

    fun restrictPermissions(file: File) {
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (_: Exception) {
        }
    }
}
