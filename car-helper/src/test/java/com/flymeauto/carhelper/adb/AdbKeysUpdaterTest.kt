package com.flymeauto.carhelper.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class AdbKeysUpdaterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun reportsBackupAfterPostReplacementPermissionFailure() {
        val target = tmp.newFile("adb_keys")
        target.writeText("original\n")
        val key = generateValidPubKeyLine()
        val result = AdbKeysUpdater.updateAtomically(target, key, 1700000000L,
            applyPermissions = { if (it == target) throw IOException("restorecon failed") })
        assertFalse(result.succeeded)
        assertTrue(result.message.contains("原文件已替换，已留备份可恢复"))
        assertTrue(target.readText().contains(key))
        assertEquals("original\n", File(result.backupPath!!).readText())
    }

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

    @Test
    fun p107_prunesBackupsToMaxFive_andPreservesOriginalWhenAtomicMoveFails() {
        val target = File(tmp.root, "adb_keys")
        target.writeText("AAAAB3ExistingKey user@pc\n", Charsets.UTF_8)

        for (i in 1..8) {
            val res = AdbKeysUpdater.updateAtomically(
                targetFile = target,
                pubkeyLine = generateValidPubKeyLine(),
                timestampMs = 1700000000L + i,
                applyPermissions = {}
            )
            assertTrue(res.succeeded)
        }
        val backups = tmp.root.listFiles()?.filter { it.name.startsWith("adb_keys.bak.") }.orEmpty()
        assertTrue("最多保留 5 份旧备份，实际=${backups.size}", backups.size <= AdbKeysUpdater.MAX_BACKUP_COUNT)

        val beforeContent = target.readText(Charsets.UTF_8)
        val failed = AdbKeysUpdater.updateAtomically(
            targetFile = target,
            pubkeyLine = generateValidPubKeyLine(),
            timestampMs = 1700000999L,
            applyPermissions = {},
            atomicReplacer = { _, _ -> throw IOException("simulated atomic move failure") }
        )
        assertFalse(failed.succeeded)
        assertEquals("原子替换失败必须完整保留原文件内容", beforeContent, target.readText(Charsets.UTF_8))
    }

    @Test
    fun p108_keyMaterialStoreRegeneratesWhenPrivateKeyAndCertPublicKeyMismatch() {
        val dir = tmp.newFolder("adb_key_pair_check")
        val store1 = AdbKeyMaterialStore(dir)
        val first = store1.loadOrGenerate()

        // 用另一套 RSA 私钥覆盖 pk8 文件，制造私钥与证书公钥不匹配
        val otherKp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        File(dir, "l6helper_adb_key.pk8").writeBytes(otherKp.private.encoded)

        val store2 = AdbKeyMaterialStore(dir)
        val reloaded = store2.loadOrGenerate()
        assertTrue(
            "重载发现不匹配时应重新生成并满足同源签名校验",
            AdbKeyMaterialStore.verifyRsaKeyPairMatch(reloaded.privateKey, reloaded.certificate.publicKey as RSAPublicKey)
        )
        assertFalse("应重新生成全新公钥行而非沿用失配旧证书", reloaded.adbPubKeyLine == first.adbPubKeyLine)
    }
}
