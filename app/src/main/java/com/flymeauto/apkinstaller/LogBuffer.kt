package com.flymeauto.apkinstaller

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 有界日志缓冲器：
 * - 限制最大行数与最大字符数，防止长时间运行导致内存与 TextView 卡顿；
 * - 合并连续高频进度刷新行（保留关键错误、警告和最终结果）；
 * - 统一脱敏临时 HTTP 访问凭证（/dl/<token>/ -> /dl/***/）。
 */
class LogBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val timeProvider: () -> String = {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
    }
) {
    private val lines = ArrayDeque<String>()
    private var totalChars = 0
    private val activeSecrets = linkedSetOf<String>()

    @Synchronized
    fun registerSecret(secret: String) {
        if (secret.length >= 6) {
            activeSecrets.add(secret)
        }
    }

    @Synchronized
    fun unregisterSecret(secret: String) {
        activeSecrets.remove(secret)
    }

    @Synchronized
    fun append(rawMessage: String): String {
        val safeMsg = redact(rawMessage)
        val ts = timeProvider()
        val formatted = "[$ts] $safeMsg"

        val isProgress = isProgressMessage(safeMsg)
        if (isProgress && lines.isNotEmpty() && isProgressLine(lines.last())) {
            val removed = lines.removeLast()
            totalChars -= (removed.length + 1)
        }

        lines.addLast(formatted)
        totalChars += (formatted.length + 1)
        trimToBounds()
        return render()
    }

    @Synchronized
    fun clear(): String {
        lines.clear()
        totalChars = 0
        return ""
    }

    @Synchronized
    fun render(): String = lines.joinToString("\n")

    @Synchronized
    fun lineCount(): Int = lines.size

    @Synchronized
    fun charCount(): Int = totalChars

    @Synchronized
    fun redact(text: String): String {
        var result = DL_TOKEN_REGEX.replace(text, "/dl/***/")
        for (secret in activeSecrets) {
            if (result.contains(secret)) {
                result = result.replace(secret, "***")
            }
        }
        return result
    }

    private fun trimToBounds() {
        while (lines.size > maxLines || (totalChars > maxChars && lines.size > 1)) {
            val first = lines.removeFirst()
            totalChars -= (first.length + 1)
        }
        if (totalChars < 0) totalChars = 0
    }

    companion object {
        const val DEFAULT_MAX_LINES = 500
        const val DEFAULT_MAX_CHARS = 48_000
        private val DL_TOKEN_REGEX = Regex("""/dl/[A-Za-z0-9_-]+/""")

        fun redactUrlToken(text: String, token: String? = null): String {
            var res = DL_TOKEN_REGEX.replace(text, "/dl/***/")
            if (!token.isNullOrBlank()) {
                res = res.replace(token, "***")
            }
            return res
        }

        private fun isProgressMessage(msg: String): Boolean {
            return msg.startsWith("[HTTP] 传输进度:") ||
                msg.startsWith("[HTTP] 已发送:") ||
                msg.startsWith("[ADB] 推送进度:") ||
                msg.startsWith("[ADB] 已推送:") ||
                msg.startsWith("[插件] 上传进度:") ||
                msg.startsWith("[插件] 已上传:")
        }

        private fun isProgressLine(formattedLine: String): Boolean {
            val idx = formattedLine.indexOf("] ")
            val body = if (idx >= 0) formattedLine.substring(idx + 2) else formattedLine
            return isProgressMessage(body)
        }
    }
}
