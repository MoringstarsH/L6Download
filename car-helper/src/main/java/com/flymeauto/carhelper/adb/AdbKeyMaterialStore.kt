package com.flymeauto.carhelper.adb

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

data class AdbIdentityMaterial(
    val privateKey: PrivateKey,
    val certificate: Certificate,
    val adbPubKeyLine: String,
    val isPersistent: Boolean
)

/**
 * 在 noBackupFilesDir 中持久化存储 RSA-2048 私钥、自签 X.509 证书与 adb_keys 公钥行。
 */
class AdbKeyMaterialStore(
    private val storageDir: File
) {
    constructor(context: Context) : this(context.applicationContext.noBackupFilesDir)

    private val privFile = File(storageDir, "l6helper_adb_key.pk8")
    private val certFile = File(storageDir, "l6helper_adb_cert.der")
    private val pubLineFile = File(storageDir, "l6helper_adb_key.pub")

    @Volatile
    private var cached: AdbIdentityMaterial? = null

    fun hasPersistentKey(): Boolean = privFile.exists() && certFile.exists() && pubLineFile.exists()

    @Synchronized
    fun loadOrGenerate(): AdbIdentityMaterial {
        cached?.let { return it }

        if (privFile.exists() && certFile.exists() && pubLineFile.exists()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = certFile.inputStream().use { cf.generateCertificate(it) }
                val pubLine = pubLineFile.readText(Charsets.UTF_8).trim()
                val certPub = cert.publicKey as? RSAPublicKey
                val expectedLine = certPub?.let {
                    AndroidAdbPubKeyEncoder.encodeLine(it, AdbKeysUpdater.KEY_COMMENT)
                }
                if (expectedLine != null && pubLine == expectedLine && verifyRsaKeyPairMatch(priv, certPub)) {
                    val mat = AdbIdentityMaterial(priv, cert, pubLine, isPersistent = true)
                    cached = mat
                    return mat
                } else {
                    // 私钥、证书公钥或 adb_keys 公钥行不匹配时清除并重新生成同源密钥对
                    privFile.delete()
                    certFile.delete()
                    pubLineFile.delete()
                }
            } catch (_: Exception) {
                privFile.delete()
                certFile.delete()
                pubLineFile.delete()
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val rsaPub = kp.public as RSAPublicKey

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 10L * 365L * 86_400_000L)
        val subject = X500Name("CN=L6Helper ADB Client")
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now),
            notBefore,
            notAfter,
            subject,
            kp.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        val pubLine = AndroidAdbPubKeyEncoder.encodeLine(rsaPub, AdbKeysUpdater.KEY_COMMENT)

        storageDir.mkdirs()
        privFile.writeBytes(kp.private.encoded)
        restrictOwnerOnly(privFile)
        certFile.writeBytes(cert.encoded)
        pubLineFile.writeText(pubLine + "\n", Charsets.UTF_8)

        val mat = AdbIdentityMaterial(kp.private, cert, pubLine, isPersistent = true)
        cached = mat
        return mat
    }

    private fun restrictOwnerOnly(file: File) {
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (_: Exception) {
        }
    }

    companion object {
        internal fun verifyRsaKeyPairMatch(privateKey: PrivateKey, publicKey: RSAPublicKey): Boolean {
            return try {
                val rsaPriv = privateKey as? RSAPrivateKey ?: return false
                if (rsaPriv.modulus != publicKey.modulus) return false
                val challenge = ByteArray(32)
                SecureRandom().nextBytes(challenge)
                val sig = Signature.getInstance("SHA256withRSA")
                sig.initSign(rsaPriv)
                sig.update(challenge)
                val signatureBytes = sig.sign()

                val verifier = Signature.getInstance("SHA256withRSA")
                verifier.initVerify(publicKey)
                verifier.update(challenge)
                verifier.verify(signatureBytes)
            } catch (_: Exception) {
                false
            }
        }
    }
}
