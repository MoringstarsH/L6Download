package com.flymeauto.apkinstaller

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

data class ShellResult(
    val exitCode: Int,
    val output: String
)

interface TelnetTransport : Closeable {
    fun connect(onBanner: (String) -> Unit)
    fun exec(command: String, timeoutMs: Long = 300_000, onLine: (String) -> Unit = {}): ShellResult
}

/**
 * 轻量级纯 Socket Telnet 客户端，支持 IPv6 / IPv4 双栈连接。
 * 针对车机 80 列 PTY 折行/回显导致的长命令截断问题：
 * 1. 连接后尝试关闭回显与行编辑模式并加宽列数；
 * 2. 将主命令与超短全小写结束哨兵分两行发送，并用忽略大小写匹配退出码；
 * 3. 明确区分读取超时（临时无数据）与对端 EOF（连接断开），EOF 立即抛出 EOFException 避免空转。
 */
class TelnetClient private constructor(
    private val host: String?,
    private val port: Int,
    private val connectTimeoutMs: Int,
    injectedInput: InputStream?,
    injectedOutput: OutputStream?,
    injectedSocket: Socket?
) : TelnetTransport {

    constructor(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 10_000
    ) : this(host, port, connectTimeoutMs, null, null, null)

    internal constructor(
        inputStream: InputStream,
        outputStream: OutputStream,
        socket: Socket? = null
    ) : this(null, 0, 10_000, inputStream, outputStream, socket)

    private sealed class ReadChunkResult {
        data class Data(val text: String) : ReadChunkResult()
        object Timeout : ReadChunkResult()
        object Eof : ReadChunkResult()
    }

    @Volatile
    private var socket: Socket? = injectedSocket
    @Volatile
    private var input: InputStream? = injectedInput
    @Volatile
    private var output: OutputStream? = injectedOutput

    override fun connect(onBanner: (String) -> Unit) {
        val targetHost = host ?: return
        val cleanHost = LocalApkHttpServer.normalizeHost(targetHost)
        val inetAddr = InetAddress.getByName(cleanHost)
        val s = Socket()
        s.connect(InetSocketAddress(inetAddr, port), connectTimeoutMs)
        s.soTimeout = 400
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()

        // 读取车机 Telnet 初始欢迎信息或提示符（最长等待 1.5s）
        val banner = StringBuilder()
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline) {
            when (val res = readCleanChunk()) {
                is ReadChunkResult.Data -> {
                    if (res.text.isNotEmpty()) {
                        banner.append(res.text)
                        if (res.text.contains("#") || res.text.contains("$")) {
                            break
                        }
                    }
                }
                ReadChunkResult.Timeout -> Unit
                ReadChunkResult.Eof -> throw EOFException("Telnet 握手阶段对端关闭连接 (EOF)")
            }
        }
        val text = banner.toString().trim()
        if (text.isNotEmpty()) {
            onBanner(text)
        }

        // 关闭车机 PTY 回显与 mksh 交互式行编辑（80列横向滚动），防止长命令回显截断哨兵
        try {
            val initCmd = "stty -echo cols 512 2>/dev/null; set +o emacs +o vi 2>/dev/null\r\n"
            output?.write(initCmd.toByteArray(Charsets.UTF_8))
            output?.flush()
            val drainUntil = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < drainUntil) {
                when (val res = readCleanChunk()) {
                    is ReadChunkResult.Data -> if (res.text.isEmpty()) break
                    ReadChunkResult.Timeout -> break
                    ReadChunkResult.Eof -> throw EOFException("Telnet 初始化阶段对端关闭连接 (EOF)")
                }
            }
        } catch (eof: EOFException) {
            throw eof
        } catch (_: Exception) {
        }
    }

    override fun exec(
        command: String,
        timeoutMs: Long,
        onLine: (String) -> Unit
    ): ShellResult {
        val out = output ?: throw IllegalStateException("Telnet 未连接")
        if (input == null) throw IllegalStateException("Telnet 未连接")
        try {
            socket?.soTimeout = 500
        } catch (_: Exception) {
        }

        val token = UUID.randomUUID().toString().replace("-", "").take(6).lowercase()
        val markerPrefix = "_fa_${token}:"
        val markerRegex = Regex("""_fa_${token}:(-?\d+)_""", RegexOption.IGNORE_CASE)

        // 主命令与超短全小写哨兵分两行发送，避免超过 80 列或大小写转换导致匹配失败
        val payload = "$command\r\necho ${markerPrefix}\$?_\r\n"
        out.write(payload.toByteArray(Charsets.UTF_8))
        out.flush()

        val allOutput = StringBuilder()
        val lineBuffer = StringBuilder()
        var exitCode = -1
        var finished = false
        var peerClosed = false
        val deadline = System.currentTimeMillis() + timeoutMs

        while (!finished && System.currentTimeMillis() < deadline) {
            when (val res = readCleanChunk()) {
                ReadChunkResult.Eof -> {
                    peerClosed = true
                    break
                }
                ReadChunkResult.Timeout -> {
                    val pending = lineBuffer.toString()
                    val m = markerRegex.find(pending)
                    if (m != null && !pending.contains("\$?")) {
                        val before = pending.substring(0, m.range.first).trim()
                        if (before.isNotEmpty() && !before.contains("echo ${markerPrefix}", ignoreCase = true)) {
                            allOutput.appendLine(before)
                            onLine(before)
                        }
                        exitCode = m.groupValues[1].toIntOrNull() ?: 0
                        finished = true
                    }
                    continue
                }
                is ReadChunkResult.Data -> {
                    if (res.text.isEmpty()) continue
                    lineBuffer.append(res.text)
                    while (true) {
                        val nlIdx = lineBuffer.indexOf("\n")
                        if (nlIdx < 0) break
                        val rawLine = lineBuffer.substring(0, nlIdx).trimEnd('\r')
                        lineBuffer.delete(0, nlIdx + 1)

                        val match = markerRegex.find(rawLine)
                        if (match != null) {
                            val beforeMarker = rawLine.substring(0, match.range.first).trim()
                            if (beforeMarker.isNotEmpty() && !beforeMarker.contains("echo ${markerPrefix}", ignoreCase = true)) {
                                allOutput.appendLine(beforeMarker)
                                onLine(beforeMarker)
                            }
                            if (!rawLine.contains("\$?")) {
                                exitCode = match.groupValues[1].toIntOrNull() ?: 0
                                finished = true
                                break
                            }
                        } else {
                            if (rawLine.contains(markerPrefix, ignoreCase = true)) continue
                            allOutput.appendLine(rawLine)
                            if (rawLine.isNotBlank()) {
                                onLine(rawLine)
                            }
                        }
                    }
                }
            }
        }

        if (!finished && lineBuffer.isNotEmpty()) {
            val tail = lineBuffer.toString().trim()
            val match = markerRegex.find(tail)
            if (match != null && !tail.contains("\$?")) {
                val beforeMarker = tail.substring(0, match.range.first).trim()
                if (beforeMarker.isNotEmpty() && !beforeMarker.contains("echo ${markerPrefix}", ignoreCase = true)) {
                    allOutput.appendLine(beforeMarker)
                    onLine(beforeMarker)
                }
                exitCode = match.groupValues[1].toIntOrNull() ?: 0
                finished = true
            } else if (tail.isNotEmpty() && !tail.contains(markerPrefix, ignoreCase = true)) {
                allOutput.appendLine(tail)
                onLine(tail)
            }
        }

        if (!finished) {
            if (peerClosed) {
                throw EOFException("Telnet 连接已由对端关闭 (EOF)，命令尚未返回结束标记")
            }
            throw SocketTimeoutException("Telnet 命令执行超时 (${timeoutMs / 1000}s)")
        }
        return ShellResult(exitCode, allOutput.toString())
    }

    private fun readCleanChunk(): ReadChunkResult {
        val inp = input ?: return ReadChunkResult.Eof
        val out = output ?: return ReadChunkResult.Eof
        val buf = ByteArray(4096)
        val n = try {
            inp.read(buf)
        } catch (_: SocketTimeoutException) {
            return ReadChunkResult.Timeout
        }
        if (n < 0) return ReadChunkResult.Eof
        if (n == 0) return ReadChunkResult.Data("")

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
                                253 -> 252 // DO -> WONT
                                251 -> 254 // WILL -> DONT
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
        return ReadChunkResult.Data(clean.toString("UTF-8"))
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            output?.close()
        } catch (_: Exception) {
        }
        socket = null
        input = null
        output = null
    }
}
