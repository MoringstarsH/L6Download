package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.RootServiceProtocol
import java.io.File
import java.io.IOException
import java.util.UUID

data class AdbKeysUpdateResult(
    val succeeded: Boolean,
    val backupPath: String?,
    val removedOldEntries: Int,
    val verifiedReadback: Boolean,
    val message: String
)

/**
 * 原子更新 /data/misc/adb/adb_keys：
 * 1. 严格校验公钥行格式（必须为 <base64> l6helper@adb）；
 * 2. 若原文件存在，先备份为 adb_keys.bak.<timestamp>；
 * 3. 过滤并去重所有旧的 l6helper@adb 行，保留其他已有信任公钥；
 * 4. 写入同目录临时文件 -> 设置 0640 / system:shell (1000:2000) / restorecon -> 原子替换目标文件；
 * 5. 回读目标文件确认精确公钥行存在。
 */
object AdbKeysUpdater {
    const val DEFAULT_ADB_KEYS_PATH = "/data/misc/adb/adb_keys"
    const val KEY_COMMENT = "l6helper@adb"
    const val DEFAULT_CHMOD_MODE = "0640"
    const val DEFAULT_CHOWN_SPEC = "1000:2000"

    fun updateAtomically(
        targetFile: File = File(DEFAULT_ADB_KEYS_PATH),
        pubkeyLine: String,
        timestampMs: Long = System.currentTimeMillis(),
        applyPermissions: (File) -> Unit = ::defaultApplyPermissions
    ): AdbKeysUpdateResult {
        val cleanLine = pubkeyLine.trim()
        if (!RootServiceProtocol.isValidAdbPubKeyLine(cleanLine)) {
            return AdbKeysUpdateResult(
                succeeded = false,
                backupPath = null,
                removedOldEntries = 0,
                verifiedReadback = false,
                message = "公钥格式无效，必须以 '$KEY_COMMENT' 结尾且为合法 Base64"
            )
        }

        val parentDir = targetFile.parentFile ?: return AdbKeysUpdateResult(
            succeeded = false,
            backupPath = null,
            removedOldEntries = 0,
            verifiedReadback = false,
            message = "目标路径缺少父目录"
        )
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            return AdbKeysUpdateResult(
                succeeded = false,
                backupPath = null,
                removedOldEntries = 0,
                verifiedReadback = false,
                message = "无法创建目录 ${parentDir.absolutePath}"
            )
        }

        var backupFile: File? = null
        val existingLines = mutableListOf<String>()
        if (targetFile.exists()) {
            val originalText = try {
                targetFile.readText(Charsets.UTF_8)
            } catch (e: IOException) {
                return AdbKeysUpdateResult(
                    succeeded = false,
                    backupPath = null,
                    removedOldEntries = 0,
                    verifiedReadback = false,
                    message = "读取原 adb_keys 失败: ${e.message}"
                )
            }
            backupFile = File(parentDir, "${targetFile.name}.bak.$timestampMs")
            try {
                backupFile.writeText(originalText, Charsets.UTF_8)
            } catch (e: IOException) {
                return AdbKeysUpdateResult(
                    succeeded = false,
                    backupPath = null,
                    removedOldEntries = 0,
                    verifiedReadback = false,
                    message = "备份原 adb_keys 失败: ${e.message}"
                )
            }
            existingLines.addAll(originalText.lines().map { it.trim() }.filter { it.isNotEmpty() })
        }

        var removedCount = 0
        val keptLines = existingLines.filter { line ->
            val isOldL6Helper = line.endsWith(" $KEY_COMMENT") || line == KEY_COMMENT
            if (isOldL6Helper) removedCount++
            !isOldL6Helper
        }

        val finalLines = keptLines + cleanLine
        val finalContent = finalLines.joinToString("\n") + "\n"

        val tmpSuffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val tempFile = File(parentDir, "${targetFile.name}.tmp.$tmpSuffix")
        try {
            tempFile.writeText(finalContent, Charsets.UTF_8)
            applyPermissions(tempFile)
            if (!tempFile.renameTo(targetFile)) {
                // Fallback if cross-fs or Windows rename over existing target
                targetFile.writeText(finalContent, Charsets.UTF_8)
                tempFile.delete()
            }
            applyPermissions(targetFile)
        } catch (e: Exception) {
            tempFile.delete()
            return AdbKeysUpdateResult(
                succeeded = false,
                backupPath = backupFile?.absolutePath,
                removedOldEntries = removedCount,
                verifiedReadback = false,
                message = "写入 adb_keys 失败: ${e.message}"
            )
        }

        val verified = try {
            val readback = targetFile.readLines(Charsets.UTF_8).map { it.trim() }
            readback.count { it == cleanLine } == 1 &&
                readback.count { it.endsWith(" $KEY_COMMENT") } == 1
        } catch (_: Exception) {
            false
        }

        return AdbKeysUpdateResult(
            succeeded = verified,
            backupPath = backupFile?.absolutePath,
            removedOldEntries = removedCount,
            verifiedReadback = verified,
            message = if (verified) {
                "已原子更新 adb_keys 并通过回读校验（清理旧条目 $removedCount 条）"
            } else {
                "adb_keys 写入后回读校验失败"
            }
        )
    }

    private fun defaultApplyPermissions(file: File) {
        val path = file.absolutePath
        runBestEffort(listOf("/system/bin/chmod", DEFAULT_CHMOD_MODE, path))
        runBestEffort(listOf("/system/bin/chown", DEFAULT_CHOWN_SPEC, path))
        runBestEffort(listOf("/system/bin/restorecon", path))
    }

    private fun runBestEffort(cmd: List<String>) {
        try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            proc.waitFor()
        } catch (_: Exception) {
        }
    }
}
