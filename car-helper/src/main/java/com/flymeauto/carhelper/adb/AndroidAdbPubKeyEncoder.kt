package com.flymeauto.carhelper.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.interfaces.RSAPublicKey

/**
 * 将 RSA-2048 公钥编码为 Android AOSP `/data/misc/adb/adb_keys` 标准格式：
 * struct RSAPublicKey (524 bytes, little-endian):
 *   uint32_t modulus_size_words = 64
 *   uint32_t n0inv = -(N^-1 mod 2^32)
 *   uint8_t  modulus[256] (little-endian)
 *   uint8_t  rr[256]      ((2^2048)^2 mod N, little-endian)
 *   uint32_t exponent     (e.g. 65537)
 * 后接 Base64 编码与 " l6helper@adb" 注释。
 */
object AndroidAdbPubKeyEncoder {

    const val MODULUS_BYTES = 256
    const val MODULUS_WORDS = 64
    const val ENCODED_STRUCT_BYTES = 4 + 4 + MODULUS_BYTES + MODULUS_BYTES + 4 // 524

    fun encodeStruct(publicKey: RSAPublicKey): ByteArray {
        val modulus = publicKey.modulus
        require(modulus.bitLength() in 2040..2048) {
            "仅支持 RSA-2048 公钥，当前位数=${modulus.bitLength()}"
        }
        val exponent = publicKey.publicExponent.toInt()
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(modulus.modInverse(r32)).toInt()
        val r = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8)
        val rr = r.multiply(r).mod(modulus)

        val buf = ByteBuffer.allocate(ENCODED_STRUCT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MODULUS_WORDS)
        buf.putInt(n0inv)
        buf.put(toLittleEndianFixed(modulus, MODULUS_BYTES))
        buf.put(toLittleEndianFixed(rr, MODULUS_BYTES))
        buf.putInt(exponent)
        return buf.array()
    }

    fun encodeLine(publicKey: RSAPublicKey, comment: String = AdbKeysUpdater.KEY_COMMENT): String {
        val raw = encodeStruct(publicKey)
        val b64 = encodeBase64(raw)
        return "$b64 $comment"
    }

    private fun toLittleEndianFixed(value: BigInteger, size: Int): ByteArray {
        val bigEndian = value.toByteArray()
        val out = ByteArray(size)
        var dst = 0
        for (src in bigEndian.size - 1 downTo 0) {
            if (dst >= size) break
            out[dst++] = bigEndian[src]
        }
        return out
    }

    internal fun encodeBase64(data: ByteArray): String {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0

            sb.append(table[b0 ushr 2])
            sb.append(table[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            sb.append(if (has1) table[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (has2) table[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }
}
