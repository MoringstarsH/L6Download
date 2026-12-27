package com.flymeauto.carhelper.service

import com.flymeauto.carhelper.adb.AuthRevokedException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LocalActionTest {
    @Test fun localFailuresReachUiAndCancellationPropagates() {
        val errors = mutableListOf<String>()
        runLocalAction("初始化", { errors.add(it) }) { throw AuthRevokedException("代次已撤销") }
        runLocalAction("悬浮窗", { errors.add(it) }) { throw IOException("代次文件不可读") }
        assertEquals(listOf("初始化 失败：代次已撤销", "悬浮窗 失败：代次文件不可读"), errors)
        assertThrows(CancellationException::class.java) {
            runLocalAction("取消", { fail(it) }) { throw CancellationException() }
        }
    }
}
