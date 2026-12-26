package com.flymeauto.apkinstaller

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

data class CarAdbStatus(
    val buttonVisible: String,
    val tcpPort: String,
    val adbEnableProp: String,
    val adbdServiceState: String,
    val globalAdbEnabled: String,
    val isAdbRunning: Boolean,
    val isTcp5555Active: Boolean,
    val tcp5555Reachable: Boolean = false
) {
    fun toDisplaySummary(): String {
        val btnDesc = when {
            buttonVisible.equals("ON", ignoreCase = true) -> "按钮已显示"
            buttonVisible.isNotBlank() -> "按钮:$buttonVisible"
            else -> "按钮:未知"
        }
        return when {
            tcp5555Reachable || (isAdbRunning && isTcp5555Active) ->
                "🟢 无线 ADB 已开启 (5555${if (tcp5555Reachable) "可达" else ""} · $btnDesc)"
            isAdbRunning ->
                "🟡 adbd 运行中 (TCP端口:${tcpPort.ifBlank { "未设" }} · $btnDesc)"
            else ->
                "⚪ ADB 已关闭 ($btnDesc)"
        }
    }
}

/**
 * 通过车机同 IP 的 Telnet 23 端口（root 会话）控制车机 ADB 状态：
 * - 逐条发送短命令（每条 < 60 字符），避免车机 80 列 PTY/mksh 截断长命令行；
 * - 优先使用 /system/bin/ 完整路径并保留 stderr 输出，便于实车排查 SELinux 或属性限制；
 * - 额外从手机侧直连探测车机 TCP 5555 端口可达性，作为无线 ADB 是否真正就绪的硬依据；
 * - 开启与关闭前均先写入 persist.service.adb.button.visible=ON，不修改 sys.usb.config。
 */
class CarAdbControlManager(
    private val telnetFactory: (host: String, port: Int) -> TelnetTransport = { h, p ->
        TelnetClient(h, p, connectTimeoutMs = 8_000)
    },
    private val tcp5555Prober: (host: String) -> Boolean = { host ->
        probeTcp5555(host)
    }
) {
    companion object {
        const val TELNET_PORT = 23
        const val ADB_TCP_PORT = 5555
        const val CMD_SHOW_BUTTON = "/system/bin/setprop persist.service.adb.button.visible ON"

        internal fun buildEnableCommands(): List<String> = listOf(
            CMD_SHOW_BUTTON,
            "/system/bin/setprop persist.service.adb.enable 1",
            "/system/bin/setprop service.adb.tcp.port 5555",
            "/system/bin/settings put global adb_enabled 1",
            "/system/bin/stop adbd",
            "/system/bin/start adbd"
        )

        internal fun buildDisableCommands(): List<String> = listOf(
            CMD_SHOW_BUTTON,
            "/system/bin/setprop service.adb.tcp.port -1",
            "/system/bin/setprop persist.service.adb.enable 0",
            "/system/bin/settings put global adb_enabled 0",
            "/system/bin/stop adbd"
        )

        internal fun cleanSingleValue(rawOutput: String): String {
            val cleaned = rawOutput.lines()
                .map { line ->
                    line.trim()
                        .replace(Regex("""^[^#\$]*[#\$]\s*"""), "")
                        .trim()
                }
                .filter { line ->
                    line.isNotBlank() &&
                        !line.startsWith("/system/bin/") &&
                        !line.startsWith("getprop ") &&
                        !line.startsWith("settings ")
                }
            return cleaned.lastOrNull().orEmpty()
        }

        private fun probeTcp5555(host: String): Boolean {
            return try {
                val addr = InetAddress.getByName(LocalApkHttpServer.normalizeHost(host))
                Socket().use { s ->
                    s.connect(InetSocketAddress(addr, ADB_TCP_PORT), 1_500)
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun queryStatus(rawCarHost: String, log: (String) -> Unit): CarAdbStatus {
        val cleanHost = LocalApkHttpServer.normalizeHost(rawCarHost)
        val display = "${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$TELNET_PORT"
        log("========================================")
        log("[ADB控制] 通过 Telnet ($display) 查询车机 ADB 状态 ...")

        telnetFactory(cleanHost, TELNET_PORT).use { telnet ->
            telnet.connect { banner ->
                if (banner.isNotBlank()) {
                    log("[ADB控制] Telnet 已连接: ${banner.lines().firstOrNull().orEmpty()}")
                }
            }
            return queryStatusOnConnectedTelnet(cleanHost, telnet, log)
        }
    }

    fun enableAdb(rawCarHost: String, log: (String) -> Unit): CarAdbStatus {
        val cleanHost = LocalApkHttpServer.normalizeHost(rawCarHost)
        val display = "${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$TELNET_PORT"
        log("========================================")
        log("[ADB控制] 通过 Telnet ($display) 显示工程模式按钮并开启无线 ADB (5555) ...")

        telnetFactory(cleanHost, TELNET_PORT).use { telnet ->
            telnet.connect { banner ->
                if (banner.isNotBlank()) {
                    log("[ADB控制] Telnet 已连接: ${banner.lines().firstOrNull().orEmpty()}")
                }
            }
            for (cmd in buildEnableCommands()) {
                log("[ADB控制] >> $cmd")
                val res = telnet.exec("$cmd 2>&1", timeoutMs = 10_000) { line ->
                    val cleaned = line.trim()
                    if (cleaned.isNotEmpty() && cleaned != ":/ #") {
                        log("[车机] $cleaned")
                    }
                }
                if (res.exitCode != 0) {
                    log("[ADB控制] 退出码=${res.exitCode}")
                }
            }
            try {
                Thread.sleep(600)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val status = queryStatusOnConnectedTelnet(cleanHost, telnet, log)
            if (status.tcp5555Reachable || (status.isAdbRunning && status.isTcp5555Active)) {
                log("[ADB控制] ✅ 无线 ADB 已就绪（5555 端口可达=${status.tcp5555Reachable}），工程模式按钮已设为显示。")
            } else {
                log("[ADB控制] ⚠️ 命令已逐条执行，但无线 ADB 尚未就绪，请检查上方每条命令的车机输出。")
            }
            return status
        }
    }

    fun disableAdb(rawCarHost: String, log: (String) -> Unit): CarAdbStatus {
        val cleanHost = LocalApkHttpServer.normalizeHost(rawCarHost)
        val display = "${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$TELNET_PORT"
        log("========================================")
        log("[ADB控制] 通过 Telnet ($display) 保持工程模式按钮显示并关闭 ADB ...")

        telnetFactory(cleanHost, TELNET_PORT).use { telnet ->
            telnet.connect { banner ->
                if (banner.isNotBlank()) {
                    log("[ADB控制] Telnet 已连接: ${banner.lines().firstOrNull().orEmpty()}")
                }
            }
            for (cmd in buildDisableCommands()) {
                log("[ADB控制] >> $cmd")
                val res = telnet.exec("$cmd 2>&1", timeoutMs = 10_000) { line ->
                    val cleaned = line.trim()
                    if (cleaned.isNotEmpty() && cleaned != ":/ #") {
                        log("[车机] $cleaned")
                    }
                }
                if (res.exitCode != 0) {
                    log("[ADB控制] 退出码=${res.exitCode}")
                }
            }
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val status = queryStatusOnConnectedTelnet(cleanHost, telnet, log)
            if (!status.isAdbRunning && !status.tcp5555Reachable) {
                log("[ADB控制] ✅ ADB 服务已停止，工程模式按钮保持显示。")
            } else {
                log("[ADB控制] ⚠️ 关闭命令已执行，当前 adbd=${status.adbdServiceState}, 5555可达=${status.tcp5555Reachable}。")
            }
            return status
        }
    }

    private fun queryStatusOnConnectedTelnet(
        cleanHost: String,
        telnet: TelnetTransport,
        log: (String) -> Unit
    ): CarAdbStatus {
        fun readSingle(cmd: String): String {
            val res = telnet.exec("$cmd 2>&1", timeoutMs = 8_000) {}
            return cleanSingleValue(res.output)
        }

        val btn = readSingle("/system/bin/getprop persist.service.adb.button.visible")
        val port = readSingle("/system/bin/getprop service.adb.tcp.port")
        val en = readSingle("/system/bin/getprop persist.service.adb.enable")
        val svc = readSingle("/system/bin/getprop init.svc.adbd")
        val glb = readSingle("/system/bin/settings get global adb_enabled")
        val tcp5555Open = tcp5555Prober(cleanHost)

        val running = svc.equals("running", ignoreCase = true)
        val portNum = port.toIntOrNull()
        val tcpActive = portNum != null && portNum > 0

        val status = CarAdbStatus(
            buttonVisible = btn,
            tcpPort = port,
            adbEnableProp = en,
            adbdServiceState = svc,
            globalAdbEnabled = glb,
            isAdbRunning = running,
            isTcp5555Active = tcpActive,
            tcp5555Reachable = tcp5555Open
        )
        log(
            "[ADB状态] ${status.toDisplaySummary()} | " +
                "5555可达=$tcp5555Open, " +
                "button.visible=${btn.ifBlank { "<空>" }}, " +
                "tcp.port=${port.ifBlank { "<空>" }}, " +
                "adb.enable=${en.ifBlank { "<空>" }}, " +
                "init.svc.adbd=${svc.ifBlank { "<空>" }}, " +
                "adb_enabled=${glb.ifBlank { "<空>" }}"
        )
        return status
    }
}
