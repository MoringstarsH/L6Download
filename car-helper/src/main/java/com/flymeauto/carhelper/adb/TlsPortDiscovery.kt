package com.flymeauto.carhelper.adb

import com.flymeauto.carhelper.root.RootServiceBridge
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * EVCC 式无线调试随机 TLS 端口发现：
 * 1. 优先读取 `getprop service.adb.tls.port`（同时尝试 SystemProperties 反射兜底）；
 * 2. 若未取到，则解析 `/proc/net/tcp` 与 `/proc/net/tcp6` 中 LISTEN(0A) 且端口 > 10000 的候选端口；
 * 3. 对候选端口发送 ADB 明文 `CNXN` 探测包，若应答头为 `A_STLS` (0x534c5453) 即确认为 adbd TLS 端口。
 */
object TlsPortDiscovery {

    const val A_CNXN = 0x4e584e43 // "CNXN"
    const val A_STLS = 0x534c5453 // "STLS"
    const val A_VERSION = 0x01000001
    const val A_MAXDATA = 1024 * 1024
    const val MIN_CANDIDATE_PORT = 10_001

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
     * 构造标准 ADB 明文 `CNXN` 探测包（24 字节头 + payload）。
     */
    fun buildAdbCnxnPacket(): ByteArray {
        val payload = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir\u0000"
            .toByteArray(Charsets.UTF_8)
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
     * 校验 24 字节 ADB 应答头是否为 `A_STLS`。
     */
    fun isAdbStlsResponse(header: ByteArray): Boolean {
        if (header.size < 24) return false
        val buf = ByteBuffer.wrap(header, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        buf.int // arg0
        buf.int // arg1
        buf.int // data_length
        buf.int // data_crc32
        val magic = buf.int
        return cmd == A_STLS && magic == (A_STLS xor -1)
    }

    /**
     * 向 `host:port` 发送明文 `CNXN` 探测包，判断是否返回 `A_STLS`。
     */
    fun probeAdbTlsPort(host: String = "127.0.0.1", port: Int, timeoutMs: Int = 600): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                out.write(buildAdbCnxnPacket())
                out.flush()
                val header = readExact(socket.getInputStream(), 24) ?: return false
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
                log("[TLS发现] 通过 service.adb.tls.port 确认端口: $propPort")
                return propPort
            }
            // Even if probe momentarily raced, trust valid service.adb.tls.port > 0
            log("[TLS发现] 读取到 service.adb.tls.port=$propPort（直接采用）")
            return propPort
        }

        val tcp4 = info.data["procTcp4"].orEmpty()
        val tcp6 = info.data["procTcp6"].orEmpty()
        val candidates = (parseProcNetListeningPorts(tcp6) + parseProcNetListeningPorts(tcp4)).distinct()
        for (port in candidates) {
            if (stlsProber(host, port)) {
                log("[TLS发现] 通过 /proc/net 扫描 + A_STLS 探测确认端口: $port")
                return port
            }
        }
        return null
    }

    fun discoverWithPolling(
        rootBridge: RootServiceBridge,
        host: String = "127.0.0.1",
        timeoutMs: Long = 12_000L,
        pollIntervalMs: Long = 600L,
        stlsProber: (String, Int) -> Boolean = { h, p -> probeAdbTlsPort(h, p) },
        reflectivePropReader: (String) -> String? = ::readSystemPropertyReflective,
        sleepFn: (Long) -> Unit = { Thread.sleep(it) },
        log: (String) -> Unit = {}
    ): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val found = discoverOnce(rootBridge, host, stlsProber, reflectivePropReader, log)
            if (found != null) return found
            if (System.currentTimeMillis() >= deadline) break
            try {
                sleepFn(pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return null
    }

    private fun readExact(inp: InputStream, size: Int): ByteArray? {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = inp.read(buf, offset, size - offset)
            if (n <= 0) return null
            offset += n
        }
        return buf
    }
}
