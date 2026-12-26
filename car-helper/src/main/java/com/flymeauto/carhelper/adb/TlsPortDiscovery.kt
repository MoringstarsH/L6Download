package com.flymeauto.carhelper.adb

import android.util.Log
import com.flymeauto.carhelper.root.RootServiceBridge
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 本机无线调试随机 TLS 端口发现：
 * 1. 优先读取 `getprop service.adb.tls.port`（同时尝试 SystemProperties 反射兜底），
 *    但**严格要求 A_STLS 实时握手通过**才采纳，绝不盲信 adbd 重启前的过期端口；
 * 2. 若属性值缺失或探测未通过，则扫描 `/proc/net/tcp` 与 `/proc/net/tcp6` 中 LISTEN(0A) 且端口 > 10000 的候选端口；
 * 3. 对候选端口发送 ADB 明文 `CNXN` 探测包，只有响应 `A_STLS` (0x534c5453) 才确认为活跃 TLS 端口；
 * 4. 轮询阶段采用 500ms → 1000ms → 2000ms 退避等待。
 */
object TlsPortDiscovery {

    private const val TAG = "L6HelperAdb"

    const val A_CNXN = 0x4e584e43 // "CNXN"
    const val A_STLS = 0x534c5453 // "STLS"
    const val A_VERSION = 0x01000000
    const val A_MAXDATA = 4096
    const val MIN_CANDIDATE_PORT = 10_001
    const val DEFAULT_PROBE_TIMEOUT_MS = 2_000

    /**
     * 解析 `/proc/net/tcp` 或 `/proc/net/tcp6` 内容，提取处于 LISTEN (`0A`) 状态且端口 >= [minPort] 的端口列表。
     */
    fun parseProcNetListeningPorts(content: String, minPort: Int = MIN_CANDIDATE_PORT): List<Int> {
        if (content.isBlank()) return emptyList()
        val ports = linkedSetOf<Int>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("sl")) continue
            val cols = line.split(Regex("""\s+"""))
            if (cols.size < 4) continue
            val localAddr = cols[1]
            val state = cols[3]
            if (!state.equals("0A", ignoreCase = true)) continue
            val colonIdx = localAddr.lastIndexOf(':')
            if (colonIdx < 0 || colonIdx + 1 >= localAddr.length) continue
            val port = localAddr.substring(colonIdx + 1).toIntOrNull(16) ?: continue
            if (port in minPort..65535) {
                ports.add(port)
            }
        }
        return ports.toList()
    }

    /**
     * 构造最简标准 ADB 明文 `CNXN` 探测包（24 字节头 + "host::\0"）。
     */
    fun buildAdbCnxnPacket(): ByteArray {
        val payload = "host::\u0000".toByteArray(Charsets.UTF_8)
        var crc = 0
        for (b in payload) {
            crc += (b.toInt() and 0xFF)
        }
        val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(A_CNXN)
        buf.putInt(A_VERSION)
        buf.putInt(A_MAXDATA)
        buf.putInt(payload.size)
        buf.putInt(crc)
        buf.putInt(A_CNXN xor -1)
        buf.put(payload)
        return buf.array()
    }

    /**
     * 校验 ADB 应答头是否为 `A_STLS`（至少 4 字节；若满 24 字节同时校验 magic）。
     */
    fun isAdbStlsResponse(header: ByteArray): Boolean {
        if (header.size < 4) return false
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        if (cmd != A_STLS) return false
        if (header.size >= 24) {
            buf.int // arg0
            buf.int // arg1
            buf.int // data_length
            buf.int // data_crc32
            val magic = buf.int
            return magic == (A_STLS xor -1)
        }
        return true
    }

    /**
     * 向 `host:port` 发送明文 `CNXN` 探测包，判断是否返回 `A_STLS`。
     */
    fun probeAdbTlsPort(
        host: String = "127.0.0.1",
        port: Int,
        timeoutMs: Int = DEFAULT_PROBE_TIMEOUT_MS
    ): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                out.write(buildAdbCnxnPacket())
                out.flush()
                val header = readExact(socket.getInputStream(), 4) ?: return false
                isAdbStlsResponse(header)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun readSystemPropertyReflective(key: String): String? {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, "") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 执行单次发现：严格要求 `stlsProber` 确认返回 `true` 才认可该端口，绝不盲信过期的 `service.adb.tls.port`。
     */
    fun discoverOnce(
        rootBridge: RootServiceBridge,
        host: String = "127.0.0.1",
        stlsProber: (String, Int) -> Boolean = { h, p -> probeAdbTlsPort(h, p) },
        reflectivePropReader: (String) -> String? = ::readSystemPropertyReflective,
        log: (String) -> Unit = {}
    ): Int? {
        val info = rootBridge.getTlsPortInfo()
        val propRaw = info.data["propPort"]?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: reflectivePropReader("service.adb.tls.port")

        val propPort = propRaw?.toIntOrNull()?.takeIf { it in 1..65535 }
        if (propPort != null) {
            if (stlsProber(host, propPort)) {
                logInfo("[TLS发现] 通过 service.adb.tls.port 探测确认活跃端口: $propPort", log)
                return propPort
            }
            logInfo("[TLS发现] service.adb.tls.port=$propPort 未通过 A_STLS 探测（可能已过期或正在重启），继续扫描监听端口...", log)
        }

        val tcp4 = info.data["procTcp4"].orEmpty()
        val tcp6 = info.data["procTcp6"].orEmpty()
        val candidates = (parseProcNetListeningPorts(tcp6) + parseProcNetListeningPorts(tcp4))
            .distinct()
            .filter { it != propPort }
        for (port in candidates) {
            if (stlsProber(host, port)) {
                logInfo("[TLS发现] 通过 /proc/net 扫描 + A_STLS 探测确认活跃端口: $port", log)
                return port
            }
        }
        return null
    }

    fun discoverWithPolling(
        rootBridge: RootServiceBridge,
        host: String = "127.0.0.1",
        timeoutMs: Long = 12_000L,
        initialBackoffMs: Long = 500L,
        maxBackoffMs: Long = 2_000L,
        stlsProber: (String, Int) -> Boolean = { h, p -> probeAdbTlsPort(h, p) },
        reflectivePropReader: (String) -> String? = ::readSystemPropertyReflective,
        sleepFn: (Long) -> Unit = { Thread.sleep(it) },
        log: (String) -> Unit = {}
    ): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var backoffMs = initialBackoffMs.coerceAtLeast(100L)
        while (true) {
            val found = discoverOnce(rootBridge, host, stlsProber, reflectivePropReader, log)
            if (found != null) return found
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                sleepFn(minOf(backoffMs, remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs)
        }
        return null
    }

    private fun logInfo(msg: String, uiLog: (String) -> Unit) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
        }
        uiLog(msg)
    }

    private fun readExact(inp: InputStream, size: Int): ByteArray? {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = inp.read(buf, offset, size - offset)
            if (n < 0) return null
            if (n == 0) continue
            offset += n
        }
        return buf
    }
}
