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
        assertEquals("必须统一走 Telnet 23 端口", 23, connectedPort)
        assertTrue(status.isAdbRunning)
        assertTrue(status.isTcp5555Active)
        assertTrue(status.tcp5555Reachable)
        assertEquals("ON", status.buttonVisible)
        assertEquals("5555", status.tcpPort)
        assertTrue(status.toDisplaySummary().contains("无线 ADB 已开启"))
        assertTrue(fakeTelnet.commands.first().startsWith("/system/bin/setprop persist.service.adb.button.visible ON"))
    }

    @Test
    fun cleanSingleValue_handlesPromptAndEmptyOutput() {
        assertEquals("ON", CarAdbControlManager.cleanSingleValue(":/ # ON\n:/ # "))
        assertEquals("5555", CarAdbControlManager.cleanSingleValue("5555"))
        assertEquals("", CarAdbControlManager.cleanSingleValue(":/ # \n"))
    }
}
