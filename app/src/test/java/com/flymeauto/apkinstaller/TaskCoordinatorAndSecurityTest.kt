package com.flymeauto.apkinstaller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TaskCoordinatorAndSecurityTest {

    @Test
    fun test05_singleFlightPreventsOverlap_andCancelClosesResourceAndAllowsRestart() {
        val coordinator = TaskCoordinator()
        val task1Started = CountDownLatch(1)
        val resourceClosed = AtomicBoolean(false)
        val task1Finished = CountDownLatch(1)

        val started1 = coordinator.launchExclusive("任务1运行中") { ctx ->
            val fakeSocket = Closeable { resourceClosed.set(true) }
            ctx.registerResource(fakeSocket)
            task1Started.countDown()
            try {
                while (!ctx.isCancelled()) {
                    Thread.sleep(20)
                }
            } finally {
                task1Finished.countDown()
            }
        }
        assertTrue(started1)
        assertTrue(task1Started.await(2, TimeUnit.SECONDS))

        // 重复点击不能启动重叠任务
        val overlap = coordinator.launchExclusive("重叠任务") { }
        assertFalse("同一时间不得启动重叠任务", overlap)

        // 主动取消应显式关闭资源并释放运行状态
        assertTrue(coordinator.cancelActiveTask())
        assertTrue("取消时必须显式关闭注册的连接资源", resourceClosed.get())
        assertTrue(task1Finished.await(2, TimeUnit.SECONDS))

        // 等待协调器清理完成
        val waitUntil = System.currentTimeMillis() + 2000
        while (coordinator.isTaskRunning() && System.currentTimeMillis() < waitUntil) {
            Thread.sleep(10)
        }
        assertFalse(coordinator.isTaskRunning())
        assertTrue(coordinator.uiState.value.logText.contains("[取消]"))
        assertFalse(coordinator.uiState.value.logText.contains("[异常中断]"))

        // 取消后可重新启动新任务
        val task2Ran = CountDownLatch(1)
        val started2 = coordinator.launchExclusive("任务2运行中") {
            task2Ran.countDown()
        }
        assertTrue(started2)
        assertTrue(task2Ran.await(2, TimeUnit.SECONDS))
        coordinator.shutdown()
    }

    @Test
    fun test14_logBufferCapsSize_coalescesProgress_andRedactsSecrets() {
        val buf = LogBuffer(maxLines = 20, maxChars = 1200, timeProvider = { "10:00:00" })
        buf.registerSecret("secretToken987654")

        buf.append("[HTTP] 启动服务 http://[2001:db8::1]:8088/dl/secretToken987654/target.apk")
        // 连续 10 条进度日志应合并为 1 条
        for (i in 1..10) {
            buf.append("[HTTP] 传输进度: ${i}.0 MB (${i * 10}%)")
        }
        buf.append("[结果] ✅ 安装成功")

        val rendered = buf.render()
        assertFalse("日志不能包含明文凭证", rendered.contains("secretToken987654"))
        assertTrue(rendered.contains("/dl/***/target.apk"))
        assertEquals("连续进度日志应合并为 1 行，总计 3 行", 3, buf.lineCount())
        assertTrue(rendered.contains("10.0 MB (100%)"))
        assertTrue(rendered.contains("安装成功"))

        // 长日志压测：行数和字符数严格受上限约束
        for (i in 1..100) {
            buf.append("普通日志条目 #$i " + "x".repeat(40))
        }
        assertTrue(buf.lineCount() <= 20)
        assertTrue(buf.charCount() <= 1200)
    }

    @Test
    fun test12_adbIdentityMigrationMovesLegacyKeysAndDeletesOldCopy() {
        val tempRoot = Files.createTempDirectory("l6dl_id_test").toFile()
        try {
            val legacyDir = File(tempRoot, "files").apply { mkdirs() }
            val noBackupDir = File(tempRoot, "no_backup").apply { mkdirs() }
            val legacyPriv = File(legacyDir, "adbkey").apply { writeText("PRIVATE_KEY_DATA") }
            val legacyPub = File(legacyDir, "adbkey.pub").apply { writeText("PUBLIC_KEY_DATA") }
            val targetPriv = File(noBackupDir, "adbkey")
            val targetPub = File(noBackupDir, "adbkey.pub")

            val migrated = AdbIdentityStore.migratePairIfNeeded(
                legacyPriv = legacyPriv,
                legacyPub = legacyPub,
                targetPriv = targetPriv,
                targetPub = targetPub,
                label = "车机 ADB"
            )

            assertTrue(migrated)
            assertTrue(targetPriv.exists())
            assertTrue(targetPub.exists())
            assertEquals("PRIVATE_KEY_DATA", targetPriv.readText())
            assertEquals("PUBLIC_KEY_DATA", targetPub.readText())
            assertFalse("旧目录私钥应被删除以避免被备份", legacyPriv.exists())
            assertFalse("旧目录公钥应被删除以避免被备份", legacyPub.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
