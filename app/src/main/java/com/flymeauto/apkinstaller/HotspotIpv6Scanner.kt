package com.flymeauto.apkinstaller

import android.content.Context
import dadb.Dadb
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

data class DeviceIpv6Entry(
    val ip: String,
    val iface: String,
    val source: String,
    val portOpen: Boolean,
    val rttMs: Long
)

data class HotspotDeviceGroup(
    val mac: String,
    val ipv4: String?,
    val iface: String,
    val globalIpv6List: List<DeviceIpv6Entry>
)

data class HotspotScanResult(
    val usedLocalAdb: Boolean,
    val devices: List<HotspotDeviceGroup>
)

/**
 * 热点 IPv6 设备分组扫描与连接测试工具：
 * 优先使用内置本机无线调试（uid=2000 shell，免装 Shizuku）读取完整邻居表，
 * 按设备 MAC 分组，仅保留公网全局 IPv6（过滤 fe80::）并并发探测端口可达性。
 */
object HotspotIpv6Scanner {

    fun scanHotspotDevices(
        context: Context,
        targetPort: Int,
        localAdbPort: Int?,
        log: (String) -> Unit
    ): HotspotScanResult {
        log("========================================")
        log("[扫描] 开始读取当前热点下的设备及公网 IPv6（过滤 fe80::）...")

        val localSelfIps = mutableSetOf<String>()
        val hotspotIfaces = mutableListOf<Pair<String, String?>>() // iface -> /64 prefix

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name
                val lower = name.lowercase()

                var prefix64: String? = null
                for (addr in iface.inetAddresses) {
                    val hostAddr = addr.hostAddress?.substringBefore("%")?.lowercase() ?: continue
                    localSelfIps.add(hostAddr)
                    if (addr is Inet6Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val p = extractPrefix64(addr)
                        if (prefix64 == null) prefix64 = p
                    }
                }

                if (lower.startsWith("ap") || lower.startsWith("swlan") ||
                    lower.startsWith("softap") || lower.startsWith("wlan") ||
                    lower.startsWith("rndis") || lower.startsWith("eth")
                ) {
                    hotspotIfaces.add(name to prefix64)
                    log("[扫描] 检测到网口: $name" + (if (prefix64 != null) " (前缀 $prefix64::/64)" else ""))
                }
            }
        } catch (e: Exception) {
            log("[扫描] 枚举网口异常: ${e.message}")
        }

        val hotspotIfaceNames = hotspotIfaces.map { it.first }.toSet()
        val prefixMap = hotspotIfaces.toMap()

        // 1. 优先通过内置本机无线调试（shell 权限，免装 Shizuku）读取 ip -6 neigh 与 ip -4 neigh
        var usedLocalAdb = false
        var v6NeighLines: List<String> = emptyList()
        var v4NeighLines: List<String> = emptyList()

        val adbRaw = try {
            LocalAdbShellManager.getInstance(context).runLocalShell(
                "ip -6 neigh show; echo __L6_SEP__; ip -4 neigh show",
                localAdbPort,
                log
            )
        } catch (e: Exception) {
            log("[本机调试] 通道异常: ${e.message}")
            null
        }

        if (!adbRaw.isNullOrBlank()) {
            usedLocalAdb = true
            log("[本机调试] ✅ 已通过内置无线调试读取系统邻居表！")
            val sections = adbRaw.split("__L6_SEP__")
            v6NeighLines = sections.getOrNull(0)?.lines()?.filter { it.isNotBlank() }.orEmpty()
            v4NeighLines = sections.getOrNull(1)?.lines()?.filter { it.isNotBlank() }.orEmpty()
        } else {
            log("[扫描] 未连上本机无线调试，尝试免权限读取邻居表与多播探测 ...")
            v6NeighLines = runCmd(listOf("ip", "-6", "neigh", "show"))
                .ifEmpty { runCmd(listOf("/system/bin/ip", "-6", "neigh", "show")) }
            v4NeighLines = runCmd(listOf("ip", "-4", "neigh", "show"))
                .ifEmpty { runCmd(listOf("/system/bin/ip", "-4", "neigh", "show")) }
        }

        // 解析 IPv4 邻居表：MAC -> IPv4（方便在弹窗里辅助辨认设备）
        val macToIpv4 = mutableMapOf<String, String>()
        for (line in v4NeighLines) {
            if (line.contains("FAILED", ignoreCase = true)) continue
            val parts = line.trim().split(Regex("""\s+"""))
            if (parts.size < 5) continue
            val ip4 = parts[0]
            val llIdx = parts.indexOf("lladdr")
            if (llIdx >= 0 && llIdx + 1 < parts.size) {
                val mac = parts[llIdx + 1].lowercase()
                macToIpv4[mac] = ip4
            }
        }

        // 按 MAC 分组收集每个设备的公网 IPv6（过滤 fe80::）
        // mac -> (iface, LinkedHashMap<ip, source>)
        val deviceMap = linkedMapOf<String, Pair<String, LinkedHashMap<String, String>>>()

        fun addCandidate(macKey: String, iface: String, ip: String, source: String) {
            if (ip.isBlank() || ip.startsWith("fe80:") || ip in localSelfIps) return
            val entry = deviceMap.getOrPut(macKey) { iface to linkedMapOf() }
            entry.second.putIfAbsent(ip, source)
        }

        for (line in v6NeighLines) {
            if (line.contains("FAILED", ignoreCase = true) || line.contains("INCOMPLETE", ignoreCase = true)) {
                continue
            }
            val parts = line.trim().split(Regex("""\s+"""))
            if (parts.size < 3) continue
            val rawIp = parts[0]
            if (!rawIp.contains(":")) continue
            val ip = normalizeIpv6(rawIp)
            if (ip.isEmpty() || ip in localSelfIps) continue

            val devIdx = parts.indexOf("dev")
            val dev = if (devIdx >= 0 && devIdx + 1 < parts.size) parts[devIdx + 1] else "unknown"
            if (dev.startsWith("rmnet") || dev.startsWith("ccmni") || dev.startsWith("dummy")) continue
            if (hotspotIfaceNames.isNotEmpty() && dev != "unknown" && dev !in hotspotIfaceNames) continue

            val llIdx = parts.indexOf("lladdr")
            val mac = if (llIdx >= 0 && llIdx + 1 < parts.size) {
                parts[llIdx + 1].lowercase()
            } else {
                "未知设备($dev)"
            }

            if (ip.startsWith("fe80:")) {
                val prefix64 = prefixMap[dev]
                val iid = extractInterfaceId64(ip)
                if (prefix64 != null && iid != null) {
                    val derived = normalizeIpv6("$prefix64:$iid")
                    addCandidate(mac, dev, derived, "前缀推导")
                }
            } else {
                addCandidate(mac, dev, ip, if (usedLocalAdb) "本机调试邻居表" else "邻居表")
            }
        }

        // 若仍为空，尝试对热点接口多播 ping ff02::1 并做前缀推导兜底
        if (deviceMap.isEmpty()) {
            for ((iface, prefix64) in hotspotIfaces) {
                if (prefix64 == null) continue
                val lines = runCmd(listOf("ping", "-6", "-c", "2", "-W", "1", "-I", iface, "ff02::1"))
                    .ifEmpty { runCmd(listOf("ping6", "-c", "2", "-W", "1", "-I", iface, "ff02::1")) }
                for (line in lines) {
                    val m = Regex("""from\s+([0-9a-fA-F:]+)(?:%\S+)?""").find(line) ?: continue
                    val ip = normalizeIpv6(m.groupValues[1])
                    if (ip.isEmpty() || ip in localSelfIps) continue
                    if (ip.startsWith("fe80:")) {
                        val iid = extractInterfaceId64(ip)
                        if (iid != null) {
                            val derived = normalizeIpv6("$prefix64:$iid")
                            addCandidate("热点设备($iface)", iface, derived, "多播前缀推导")
                        }
                    } else {
                        addCandidate("热点设备($iface)", iface, ip, "多播探测")
                    }
                }
            }
        }

        if (deviceMap.isEmpty()) {
            log("[扫描] 未发现热点内设备的公网 IPv6 地址。")
            if (!usedLocalAdb) {
                log("[提示] 可在弹窗中点击「本机无线调试授权」完成一次性配对（免装 Shizuku），即可直接读取全部热点设备与多个公网 IPv6。")
            }
            return HotspotScanResult(usedLocalAdb = usedLocalAdb, devices = emptyList())
        }

        // 2. 并发探测所有候选公网 IPv6 的目标端口连通性
        val allIps = deviceMap.values.flatMap { it.second.keys }.distinct()
        log("[扫描] 发现 ${deviceMap.size} 台设备、共 ${allIps.size} 个公网 IPv6，正在并发探测端口 $targetPort ...")

        val pool = Executors.newFixedThreadPool(allIps.size.coerceIn(1, 8))
        val probeMap = mutableMapOf<String, Long>()
        try {
            val futures = allIps.associateWith { ip ->
                pool.submit(Callable { probeTcpPort(ip, targetPort, timeoutMs = 1500) })
            }
            for ((ip, f) in futures) {
                probeMap[ip] = try {
                    f.get()
                } catch (_: Exception) {
                    -1L
                }
            }
        } finally {
            pool.shutdownNow()
        }

        // 3. 组装按设备 MAC 分组的结果，端口可达优先排序
        val groups = deviceMap.map { (mac, pair) ->
            val (iface, ipSourceMap) = pair
            val entries = ipSourceMap.map { (ip, src) ->
                val rtt = probeMap[ip] ?: -1L
                DeviceIpv6Entry(
                    ip = ip,
                    iface = iface,
                    source = src,
                    portOpen = rtt >= 0,
                    rttMs = rtt
                )
            }.sortedWith(
                compareByDescending<DeviceIpv6Entry> { it.portOpen }
                    .thenBy { if (it.rttMs >= 0) it.rttMs else Long.MAX_VALUE }
            )

            HotspotDeviceGroup(
                mac = mac,
                ipv4 = macToIpv4[mac],
                iface = iface,
                globalIpv6List = entries
            )
        }.sortedWith(
            compareByDescending<HotspotDeviceGroup> { g -> g.globalIpv6List.any { it.portOpen } }
                .thenByDescending { it.globalIpv6List.size }
        )

        groups.forEachIndexed { idx, g ->
            val ipv4Tag = g.ipv4?.let { " | IPv4: $it" }.orEmpty()
            log("  [设备 ${idx + 1}] MAC: ${g.mac} (${g.iface}$ipv4Tag)")
            for (e in g.globalIpv6List) {
                val st = if (e.portOpen) "✅ 端口 $targetPort 可达 (${e.rttMs}ms)" else "端口 $targetPort 未响应"
                log("     • ${e.ip} -> $st [${e.source}]")
            }
        }

        return HotspotScanResult(usedLocalAdb = usedLocalAdb, devices = groups)
    }

    /**
     * 测试目标 IPv6/IPv4 地址与端口是否正常连接（TCP 握手测速 + 协议层握手与实际响应校验）。
     * S15: 全部连接句柄纳入统一取消范围，取消时立即关闭阻塞 Socket/HTTP/Telnet/ADB。
     */
    fun testConnection(
        context: Context,
        mode: ConnectionMode,
        rawHost: String,
        port: Int,
        log: (String) -> Unit,
        onCarHelperUnauthorized: ((String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        onResourceOpened: (Closeable) -> Unit = {},
        onResourceClosed: (Closeable) -> Unit = {}
    ): Boolean {
        if (isCancelled()) throw CancellationException("连接测试已取消")
        val cleanHost = LocalApkHttpServer.normalizeHost(rawHost)
        val ipVer = if (LocalApkHttpServer.isIpv6(cleanHost)) "IPv6" else "IPv4"
        val display = "${LocalApkHttpServer.formatHostForUrl(cleanHost)}:$port"

        val modeName = when (mode) {
            ConnectionMode.CAR_HELPER -> "车机插件 L6Helper"
            ConnectionMode.ADB -> "无线 ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet"
        }
        log("========================================")
        log("[测试] 开始测试 $ipVer 连接: $display ($modeName)")

        val addr: InetAddress = try {
            InetAddress.getByName(cleanHost)
        } catch (e: Exception) {
            log("[测试] ❌ 地址格式或解析失败: ${e.message}")
            return false
        }
        log("[测试] 地址解析成功: ${addr.hostAddress}")

        val startMs = System.currentTimeMillis()
        try {
            if (isCancelled()) throw CancellationException("连接测试已取消")
            val tcpSocket = Socket()
            onResourceOpened(tcpSocket)
            try {
                tcpSocket.use { s ->
                    s.connect(InetSocketAddress(addr, port), 5000)
                }
            } finally {
                onResourceClosed(tcpSocket)
            }
            val rtt = System.currentTimeMillis() - startMs
            log("[测试] ✅ TCP 端口 $port 连通正常！耗时 ${rtt} ms")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (isCancelled()) throw CancellationException("连接测试已取消")
            log("[测试] ❌ TCP 连接失败: ${e.javaClass.simpleName}: ${e.message}")
            log("[排查] 请确认：1) 车机已连上本机热点或同一 Wi-Fi；2) 车机 IPv6 未变化；3) 端口 $port 已开启。")
            return false
        }

        if (isCancelled()) throw CancellationException("连接测试已取消")
        return when (mode) {
            ConnectionMode.CAR_HELPER -> {
                try {
                    val client = CarHelperClient()
                    val health = client.health(
                        rawHost = cleanHost,
                        port = port,
                        onConnectionOpened = onResourceOpened,
                        onConnectionClosed = onResourceClosed
                    )
                    if (health.service != "l6helper") {
                        log("[测试] ⚠️ 端口 $port 可达，但返回服务标识不匹配 (${health.service})。")
                        return false
                    }
                    log("[测试] ✅ 车机插件健康检查通过：L6Helper v${health.pluginVersion} (协议 v${health.protocolVersion}, API v${health.apiVersion})")
                    if (!health.capabilities.asyncInstall || !health.capabilities.grantAllPermissions) {
                        log("[测试] ⚠️ 检测到车机插件版本较旧，建议前往「车机插件」一键升级至新版 L6Helper。")
                    }
                    val saved = CarHelperStore(context).load()
                    if (saved != null && saved.token.length >= 32) {
                        if (!saved.matchesTarget(cleanHost, port)) {
                            log("[测试] ⚠️ 目标地址已变更（已配对 ${saved.host}:${saved.port}），已禁止向新目标发送旧凭证，请前往「车机插件」重新配对。")
                            return false
                        }
                        try {
                            val st = client.status(
                                rawHost = cleanHost,
                                port = port,
                                pairing = saved,
                                onConnectionOpened = onResourceOpened,
                                onConnectionClosed = onResourceClosed
                            )
                            log("[测试] ✅ 已配对凭证与设备身份校验通过！\n${st.toDisplaySummary()}")
                            true
                        } catch (e: CarHelperIdentityMismatchException) {
                            onCarHelperUnauthorized?.invoke(e.message ?: "车机设备身份不匹配，请重新配对")
                            log("[测试] 🚫 ${e.message}")
                            false
                        } catch (e: CarHelperApiException) {
                            if (e.statusCode == 401) {
                                onCarHelperUnauthorized?.invoke("配对凭证已失效，请重新配对")
                            }
                            log("[测试] ⚠️ 插件服务可达，但当前配对凭证已失效 (HTTP ${e.statusCode})，请在「更多能力 → 车机插件」重新输入 6 位配对码。")
                            false
                        }
                    } else {
                        log("[测试] ℹ️ 插件服务可达，尚未配对；请前往「更多能力 → 车机插件」输入车机屏幕 6 位配对码完成绑定。")
                        true
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (isCancelled()) throw CancellationException("连接测试已取消")
                    log("[测试] ❌ 车机插件健康检查失败: ${e.message}")
                    false
                }
            }

            ConnectionMode.TELNET_HTTP -> {
                val telnet = TelnetClient(cleanHost, port, connectTimeoutMs = 5000)
                onResourceOpened(telnet)
                try {
                    telnet.use { tc ->
                        tc.connect { banner ->
                            if (banner.isNotBlank()) {
                                log("[测试] Telnet 欢迎响应: ${banner.lines().firstOrNull().orEmpty()}")
                            }
                        }
                        if (isCancelled()) throw CancellationException("连接测试已取消")
                        val res = tc.exec("id", timeoutMs = 8000) { line ->
                            log("[车机] $line")
                        }
                        if (verifyTelnetTestResponse(res.exitCode, res.output)) {
                            log("[测试] ✅ Telnet Shell 通道验证通过！可直接推送安装 APK。")
                            true
                        } else {
                            log("[测试] ⚠️ TCP 已通，但命令响应异常（退出码 ${res.exitCode}），请查看上方车机输出。")
                            false
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (isCancelled()) throw CancellationException("连接测试已取消")
                    log("[测试] ⚠️ TCP 端口已通，但 Telnet 协议交互失败: ${e.message}")
                    false
                } finally {
                    onResourceClosed(telnet)
                }
            }

            ConnectionMode.ADB -> {
                var dadbHandle: Closeable? = null
                try {
                    val keyPair = AdbIdentityStore.loadOrGenerateCarAdbKeyPair(context, log)
                    if (isCancelled()) throw CancellationException("连接测试已取消")
                    log("[测试] 正在验证 ADB 密钥握手（如车机弹窗请点允许）...")
                    val conn = Dadb.create(cleanHost, port, keyPair)
                    val handle = Closeable { conn.close() }
                    dadbHandle = handle
                    onResourceOpened(handle)
                    conn.use { d ->
                        val resp = d.shell("echo ADB_OK && id")
                        val out = resp.allOutput.trim()
                        out.lines().forEach { line ->
                            if (line.isNotBlank()) log("[车机] $line")
                        }
                        if (verifyAdbTestResponse(resp.exitCode, out)) {
                            log("[测试] ✅ 无线 ADB 握手与 Shell 通道验证通过！")
                            true
                        } else {
                            log("[测试] ⚠️ TCP 已通，但 ADB Shell 响应未通过校验（退出码 ${resp.exitCode}），请检查车机授权与输出。")
                            false
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (isCancelled()) throw CancellationException("连接测试已取消")
                    log("[测试] ⚠️ TCP $port 已通，但 ADB 认证/握手失败: ${e.message}")
                    false
                } finally {
                    dadbHandle?.let { onResourceClosed(it) }
                }
            }
        }
    }

    internal fun verifyAdbTestResponse(exitCode: Int, output: String): Boolean {
        return exitCode == 0 && output.contains("ADB_OK") && output.contains("uid=")
    }

    internal fun verifyTelnetTestResponse(exitCode: Int, output: String): Boolean {
        return exitCode == 0 && output.contains("uid=")
    }

    private fun probeTcpPort(host: String, port: Int, timeoutMs: Int): Long {
        val start = System.currentTimeMillis()
        return try {
            val addr = InetAddress.getByName(host)
            Socket().use { s ->
                s.connect(InetSocketAddress(addr, port), timeoutMs)
            }
            System.currentTimeMillis() - start
        } catch (_: Exception) {
            -1L
        }
    }

    private fun runCmd(cmd: List<String>): List<String> {
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val lines = mutableListOf<String>()
            BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    lines.add(line!!)
                }
            }
            proc.waitFor()
            lines
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun normalizeIpv6(raw: String): String {
        return try {
            val clean = raw.trim().substringBefore("%")
            val addr = InetAddress.getByName(clean)
            if (addr is Inet6Address) {
                addr.hostAddress?.substringBefore("%")?.lowercase().orEmpty()
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractPrefix64(addr: Inet6Address): String? {
        val b = addr.address
        if (b.size != 16) return null
        return (0 until 8 step 2).joinToString(":") { i ->
            val v = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            v.toString(16)
        }
    }

    private fun extractInterfaceId64(rawIp: String): String? {
        return try {
            val addr = InetAddress.getByName(rawIp.substringBefore("%"))
            if (addr !is Inet6Address) return null
            val b = addr.address
            if (b.size != 16) return null
            (8 until 16 step 2).joinToString(":") { i ->
                val v = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
                v.toString(16)
            }
        } catch (_: Exception) {
            null
        }
    }
}
