package com.flymeauto.carhelper.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class AndroidAdbPubKeyEncoderTest {

    @Test
    fun encodesRsa2048InExactAosp524ByteFormat() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val pub = kpg.generateKeyPair().public as RSAPublicKey

        val raw = AndroidAdbPubKeyEncoder.encodeStruct(pub)
        assertEquals(524, raw.size)

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val words = buf.int
        val n0inv = buf.int.toLong() and 0xFFFFFFFFL
        val modBytesLe = ByteArray(256).also { buf.get(it) }
        val rrBytesLe = ByteArray(256).also { buf.get(it) }
        val exp = buf.int

        assertEquals(64, words)
        assertEquals(pub.publicExponent.toInt(), exp)

        // Verify n0inv satisfies (modulus * n0inv) ≡ -1 (mod 2^32)
        val r32 = BigInteger.ONE.shiftLeft(32)
        val check = pub.modulus.multiply(BigInteger.valueOf(n0inv)).mod(r32)
        assertEquals(r32.subtract(BigInteger.ONE), check)

        // Verify little-endian modulus round-trips to pub.modulus
        val modBe = ByteArray(257)
        for (i in 0 until 256) {
            modBe[256 - i] = modBytesLe[i]
        }
        assertEquals(pub.modulus, BigInteger(1, modBe))

        // Verify rr = (2^2048)^2 mod N
        val rrBe = ByteArray(257)
        for (i in 0 until 256) {
            rrBe[256 - i] = rrBytesLe[i]
        }
        val expectedRr = BigInteger.ONE.shiftLeft(4096).mod(pub.modulus)
        assertEquals(expectedRr, BigInteger(1, rrBe))

        val line = AndroidAdbPubKeyEncoder.encodeLine(pub, "l6helper@adb")
        assertTrue(line.endsWith(" l6helper@adb"))
        val b64 = line.substringBefore(" ")
        // 524 bytes -> ceil(524/3)*4 = 700 base64 chars
        assertEquals(700, b64.length)
    }
}
