package com.flymeauto.carhelper.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PairingAuthManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun pairsWithOneTimeCode_issues256BitBearerToken_andPersistsAcrossReload() {
        var now = 1_000_000L
        val store = File(tmp.root, "paired_tokens.json")
        val mgr = PairingAuthManager(store, codeTtlMs = 300_000L, clockMs = { now })

        val codeState = mgr.getPairingCodeState()
        assertEquals(6, codeState.code.length)
        assertTrue(codeState.code.all { it.isDigit() })

        val pairRes = mgr.attemptPair(codeState.code, "Phone-1", "10.78.95.2")
        assertTrue(pairRes is PairAttemptResult.Success)
        val record = (pairRes as PairAttemptResult.Success).record
        assertEquals(64, record.token.length)

        // One-time code rotated after successful pairing
        assertNotEquals(codeState.code, mgr.getPairingCodeState().code)

        // Bearer auth succeeds for issued token and rejects others
        assertNotNull(mgr.verifyAuthorizationHeader("Bearer ${record.token}"))
        assertNull(mgr.verifyAuthorizationHeader("Bearer ${"0".repeat(64)}"))
        assertNull(mgr.verifyAuthorizationHeader(null))

        // Reload from disk preserves token
        val reloaded = PairingAuthManager(store, clockMs = { now })
        assertEquals(1, reloaded.pairedCount())
        assertNotNull(reloaded.verifyAuthorizationHeader("Bearer ${record.token}"))

        // Revoke all invalidates token
        assertEquals(1, reloaded.revokeAll())
        assertEquals(0, reloaded.pairedCount())
        assertNull(reloaded.verifyAuthorizationHeader("Bearer ${record.token}"))
    }

    @Test
    fun enforcesRateLimitAndExpiry() {
        var now = 1_000_000L
        val store = File(tmp.root, "paired.json")
        val mgr = PairingAuthManager(
            storageFile = store,
            codeTtlMs = 60_000L,
            maxFailuresPerWindow = 3,
            failureWindowMs = 60_000L,
            clockMs = { now }
        )

        val initialCode = mgr.getPairingCodeState().code
        // Expire the code
        now += 61_000L
        val expiredRes = mgr.attemptPair(initialCode, "Phone", "10.0.0.2")
        assertTrue(expiredRes is PairAttemptResult.InvalidCode)

        // Trigger brute-force rate limit (2 more wrong attempts -> total 3)
        assertTrue(mgr.attemptPair("000000", "Phone", "10.0.0.2") is PairAttemptResult.InvalidCode)
        assertTrue(mgr.attemptPair("000001", "Phone", "10.0.0.2") is PairAttemptResult.InvalidCode)
        // 4th attempt within window must be rate limited
        val limited = mgr.attemptPair(mgr.getPairingCodeState().code, "Phone", "10.0.0.2")
        assertTrue(limited is PairAttemptResult.RateLimited)
    }
}
