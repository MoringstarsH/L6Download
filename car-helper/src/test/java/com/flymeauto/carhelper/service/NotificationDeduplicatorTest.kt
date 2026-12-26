package com.flymeauto.carhelper.service

import com.flymeauto.carhelper.adb.LocalAdbShellStatus
import com.flymeauto.carhelper.server.PairingCodeState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationDeduplicatorTest {

    @Test
    fun suppressesRepeatedNotificationsDuringCountdownTicks_andEmitsOnRealStatusChange() {
        val baseState = CarHelperUiState(
            serverRunning = true,
            serverPort = 18623,
            lanAddresses = listOf("10.78.95.10"),
            pairingCode = PairingCodeState("123456", 999999L, 299L),
            adbStatus = LocalAdbShellStatus(adbConnected = false, stage = "未初始化")
        )
        val initial = CarHelperService.buildNotificationContent(baseState)
        val dedup = NotificationDeduplicator(initial)

        // Pairing countdown changes every second, but notification title & text stay identical -> MUST NOT notify
        val tick1 = CarHelperService.buildNotificationContent(
            baseState.copy(pairingCode = PairingCodeState("123456", 999999L, 298L))
        )
        val tick2 = CarHelperService.buildNotificationContent(
            baseState.copy(pairingCode = PairingCodeState("123456", 999999L, 297L))
        )
        assertFalse(dedup.shouldNotify(tick1))
        assertFalse(dedup.shouldNotify(tick2))

        // Actual ADB state change -> MUST notify once, then suppress duplicates
        val connected = CarHelperService.buildNotificationContent(
            baseState.copy(adbStatus = LocalAdbShellStatus(adbConnected = true, tlsPort = 38975, adbShellUid = 0))
        )
        assertTrue(dedup.shouldNotify(connected))
        assertFalse(dedup.shouldNotify(connected))
    }
}
