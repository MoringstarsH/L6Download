package com.flymeauto.apkinstaller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

class TelnetClientTest {

    @Test
    fun test06_eofExitsImmediatelyWithoutSpinningToTimeout() {
        val pipedIn = PipedInputStream()
        val pipedOut = PipedOutputStream(pipedIn)
        val clientOut = ByteArrayOutputStream()

        // 模拟对端返回一行部分输出后直接关闭连接（EOF）
        val writerThread = Thread {
            Thread.sleep(30)
            pipedOut.write("partial output\r\n".toByteArray(Charsets.UTF_8))
            pipedOut.flush()
            pipedOut.close()
        }.apply { start() }

        val startMs = System.currentTimeMillis()
        TelnetClient(pipedIn, clientOut).use { client ->
            try {
                client.exec("echo hello", timeoutMs = 300_000) {}
                fail("对端 EOF 时必须立即抛出 EOFException，不能返回成功或空转超时")
            } catch (_: EOFException) {
                val elapsed = System.currentTimeMillis() - startMs
                assertTrue("EOF 应在 2 秒内立即返回，实际耗时 ${elapsed}ms", elapsed < 2_000)
            }
        }
        writerThread.join(1000)
    }

    @Test
    fun test06_temporaryReadTimeoutRecoversAndCompletes() {
        val clientOut = ByteArrayOutputStream()
        val reads = AtomicInteger(0)

        // 前两次 read 抛 SocketTimeoutException（模拟短暂网络停顿），第三次返回实际结果与哨兵
        val flakyInput = object : InputStream() {
            override fun read(): Int = -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = reads.incrementAndGet()
                if (n <= 2) {
                    throw SocketTimeoutException("temporary pause #$n")
                }
                val sent = clientOut.toString("UTF-8")
                val marker = Regex("""echo (_fa_[a-f0-9]+:)""").find(sent)?.groupValues?.get(1)
                    ?: error("missing marker in sent payload: $sent")
                val reply = "uid=0(root)\r\n${marker}0_\r\n".toByteArray(Charsets.UTF_8)
                System.arraycopy(reply, 0, b, off, reply.size)
                return reply.size
            }
        }

        val lines = mutableListOf<String>()
        TelnetClient(flakyInput, clientOut).use { client ->
            val res = client.exec("id", timeoutMs = 5_000) { lines.add(it) }
            assertEquals(0, res.exitCode)
            assertTrue(res.output.contains("uid=0(root)"))
            assertTrue(lines.any { it.contains("uid=0(root)") })
        }
    }
}
