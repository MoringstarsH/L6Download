package com.flymeauto.apkinstaller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarAdbControlManagerTest {

    private class FakeTelnet(
        private val onExec: (String) -> ShellResult
    ) : TelnetTransport {
        val commands = mutableListOf<String>()
        override fun connect(onBanner: (String) -> Unit) = onBanner(":/ #")
        override fun exec(command: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult {
            commands.add(command)
            return onExec(command)
        }
        override fun close() = Unit
    }

    @Test
    fun enableAndDisableCommands_areShortIndividualLines_alwaysShowButton_andNeverTouchUsbConfig() {
        val enableCmds = CarAdbControlManager.buildEnableCommands()
        val disableCmds = CarAdbControlManager.buildDisableCommands()

        assertEquals("/system/bin/setprop persist.service.adb.button.visible ON", enableCmds.first())
        assertTrue(enableCmds.all { it.length < 75 })
        assertTrue(enableCmds.any { it.contains("service.adb.tcp.port 5555") })
        assertTrue(enableCmds.any { it.contains("start adbd") })
        assertTrue(enableCmds.none { it.contains("sys.usb.config") })

        assertEquals("/system/bin/setprop persist.service.adb.button.visible ON", disableCmds.first())
        assertTrue(disableCmds.all { it.length < 75 })
        assertTrue(disableCmds.any { it.contains("service.adb.tcp.port -1") })
        assertTrue(disableCmds.any { it.contains("stop adbd") })
        assertTrue(disableCmds.none { it.contains("sys.usb.config") })
    }

    @Test
    fun enableAndQuery_connectViaPort23_stripPromptPrefix_andProbe5555() {
        var connectedPort = -1
        val fakeTelnet = FakeTelnet { cmd ->
            when {
                cmd.contains("persist.service.adb.button.visible") && cmd.contains("getprop") ->
                    ShellResult(0, ":/ # ON\n")
                cmd.contains("service.adb.tcp.port") && cmd.contains("getprop") ->
                    ShellResult(0, ":/ # 5555\n")
                cmd.contains("persist.service.adb.enable") && cmd.contains("getprop") ->
                    ShellResult(0, "1\n")
                cmd.contains("init.svc.adbd") && cmd.contains("getprop") ->
                    ShellResult(0, ":/ # running\n")
                cmd.contains("settings get global adb_enabled") ->
                    ShellResult(0, "1\n")
                else -> ShellResult(0, "")
            }
        }

        val manager = CarAdbControlManager(
            telnetFactory = { _, port ->
                connectedPort = port
                fakeTelnet
            },
            tcp5555Prober = { true }
        )

        val status = manager.enableAdb("2001:db8::10") {}
        assertEquals("默认走 Telnet 23 端口", 23, connectedPort)
        assertTrue(status.isAdbRunning)
        assertEquals(5555, status.configuredTcpPort)
        assertTrue(status.tcp5555Reachable)
        assertEquals("ON", status.buttonVisible)
        assertEquals("5555", status.tcpPort)
        assertTrue(status.toDisplaySummary().contains("手机 TCP 5555 可达"))
        assertTrue(fakeTelnet.commands.first().startsWith("/system/bin/setprop persist.service.adb.button.visible ON"))
    }

    @Test
    fun cleanSingleValue_handlesPromptAndEmptyOutput() {
        assertEquals("ON", CarAdbControlManager.cleanSingleValue(":/ # ON\n:/ # "))
        assertEquals("5555", CarAdbControlManager.cleanSingleValue("5555"))
        assertEquals("", CarAdbControlManager.cleanSingleValue(":/ # \n"))
    }

    @Test
    fun runningWithConfiguredPortCannotOverrideFailedProbe() {
        val ports = mutableListOf<Int>()
        var configured = "5555"
        val manager = CarAdbControlManager(
            telnetPort = 2323,
            telnetFactory = { _, port ->
                ports.add(port)
                FakeTelnet { cmd ->
                    ShellResult(0, when {
                        "init.svc.adbd" in cmd -> "running"
                        "getprop service.adb.tcp.port" in cmd -> configured
                        else -> ""
                    })
                }
            },
            tcp5555Prober = { false }
        )
        val logs = mutableListOf<String>()
        val status = manager.enableAdb("192.0.2.1") { logs.add(it) }
        assertTrue(status.isAdbRunning)
        assertEquals(5555, status.configuredTcpPort)
        assertFalse(status.tcp5555Reachable)
        assertTrue(status.toDisplaySummary().contains("5555 不可达"))
        assertFalse(logs.any { "已就绪" in it || "已开启" in it })
        configured = "6000"
        val other = manager.queryStatus("192.0.2.1") {}
        assertEquals(6000, other.configuredTcpPort)
        assertTrue(other.toDisplaySummary().contains("5555 不可达"))
        manager.disableAdb("192.0.2.1") {}
        assertEquals(listOf(2323, 2323, 2323), ports)
    }
}
