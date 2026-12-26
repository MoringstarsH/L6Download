package com.flymeauto.apkinstaller

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalApkHttpServerTest {

    @Test
    fun test04_accessControl_missingWrongOldToken_wrongSource_headAndGet_thenStop() {
        val payload = "PK\u0003\u0004hello-l6download-test-apk-payload".toByteArray(Charsets.UTF_8)
        val logs = mutableListOf<String>()

        // 先构造一个“上一任务”服务获取旧凭证
        val previousToken = LocalApkHttpServer.generateAccessToken()

        val server = LocalApkHttpServer(
            openApkStream = { ByteArrayInputStream(payload) },
            apkSize = payload.size.toLong(),
            port = 0,
            bindHost = "127.0.0.1",
            allowedRemoteHost = "127.0.0.1",
            allowSameIpv6Prefix64 = false,
            log = { logs.add(it) }
        )
        server.start()
        val port = server.boundPort

        try {
            // 1. 缺少凭证 -> 403
            val missingConn = URL("http://127.0.0.1:$port/target.apk").openConnection() as HttpURLConnection
            assertEquals(403, missingConn.responseCode)
            missingConn.disconnect()

            // 2. 上一任务凭证 -> 403
            val oldConn = URL("http://127.0.0.1:$port/dl/$previousToken/target.apk").openConnection() as HttpURLConnection
            assertEquals(403, oldConn.responseCode)
            oldConn.disconnect()

            // 3. 来源校验逻辑：非目标来源拒绝
            assertFalse(server.isSourceAllowed(InetAddress.getByName("127.0.0.2")))
            assertTrue(server.isSourceAllowed(InetAddress.getByName("127.0.0.1")))

            // 4. 合法 HEAD 预检返回 200 且不消耗下载资格、不写入目标传输记录
            val headConn = URL(server.buildTargetUrl("127.0.0.1")).openConnection() as HttpURLConnection
            headConn.requestMethod = "HEAD"
            assertEquals(200, headConn.responseCode)
            assertEquals(payload.size, headConn.contentLength)
            headConn.disconnect()
            assertNull("HEAD 预检不应记录为 GET 传输", server.getTargetTransferRecord())

            // 5. 合法 GET 完成完整下载
            val getConn = URL(server.buildTargetUrl("127.0.0.1")).openConnection() as HttpURLConnection
            assertEquals(200, getConn.responseCode)
            val downloaded = getConn.inputStream.use { it.readBytes() }
            getConn.disconnect()
            assertArrayEquals(payload, downloaded)

            // 6. 日志中绝不泄露明文凭证
            assertTrue("日志中不能出现明文临时凭证", logs.none { it.contains(server.accessToken) })
        } finally {
            server.close()
            server.close() // 幂等关闭验证
        }
        val rec = server.getTargetTransferRecord()
        assertNotNull(rec)
        assertTrue(rec!!.succeeded)
        assertTrue(rec.eofReached)
        assertEquals(payload.size.toLong(), rec.bytesSent)
        assertNotNull(rec.sha256Hex)

        // 7. 服务关闭后不再提供文件，且端口可复用
        try {
            val afterConn = URL("http://127.0.0.1:$port/dl/${server.accessToken}/target.apk").openConnection() as HttpURLConnection
            afterConn.connectTimeout = 500
            afterConn.readTimeout = 500
            afterConn.responseCode
            fail("服务关闭后不应再接受连接")
        } catch (_: IOException) {
            // expected
        }

        val server2 = LocalApkHttpServer(
            openApkStream = { ByteArrayInputStream(payload) },
            apkSize = payload.size.toLong(),
            port = port,
            bindHost = "127.0.0.1",
            allowedRemoteHost = "127.0.0.1",
            allowSameIpv6Prefix64 = false
        )
        server2.start()
        assertEquals(port, server2.boundPort)
        server2.close()
    }

    @Test
    fun test03_workerExceptionIsolation_safOpenFailure_andUnrelatedBadConnection() {
        val reportedErrors = mutableListOf<String>()
        val errorLatch = CountDownLatch(1)

        // SAF 打开失败场景：工作线程捕获异常不崩溃，记录目标传输失败并通知回调
        val failingServer = LocalApkHttpServer(
            openApkStream = { throw IOException("SAF permission revoked") },
            apkSize = 1024L,
            port = 0,
            bindHost = "127.0.0.1",
            allowedRemoteHost = "127.0.0.1",
            allowSameIpv6Prefix64 = false,
            onTargetTransferError = {
                reportedErrors.add(it)
                errorLatch.countDown()
            }
        )
        failingServer.start()
        try {
            val conn = URL(failingServer.buildTargetUrl("127.0.0.1")).openConnection() as HttpURLConnection
            assertEquals(500, conn.responseCode)
            conn.disconnect()
            assertTrue(errorLatch.await(2, TimeUnit.SECONDS))
            val rec = failingServer.getTargetTransferRecord()
            assertNotNull(rec)
            assertFalse(rec!!.succeeded)
            assertTrue(reportedErrors.isNotEmpty())
        } finally {
            failingServer.close()
        }

        // 无关异常连接（立即断开 + 超大请求头 431）不得影响后续合法下载
        val goodPayload = "valid-apk-bytes-after-noise".toByteArray(Charsets.UTF_8)
        val server = LocalApkHttpServer(
            openApkStream = { ByteArrayInputStream(goodPayload) },
            apkSize = goodPayload.size.toLong(),
            port = 0,
            bindHost = "127.0.0.1",
            allowedRemoteHost = "127.0.0.1",
            allowSameIpv6Prefix64 = false,
            socketReadTimeoutMs = 1000
        )
        server.start()
        try {
            // 无关半开连接直接关闭
            Socket("127.0.0.1", server.boundPort).close()

            // 超大请求头 -> 431
            Socket("127.0.0.1", server.boundPort).use { s ->
                s.soTimeout = 2000
                val hugeHeader = buildString {
                    append("GET /invalid HTTP/1.1\r\n")
                    repeat(40) { append("X-Noise-$it: ${"A".repeat(300)}\r\n") }
                    append("\r\n")
                }
                s.getOutputStream().write(hugeHeader.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                val resp = s.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("超大请求头应返回 431，实际: $resp", resp.contains("431"))
            }

            assertNull("无关连接异常不应污染目标传输状态", server.getTargetTransferRecord())

            // 随后的合法 GET 仍应正常完成
            val getConn = URL(server.buildTargetUrl("127.0.0.1")).openConnection() as HttpURLConnection
            assertEquals(200, getConn.responseCode)
            assertArrayEquals(goodPayload, getConn.inputStream.use { it.readBytes() })
            getConn.disconnect()
        } finally {
            server.close()
        }
        val rec = server.getTargetTransferRecord()
        assertNotNull(rec)
        assertTrue(rec!!.succeeded)
    }

    @Test
    fun test08_closeAbortsActiveSlowConnectionCleanly() {
        val streamStarted = CountDownLatch(1)
        val slowStream = object : InputStream() {
            override fun read(): Int {
                streamStarted.countDown()
                Thread.sleep(5_000)
                return -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                streamStarted.countDown()
                Thread.sleep(5_000)
                return -1
            }
        }

        val server = LocalApkHttpServer(
            openApkStream = { slowStream },
            apkSize = 1024L,
            port = 0,
            bindHost = "127.0.0.1",
            allowedRemoteHost = "127.0.0.1",
            allowSameIpv6Prefix64 = false
        )
        server.start()
        val clientThread = Thread {
            try {
                val conn = URL(server.buildTargetUrl("127.0.0.1")).openConnection() as HttpURLConnection
                conn.readTimeout = 5000
                conn.inputStream.use { it.readBytes() }
            } catch (_: Exception) {
            }
        }.apply { start() }

        assertTrue(streamStarted.await(2, TimeUnit.SECONDS))
        val closeStart = System.currentTimeMillis()
        server.close()
        val closeElapsed = System.currentTimeMillis() - closeStart
        clientThread.join(2000)
        assertTrue("close() 应在短时间内终止慢连接并退出，实际耗时 ${closeElapsed}ms", closeElapsed < 3000)
    }
}
