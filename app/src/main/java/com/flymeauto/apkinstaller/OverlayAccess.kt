package com.flymeauto.apkinstaller

import kotlinx.coroutines.CancellationException
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

internal data class OverlayTarget(
    val mode: ConnectionMode,
    val host: String,
    val port: Int
) {
    val channelName: String
        get() = when (mode) {
            ConnectionMode.CAR_HELPER -> "车机插件"
            ConnectionMode.ADB -> "ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet"
        }
}

internal data class InstalledPackage(val name: String, val uid: Int)
internal data class OverlaySnapshot(
    val app: InstalledPackage, val version: String, val targetSdk: Int,
    val mode: String, val device: String, val shellUid: Int
)

internal interface OverlaySession : Closeable {
    /** Throws on transport or shell failure. */
    fun read(command: String): String
}

internal class TelnetOverlaySession(
    private val telnet: TelnetTransport,
    private val isCancelled: () -> Boolean = { false },
    private val onClose: () -> Unit = {},
    private val commandTimeoutMs: Long = 20_000L
) : OverlaySession {
    private val closed = AtomicBoolean(false)

    override fun read(command: String): String {
        if (isCancelled()) throw CancellationException()
        val response = telnet.exec(command, timeoutMs = commandTimeoutMs)
        check(response.exitCode == 0) { "车机拒绝请求或命令失败，退出码 " + response.exitCode }
        return cleanTelnetOutput(command, response.output)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose()
            telnet.close()
        }
    }

    companion object {
        private val ANSI_CSI = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
        private val SHELL_PROMPT = Regex("""^(?:\d+\|)?(?:[a-zA-Z0-9_@.:/()~-]+\s*)?[#$](?:\s+|$)""")
        private val STANDALONE_PROMPT = Regex("""^\s*(?:\d+\|)?(?:[a-zA-Z0-9_@.:/()~-]+\s*)?[#$]\s*$""")

        internal fun cleanTelnetOutput(command: String, rawOutput: String): String {
            val trimmedCommand = command.trim()
            val cleanedLines = mutableListOf<String>()
            val normalized = rawOutput.replace("\r\n", "\n").replace('\r', '\n')
            for (rawLine in normalized.lineSequence()) {
                val noAnsi = ANSI_CSI.replace(rawLine, "")
                if (STANDALONE_PROMPT.matches(noAnsi)) continue
                var line = noAnsi
                while (true) {
                    val stripped = SHELL_PROMPT.replaceFirst(line, "")
                    if (stripped == line) break
                    line = stripped
                }
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed == trimmedCommand) continue
                if (trimmed.startsWith("<") && trimmed.length >= 12 &&
                    trimmedCommand.endsWith(trimmed.removePrefix("<").trim())
                ) {
                    continue
                }
                cleanedLines.add(line.trimEnd())
            }
            return cleanedLines.joinToString("\n").trim()
        }
    }
}

/** One session per phase (Telnet or ADB). No generic shell input from the UI. */
internal class OverlayAccess(private val connect: () -> OverlaySession) {
    private val packageLine = Regex("""package:([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+) +uid:(\d+)""")
    private val appOp = Regex("""(?m)^\s*(?:Uid mode:\s*)?SYSTEM_ALERT_WINDOW:\s*([a-z_]+)(?=;|\s|$)""")

    private fun checkedSession(): OverlaySession {
        val s = connect()
        try {
            check(s.read("am get-current-user").trim() == "0") { "当前车机用户不是 0，已停止" }
            return s
        } catch (e: Throwable) {
            s.close()
            throw e
        }
    }

    private fun packages(s: OverlaySession): List<InstalledPackage> =
        s.read("pm list packages -U --user 0").lineSequence().mapNotNull {
            val match = packageLine.matchEntire(it.trim()) ?: return@mapNotNull null
            InstalledPackage(match.groupValues[1], match.groupValues[2].toInt())
        }.distinct().sortedBy { it.name.lowercase() }.toList().also {
            check(it.isNotEmpty()) { "未读取到用户 0 的应用，请检查车机连接" }
        }

    fun list(): List<InstalledPackage> = checkedSession().use { packages(it) }

    private fun inspect(s: OverlaySession, app: InstalledPackage): OverlaySnapshot {
        val shell = s.read("id -u").trim().toIntOrNull()
        check(shell == 0 || shell == 2000) { "无法确认车机 shell 身份" }
        val device = s.read("settings get secure android_id").trim()
        check(device.matches(Regex("[0-9a-fA-F]{1,32}"))) { "无法核实车机身份" }
        val matches = packages(s).filter { it.name == app.name }
        check(matches.singleOrNull() == app) { "应用不存在、UID 变化或包名不唯一，请重新选择" }
        val name = app.name
        val dump = s.read("dumpsys package $name")
        check(Regex("""(?m)^\s*android\.permission\.SYSTEM_ALERT_WINDOW\s*$""").containsMatchIn(dump)) {
            "该应用未声明悬浮窗权限或无法读取声明，未授权"
        }
        val version = Regex("""(?m)^\s*versionName=(\S+)""").find(dump)?.groupValues?.get(1)
        val sdk = Regex("""\btargetSdk=(\d+)""").find(dump)?.groupValues?.get(1)?.toIntOrNull()
        check(version != null && sdk != null) { "应用版本信息不完整" }
        val result = s.read("appops get --user 0 $name SYSTEM_ALERT_WINDOW").trim()
        val modes = appOp.findAll(result).map { it.groupValues[1] }.distinct().toList()
        val mode = modes.singleOrNull() ?: when {
            result == "No operations." || result == "No operations.\nDefault mode: default" -> "default"
            else -> error("权限返回值不明确，已停止")
        }
        check(mode in setOf("allow", "deny", "ignore", "default", "foreground", "errored")) {
            "无法识别悬浮窗状态"
        }
        return OverlaySnapshot(app, version, sdk, mode, device, requireNotNull(shell))
    }

    fun preview(app: InstalledPackage) = checkedSession().use { inspect(it, app) }

    var writeAttempted = false
        private set

    fun grant(before: OverlaySnapshot, log: (String) -> Unit): String {
        val name = before.app.name
        checkedSession().use { session ->
            check(inspect(session, before.app) == before) { "设备、账号、应用或权限状态已改变，请重新选择" }
            check(before.mode != "allow") { "已允许，无需重复操作" }
            check(session.read("am get-current-user").trim() == "0") { "用户已切换，未执行" }
            log("$name · 修改前 " + before.mode)
            writeAttempted = true
            val reply = session.read("appops set --user 0 $name SYSTEM_ALERT_WINDOW allow")
            check(reply.isBlank()) { "写入返回异常，请重新查询" }
        }
        // Never reuse the transport that performed the write.
        val after = preview(before.app)
        check(after.copy(mode = before.mode) == before) { "重连后设备或应用信息不一致，结果未确认" }
        val result = if (after.mode == "allow") "已生效。如应用仍提示未授权，请重新打开应用。"
            else "未生效，请检查车机权限限制。"
        return "$name\n修改前 " + before.mode + " → 重连后 " + after.mode + "\n" + result
    }
}
