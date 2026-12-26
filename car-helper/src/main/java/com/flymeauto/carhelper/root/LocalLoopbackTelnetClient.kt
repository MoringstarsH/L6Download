package com.flymeauto.carhelper.root

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID

data class LocalShellResult(
    val exitCode: Int,
    val output: String
)

/**
 * 车机本机回环 Telnet 客户端（EVCC G733 自举机制）：
 * 真车已实测确认：
 * - ::1:23 免认证秒通并直接返回 uid=0(root)（busybox telnetd 监听 tcp6 :::23）；
 * - 127.0.0.1:23 会因 iptables 仅对 vt3 放行 IPv4:23 而超时失败。
 * 因此这里强制显式连接 InetAddress.getByName("::1") 端口 23。
 */
class LocalLoopbackTelnetClient(
    private val port: Int = DEFAULT_TELNET_PORT,
    private val connectTimeoutMs: Int = 5_000
) : Closeable {

    private sealed class Chunk {
        data class Data(val text: String) : Chunk()
        object Timeout : Chunk()
        object Eof : Chunk()
    }

    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var input: InputStream? = null
    @Volatile
    private var output: OutputStream? = null

    fun connect(onBanner: (String) -> Unit = {}) {
        // 铁律：必须显式使用 IPv6 回环 ::1，绝不使用 127.0.0.1
        val ipv6Loopback = InetAddress.getByName(IPV6_LOOPBACK_HOST)
        val s = Socket()
        s.connect(InetSocketAddress(ipv6Loopback, port), connectTimeoutMs)
        s.soTimeout = 400
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()

        val banner = StringBuilder()
        val deadline = System.currentTimeMillis() + 1_200L
        while (System.currentTimeMillis() < deadline) {
            when (val c = readCleanChunk()) {
                is Chunk.Data -> {
                    if (c.text.isNotEmpty()) {
                        banner.append(c.text)
                        if (c.text.contains("#") || c.text.contains("$")) break
                    }
                }
                Chunk.Timeout -> Unit
                Chunk.Eof -> throw EOFException("本机 ::1:$port Telnet 握手对端关闭")
            }
        }
        val trimmed = banner.toString().trim()
        if (trimmed.isNotEmpty()) onBanner(trimmed)

        try {
            val initCmd = "stty -echo cols 512 2>/dev/null; set +o emacs +o vi 2>/dev/null\r\n"
            output?.write(initCmd.toByteArray(Charsets.UTF_8))
            output?.flush()
            val drainUntil = System.currentTimeMillis() + 300L
            while (System.currentTimeMillis() < drainUntil) {
                when (val c = readCleanChunk()) {
                    is Chunk.Data -> if (c.text.isEmpty()) break
                    Chunk.Timeout -> break
                    Chunk.Eof -> throw EOFException("本机 ::1:$port Telnet 初始化对端关闭")
                }
            }
        } catch (eof: EOFException) {
            throw eof
        } catch (_: Exception) {
        }
    }

    fun exec(command: String, timeoutMs: Long = 15_000L): LocalShellResult {
        val out = output ?: throw IllegalStateException("本机 Telnet 未连接")
        if (input == null) throw IllegalStateException("本机 Telnet 未连接")
        try {
            socket?.soTimeout = 400
        } catch (_: Exception) {
        }

        val token = UUID.randomUUID().toString().replace("-", "").take(6).lowercase()
        val markerPrefix = "_l6h_${token}:"
        val markerRegex = Regex("""_l6h_${token}:(-?\d+)_""", RegexOption.IGNORE_CASE)

        val payload = "$command\r\necho ${markerPrefix}\$?_\r\n"
        out.write(payload.toByteArray(Charsets.UTF_8))
        out.flush()

        val allOut = StringBuilder()
        val lineBuf = StringBuilder()
        var exitCode = -1
        var finished = false
        var peerClosed = false
        val deadline = System.currentTimeMillis() + timeoutMs

        while (!finished && System.currentTimeMillis() < deadline) {
            when (val c = readCleanChunk()) {
                Chunk.Eof -> {
                    peerClosed = true
                    break
                }
                Chunk.Timeout -> {
                    val pending = lineBuf.toString()
                    val m = markerRegex.find(pending)
                    if (m != null && !pending.contains("\$?")) {
                        val before = pending.substring(0, m.range.first).trim()
                        if (before.isNotEmpty() && !before.contains("echo $markerPrefix", ignoreCase = true)) {
                            allOut.appendLine(before)
                        }
                        exitCode = m.groupValues[1].toIntOrNull() ?: 0
                        finished = true
                    }
                }
                is Chunk.Data -> {
                    if (c.text.isEmpty()) continue
                    lineBuf.append(c.text)
                    while (true) {
                        val nl = lineBuf.indexOf("\n")
                        if (nl < 0) break
                        val rawLine = lineBuf.substring(0, nl).trimEnd('\r')
                        lineBuf.delete(0, nl + 1)

                        val m = markerRegex.find(rawLine)
                        if (m != null) {
                            val before = rawLine.substring(0, m.range.first).trim()
                            if (before.isNotEmpty() && !before.contains("echo $markerPrefix", ignoreCase = true)) {
                                allOut.appendLine(before)
                            }
                            if (!rawLine.contains("\$?")) {
                                exitCode = m.groupValues[1].toIntOrNull() ?: 0
                                finished = true
                                break
                            }
                        } else if (!rawLine.contains(markerPrefix, ignoreCase = true)) {
                            allOut.appendLine(rawLine)
                        }
                    }
                }
            }
        }

        if (!finished && lineBuf.isNotEmpty()) {
            val tail = lineBuf.toString().trim()
            val m = markerRegex.find(tail)
            if (m != null && !tail.contains("\$?")) {
                val before = tail.substring(0, m.range.first).trim()
                if (before.isNotEmpty() && !before.contains("echo $markerPrefix", ignoreCase = true)) {
                    allOut.appendLine(before)
                }
                exitCode = m.groupValues[1].toIntOrNull() ?: 0
                finished = true
            }
        }

        if (!finished) {
            if (peerClosed) throw EOFException("本机 Telnet 对端关闭 (EOF)")
            throw SocketTimeoutException("本机 Telnet 命令执行超时 (${timeoutMs}ms)")
        }
        return LocalShellResult(exitCode, allOut.toString().trim())
    }

    private fun readCleanChunk(): Chunk {
        val inp = input ?: return Chunk.Eof
        val out = output ?: return Chunk.Eof
        val buf = ByteArray(4096)
        val n = try {
            inp.read(buf)
        } catch (_: SocketTimeoutException) {
            return Chunk.Timeout
        }
        if (n < 0) return Chunk.Eof
        if (n == 0) return Chunk.Data("")

        val clean = ByteArrayOutputStream(n)
        var i = 0
        while (i < n) {
            val b = buf[i].toInt() and 0xFF
            if (b == 255) { // IAC
                if (i + 1 >= n) break
                val cmd = buf[i + 1].toInt() and 0xFF
                when (cmd) {
                    255 -> {
                        clean.write(255)
                        i += 2
                    }
                    251, 252, 253, 254 -> {
                        if (i + 2 < n) {
                            val opt = buf[i + 2].toInt() and 0xFF
                            val reply = when (cmd) {
                                253 -> 252
                                251 -> 254
                                else -> -1
                            }
                            if (reply != -1) {
                                try {
                                    out.write(byteArrayOf(255.toByte(), reply.toByte(), opt.toByte()))
                                    out.flush()
                                } catch (_: Exception) {
                                }
                            }
                        }
                        i += 3
                    }
                    250 -> {
                        i += 2
                        while (i + 1 < n) {
                            if ((buf[i].toInt() and 0xFF) == 255 && (buf[i + 1].toInt() and 0xFF) == 240) {
                                i += 2
                                break
                            }
                            i++
                        }
                    }
                    else -> i += 2
                }
            } else {
                clean.write(b)
                i++
            }
        }
        return Chunk.Data(clean.toString("UTF-8"))
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        input = null
        output = null
    }

    companion object {
        const val IPV6_LOOPBACK_HOST = "::1"
        const val DEFAULT_TELNET_PORT = 23
    }
}
