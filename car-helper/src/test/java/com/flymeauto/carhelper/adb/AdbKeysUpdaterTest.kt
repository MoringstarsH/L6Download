package com.flymeauto.carhelper.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class AdbKeysUpdaterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun generateValidPubKeyLine(): String {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        return AndroidAdbPubKeyEncoder.encodeLine(kp.public as RSAPublicKey, AdbKeysUpdater.KEY_COMMENT)
    }

    @Test
    fun createsNewAdbKeysWhenMissing_andAppliesPermissions() {
        val target = File(tmp.root, "misc/adb/adb_keys")
        val keyLine = generateValidPubKeyLine()
        val permCalls = mutableListOf<String>()

        val res = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = keyLine,
            timestampMs = 1700000000L,
            applyPermissions = { f -> permCalls.add(f.name) }
        )

        assertTrue(res.succeeded)
        assertTrue(res.verifiedReadback)
        assertEquals(0, res.removedOldEntries)
        assertEquals(listOf(keyLine), target.readLines().filter { it.isNotBlank() })
        assertTrue(permCalls.isNotEmpty())
    }

    @Test
    fun backsUpOriginal_dedupsOldL6HelperEntries_andPreservesOtherKeys() {
        val target = File(tmp.root, "adb_keys")
        val otherKey = "AAAAB3NzaOtherDeviceKeyData1234567890 user@pc"
        val oldKey1 = generateValidPubKeyLine()
        val oldKey2 = generateValidPubKeyLine()
        val newKey = generateValidPubKeyLine()

        target.writeText("$otherKey\n$oldKey1\n$oldKey2\n", Charsets.UTF_8)

        val res = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = newKey,
            timestampMs = 1700001234L,
            applyPermissions = {}
        )

        assertTrue(res.succeeded)
        assertTrue(res.verifiedReadback)
        assertEquals(2, res.removedOldEntries)
        assertNotNull(res.backupPath)
        val backupFile = File(res.backupPath!!)
        assertTrue(backupFile.exists())
        assertTrue(backupFile.readText().contains(oldKey1))

        val finalLines = target.readLines().filter { it.isNotBlank() }
        assertEquals(listOf(otherKey, newKey), finalLines)
    }

    @Test
    fun usesStandardSystemShellOwnershipSpec() {
        assertEquals("0640", AdbKeysUpdater.DEFAULT_CHMOD_MODE)
        assertEquals("1000:2000", AdbKeysUpdater.DEFAULT_CHOWN_SPEC)
    }

    @Test
    fun rejectsMalformedOrWrongCommentPubKeyLine() {
        val target = File(tmp.root, "adb_keys")
        val res1 = AdbKeysUpdater.updateAtomically(target, "short bad@comment", applyPermissions = {})
        assertFalse(res1.succeeded)
        assertFalse(target.exists())

        val res2 = AdbKeysUpdater.updateAtomically(target, "A".repeat(400) + " evil@other", applyPermissions = {})
        assertFalse(res2.succeeded)
        assertFalse(target.exists())
    }
}
