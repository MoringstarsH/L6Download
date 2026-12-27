package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.RootServiceProtocol
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
 * 2. 若原文件存在，先备份为 adb_keys.bak.<timestamp>，并严格清理超额备份确保数量 <= 5；
 * 3. 过滤并去重所有旧的 l6helper@adb 行，保留其他已有信任公钥；
 * 4. 写入同目录临时文件 -> 严格检查 0640 / 1000:2000 / restorecon 退出码 -> 仅允许同目录原子替换（不支持时保留原件报错）；
 * 5. 回读目标文件确认精确公钥行存在、其他已有公钥无丢失且备份数 <= 5。
 */
object AdbKeysUpdater {
    const val DEFAULT_ADB_KEYS_PATH = "/data/misc/adb/adb_keys"
    const val KEY_COMMENT = "l6helper@adb"
    const val DEFAULT_CHMOD_MODE = "0640"
    const val DEFAULT_CHOWN_SPEC = "1000:2000"
    const val MAX_BACKUP_COUNT = 5

    fun updateAtomically(
        targetFile: File = File(DEFAULT_ADB_KEYS_PATH),
        pubkeyLine: String,
        timestampMs: Long = System.currentTimeMillis(),
        applyPermissions: (File) -> Unit = ::defaultApplyPermissions,
        atomicReplacer: (tempFile: File, targetFile: File) -> Unit = ::defaultSameDirAtomicReplace,
        beforeWrite: () -> Unit = {}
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
        beforeWrite()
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
                beforeWrite()
                backupFile.writeText(originalText, Charsets.UTF_8)
                pruneOldBackups(parentDir, targetFile.name, MAX_BACKUP_COUNT) {
                    beforeWrite()
                    it.delete() && !it.exists()
                }
            } catch (e: IOException) {
                return AdbKeysUpdateResult(
                    succeeded = false,
                    backupPath = null,
                    removedOldEntries = 0,
                    verifiedReadback = false,
                    message = "备份或清理超额 adb_keys 备份失败（原文件已保留）: ${e.message}"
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
        var replaced = false
        try {
            beforeWrite()
            tempFile.writeText(finalContent, Charsets.UTF_8)
            beforeWrite()
            applyPermissions(tempFile)
            beforeWrite()
            atomicReplacer(tempFile, targetFile)
            replaced = true
            beforeWrite()
            applyPermissions(targetFile)
        } catch (e: Exception) {
            tempFile.delete()
            if (e is AuthRevokedException) throw e
            return AdbKeysUpdateResult(
                succeeded = false,
                backupPath = backupFile?.absolutePath,
                removedOldEntries = removedCount,
                verifiedReadback = false,
                message = if (replaced) {
                    val recovery = if (backupFile?.isFile == true) "原文件已替换，已留备份可恢复" else "新文件已写入，无备份"
                    "替换后权限设置失败（$recovery）: ${e.message}"
                } else "原子替换或权限设置失败（原文件已保留）: ${e.message}"
            )
        }

        val backupsAfter = countBackups(parentDir, targetFile.name)
        val verified = try {
            val readback = targetFile.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }
            readback == finalLines &&
                readback.count { it == cleanLine } == 1 &&
                readback.count { it.endsWith(" $KEY_COMMENT") || it == KEY_COMMENT } == 1 &&
                keptLines.all { it in readback } &&
                backupsAfter <= MAX_BACKUP_COUNT
        } catch (_: Exception) {
            false
        }

        return AdbKeysUpdateResult(
            succeeded = verified,
            backupPath = backupFile?.absolutePath,
            removedOldEntries = removedCount,
            verifiedReadback = verified,
            message = if (verified) {
                "已原子更新 adb_keys 并通过回读校验（清理旧条目 $removedCount 条，保留其他公钥 ${keptLines.size} 条）"
            } else {
                "adb_keys 写入后回读校验失败（目标条目、已有公钥完整性或备份数量未通过校验）"
            }
        )
    }

    internal fun defaultSameDirAtomicReplace(tempFile: File, targetFile: File) {
        val tempParent = tempFile.parentFile?.canonicalFile
        val targetParent = targetFile.parentFile?.canonicalFile
        if (tempParent == null || tempParent != targetParent) {
            throw IOException("仅允许同目录原子替换")
        }
        try {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: AtomicMoveNotSupportedException) {
            throw IOException("当前文件系统不支持同目录原子替换（ATOMIC_MOVE），已拒绝降级覆写并保留原文件", e)
        }
    }

    internal fun countBackups(parentDir: File, baseName: String): Int {
        val prefix = "$baseName.bak."
        return parentDir.listFiles()?.count { it.isFile && it.name.startsWith(prefix) } ?: 0
    }

    @Throws(IOException::class)
    internal fun pruneOldBackups(
        parentDir: File,
        baseName: String,
        maxBackups: Int = MAX_BACKUP_COUNT,
        deleter: (File) -> Boolean = { f -> f.delete() && !f.exists() }
    ) {
        val prefix = "$baseName.bak."
        val backups = parentDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) }
            ?.sortedByDescending { it.name.removePrefix(prefix).toLongOrNull() ?: Long.MIN_VALUE }
            ?: return
        if (backups.size > maxBackups) {
            val failedDeletes = mutableListOf<String>()
            backups.drop(maxBackups).forEach { old ->
                val deleted = try {
                    deleter(old) && !old.exists()
                } catch (e: AuthRevokedException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!deleted) {
                    failedDeletes.add(old.name)
                }
            }
            val remaining = countBackups(parentDir, baseName)
            if (failedDeletes.isNotEmpty() || remaining > maxBackups) {
                throw IOException(
                    "超额备份删除失败（失败文件: ${failedDeletes.joinToString(",")}，剩余备份数: $remaining/$maxBackups）"
                )
            }
        }
    }

    internal fun applyStrictPermissions(
        file: File,
        commandRunner: (List<String>) -> Pair<Int, String> = ::runStrictCommand
    ) {
        val path = file.absolutePath
        val commands = listOf(
            "chmod" to listOf("/system/bin/chmod", DEFAULT_CHMOD_MODE, path),
            "chown" to listOf("/system/bin/chown", DEFAULT_CHOWN_SPEC, path),
            "restorecon" to listOf("/system/bin/restorecon", path)
        )
        for ((label, cmd) in commands) {
            val (rc, output) = commandRunner(cmd)
            if (rc != 0) {
                throw IOException("$label 执行失败 (exitCode=$rc): ${output.take(200)}")
            }
        }
    }

    private fun defaultApplyPermissions(file: File) {
        applyStrictPermissions(file, ::runStrictCommand)
    }

    private fun runStrictCommand(cmd: List<String>): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            val rc = proc.waitFor()
            rc to out
        } catch (e: Exception) {
            -1 to (e.message ?: e.javaClass.simpleName)
        }
    }
}
