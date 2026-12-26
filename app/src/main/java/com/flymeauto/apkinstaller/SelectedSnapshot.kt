package com.flymeauto.apkinstaller

import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

data class SelectedSnapshot(val file: File, val sha256: String, val profile: ApkPermissionProfile?) {
    companion object {
        fun capture(dir: File, open: () -> InputStream): SelectedSnapshot {
            val file = File.createTempFile("selected-", ".apk", dir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(open(), digest).use { input ->
                    file.outputStream().use { input.copyTo(it, 65536) }
                }
                check(file.length() > 0 && file.setReadOnly())
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                return SelectedSnapshot(file, sha, ApkPermissionInspector.inspectApkFile(file))
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
    }
}

interface HelperPortSource {
    fun currentHelperPort(): Int
}

class HelperPort(private val read: () -> String) : HelperPortSource {
    override fun currentHelperPort(): Int = read().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
    companion object {
        fun showPair(paired: Boolean, awaiting: Boolean) = !paired && awaiting
    }
}
