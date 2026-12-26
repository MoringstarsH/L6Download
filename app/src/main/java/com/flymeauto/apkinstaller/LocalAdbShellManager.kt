package com.flymeauto.apkinstaller

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * 内置本机无线调试（Android 11+ Wireless Debugging）客户端，
 * 无需额外安装 Shizuku App，直接以 uid=2000 (shell) 权限执行本机 ip -6 neigh show。
 * 私钥与证书统一存放在 noBackupFilesDir（排除备份与换机迁移），并自动兼容旧版迁移。
 */
class LocalAdbShellManager private constructor(
    private val appContext: Context
) : AbsAdbConnectionManager() {

    private var cachedPrivateKey: PrivateKey? = null
    private var cachedCert: Certificate? = null

    init {
        api = Build.VERSION.SDK_INT
        ensureIdentityLoaded()
    }

    override fun getPrivateKey(): PrivateKey {
        ensureIdentityLoaded()
        return cachedPrivateKey!!
    }

    override fun getCertificate(): Certificate {
        ensureIdentityLoaded()
        return cachedCert!!
    }

    override fun getDeviceName(): String = "L6Download"

    private fun ensureIdentityLoaded() {
        if (cachedPrivateKey != null && cachedCert != null) return
        val (keyFile, certFile) = AdbIdentityStore.resolveLocalWadbIdentityFiles(appContext)

        if (keyFile.exists() && certFile.exists()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                cachedPrivateKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                cachedCert = cf.generateCertificate(certFile.inputStream())
                return
            } catch (_: Exception) {
                keyFile.delete()
                certFile.delete()
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 10L * 365L * 86_400_000L)
        val subject = X500Name("CN=L6Download")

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

        keyFile.parentFile?.mkdirs()
        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(cert.encoded)
        AdbIdentityStore.restrictPermissions(keyFile)
        cachedPrivateKey = kp.private
        cachedCert = cert
    }

    /**
     * 使用 Android 11+ 无线调试配对端口和 6 位配对码完成一次性配对。
     */
    fun pairLocal(pairPort: Int, pairingCode: String): Boolean {
        return pair("127.0.0.1", pairPort, pairingCode.trim())
    }

    /**
     * 通过本机无线调试执行只读 shell 命令（如 ip -6 neigh show）。
     */
    fun runLocalShell(
        command: String,
        explicitConnPort: Int?,
        log: (String) -> Unit
    ): String? {
        var connected = isConnected
        if (!connected && explicitConnPort != null && explicitConnPort in 1..65535) {
            try {
                log("[本机调试] 尝试连接 127.0.0.1:$explicitConnPort ...")
                connected = connect("127.0.0.1", explicitConnPort)
            } catch (e: Exception) {
                log("[本机调试] 连接 $explicitConnPort 失败: ${e.message}")
            }
        }

        if (!connected) {
            try {
                log("[本机调试] 正在通过 mDNS 自动发现本机无线调试端口 ...")
                connected = connectTls(appContext, 3500L)
            } catch (e: Exception) {
                log("[本机调试] TLS 自动发现未连上: ${e.message}")
            }
        }

        if (!connected) {
            try {
                connected = autoConnect(appContext, 3000L)
            } catch (_: Exception) {
            }
        }

        if (!connected) {
            try {
                connected = connect("127.0.0.1", 5555)
            } catch (_: Exception) {
            }
        }

        if (!connected) {
            return null
        }

        return try {
            openStream("shell:$command").use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                stream.openInputStream().use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.toString("UTF-8")
            }
        } catch (e: Exception) {
            log("[本机调试] 执行 shell 命令失败: ${e.message}")
            try {
                disconnect()
            } catch (_: Exception) {
            }
            null
        }
    }

    companion object {
        @Volatile
        private var instance: LocalAdbShellManager? = null

        fun getInstance(context: Context): LocalAdbShellManager {
            return instance ?: synchronized(this) {
                instance ?: LocalAdbShellManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
