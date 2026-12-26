package com.flymeauto.carhelper.install

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class RequestedPermission(
    val name: String,
    val maxSdkVersion: Int = 0
)

data class ApkManifestInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdkVersion: Int = 0,
    val targetSdkVersion: Int = 0,
    val requestedPermissions: List<RequestedPermission> = emptyList(),
    val accessibilityServices: List<String> = emptyList(),
    val notificationListenerServices: List<String> = emptyList(),
    val deviceAdminComponents: List<String> = emptyList(),
    val vpnServices: List<String> = emptyList(),
    val inputMethodServices: List<String> = emptyList()
)

/**
 * 纯 Kotlin 二进制 AndroidManifest.xml (AXML) 解析器：
 * - 仅提取 <uses-permission>/<uses-permission-sdk-23> 作为应用请求的权限，
 *   绝不把 <receiver>/<service android:permission="..."> 组件访问保护误当成应用权限；
 * - 精确识别无障碍服务、通知监听服务以及需手动启用的高危组件（设备管理员/VPN/输入法）；
 * - 纯 JVM 可测，不依赖 Android Framework。
 */
object BinaryManifestParser {

    private const val CHUNK_AXML_FILE = 0x0003
    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_FIRST = 0x10
    private const val TYPE_INT_LAST = 0x1f

    const val PERM_BIND_ACCESSIBILITY_SERVICE = "android.permission.BIND_ACCESSIBILITY_SERVICE"
    const val PERM_BIND_NOTIFICATION_LISTENER_SERVICE = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
    const val PERM_BIND_DEVICE_ADMIN = "android.permission.BIND_DEVICE_ADMIN"
    const val PERM_BIND_VPN_SERVICE = "android.permission.BIND_VPN_SERVICE"
    const val PERM_BIND_INPUT_METHOD = "android.permission.BIND_INPUT_METHOD"

    fun parseApkFile(apkFile: File): ApkManifestInfo? {
        if (!apkFile.isFile || apkFile.length() <= 0L) return null
        return try {
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: return null
                val bytes = zip.getInputStream(entry).use { readBoundedBytes(it, MAX_MANIFEST_BYTES) }
                    ?: return null
                parseAxmlBytes(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseApkStream(inputStream: InputStream): ApkManifestInfo? {
        return try {
            ZipInputStream(inputStream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == "AndroidManifest.xml") {
                        val bytes = readBoundedBytes(zis, MAX_MANIFEST_BYTES) ?: return null
                        return parseAxmlBytes(bytes)
                    }
                    zis.closeEntry()
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseAxmlBytes(data: ByteArray): ApkManifestInfo? {
        if (data.size < 8) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.getShort(0).toInt() and 0xFFFF
        val fileHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        if (fileType != CHUNK_AXML_FILE || fileHeaderSize < 8) return null

        var pos = fileHeaderSize
        val end = data.size
        var strings: List<String> = emptyList()

        var packageName = ""
        var versionName = ""
        var versionCodeLow = 0L
        var versionCodeMajor = 0L
        var minSdkVersion = 0
        var targetSdkVersion = 0

        val requestedPerms = linkedMapOf<String, Int>()
        val rawAccessibility = linkedSetOf<String>()
        val rawNotificationListeners = linkedSetOf<String>()
        val rawDeviceAdmins = linkedSetOf<String>()
        val rawVpnServices = linkedSetOf<String>()
        val rawInputMethods = linkedSetOf<String>()

        while (pos + 8 <= end) {
            val chunkType = buf.getShort(pos).toInt() and 0xFFFF
            val headerSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > end) break

            when (chunkType) {
                CHUNK_STRING_POOL -> {
                    strings = parseStringPool(data, buf, pos, headerSize, chunkSize)
                }

                CHUNK_START_ELEMENT -> {
                    if (pos + 36 <= pos + chunkSize) {
                        val nameIdx = buf.getInt(pos + 20)
                        val attrStart = buf.getShort(pos + 24).toInt() and 0xFFFF
                        val attrSize = buf.getShort(pos + 26).toInt() and 0xFFFF
                        val attrCount = buf.getShort(pos + 28).toInt() and 0xFFFF
                        val tagName = strings.getOrNull(nameIdx).orEmpty()

                        val strAttrs = mutableMapOf<String, String>()
                        val intAttrs = mutableMapOf<String, Int>()
                        val attrBase = pos + 16 + attrStart
                        if (attrSize >= 20) {
                            for (i in 0 until attrCount) {
                                val aOff = attrBase + i * attrSize
                                if (aOff + 20 > pos + chunkSize) break
                                val aNameIdx = buf.getInt(aOff + 4)
                                val aRawValIdx = buf.getInt(aOff + 8)
                                val aType = data[aOff + 15].toInt() and 0xFF
                                val aData = buf.getInt(aOff + 16)
                                val attrName = strings.getOrNull(aNameIdx) ?: continue

                                val strVal = when {
                                    aRawValIdx != -1 && aRawValIdx in strings.indices -> strings[aRawValIdx]
                                    aType == TYPE_STRING && aData in strings.indices -> strings[aData]
                                    else -> null
                                }
                                if (strVal != null) {
                                    strAttrs[attrName] = strVal
                                }
                                if (aType in TYPE_INT_FIRST..TYPE_INT_LAST) {
                                    intAttrs[attrName] = aData
                                }
                            }
                        }

                        when (tagName) {
                            "manifest" -> {
                                packageName = strAttrs["package"]?.trim().orEmpty()
                                versionName = strAttrs["versionName"]?.trim().orEmpty()
                                intAttrs["versionCode"]?.let { versionCodeLow = it.toLong() and 0xFFFFFFFFL }
                                intAttrs["versionCodeMajor"]?.let { versionCodeMajor = it.toLong() and 0xFFFFFFFFL }
                            }

                            "uses-sdk" -> {
                                intAttrs["minSdkVersion"]?.let { minSdkVersion = it }
                                intAttrs["targetSdkVersion"]?.let { targetSdkVersion = it }
                            }

                            "uses-permission", "uses-permission-sdk-23" -> {
                                val permName = strAttrs["name"]?.trim().orEmpty()
                                if (permName.isNotEmpty()) {
                                    val maxSdk = intAttrs["maxSdkVersion"] ?: 0
                                    val existing = requestedPerms[permName]
                                    if (existing == null || existing == 0 || (maxSdk > 0 && maxSdk > existing)) {
                                        requestedPerms[permName] = if (existing == 0) 0 else maxSdk
                                    }
                                }
                            }

                            "service" -> {
                                val svcName = strAttrs["name"]?.trim().orEmpty()
                                val svcPerm = strAttrs["permission"]?.trim().orEmpty()
                                if (svcName.isNotEmpty() && svcPerm.isNotEmpty()) {
                                    when (svcPerm) {
                                        PERM_BIND_ACCESSIBILITY_SERVICE -> rawAccessibility.add(svcName)
                                        PERM_BIND_NOTIFICATION_LISTENER_SERVICE -> rawNotificationListeners.add(svcName)
                                        PERM_BIND_DEVICE_ADMIN -> rawDeviceAdmins.add(svcName)
                                        PERM_BIND_VPN_SERVICE -> rawVpnServices.add(svcName)
                                        PERM_BIND_INPUT_METHOD -> rawInputMethods.add(svcName)
                                    }
                                }
                            }

                            "receiver" -> {
                                val rcvName = strAttrs["name"]?.trim().orEmpty()
                                val rcvPerm = strAttrs["permission"]?.trim().orEmpty()
                                if (rcvName.isNotEmpty() && rcvPerm == PERM_BIND_DEVICE_ADMIN) {
                                    rawDeviceAdmins.add(rcvName)
                                }
                            }
                        }
                    }
                }
            }

            pos += chunkSize
        }

        if (packageName.isBlank()) return null

        val fullVersionCode = (versionCodeMajor shl 32) or versionCodeLow
        return ApkManifestInfo(
            packageName = packageName,
            versionName = versionName.ifBlank { "unknown" },
            versionCode = fullVersionCode,
            minSdkVersion = minSdkVersion,
            targetSdkVersion = targetSdkVersion,
            requestedPermissions = requestedPerms.map { (name, maxSdk) ->
                RequestedPermission(name = name, maxSdkVersion = maxSdk)
            },
            accessibilityServices = rawAccessibility.map { normalizeComponentName(packageName, it) },
            notificationListenerServices = rawNotificationListeners.map { normalizeComponentName(packageName, it) },
            deviceAdminComponents = rawDeviceAdmins.map { normalizeComponentName(packageName, it) },
            vpnServices = rawVpnServices.map { normalizeComponentName(packageName, it) },
            inputMethodServices = rawInputMethods.map { normalizeComponentName(packageName, it) }
        )
    }

    fun normalizeComponentName(packageName: String, rawClassName: String): String {
        val clean = rawClassName.trim()
        val fullClass = when {
            clean.startsWith(".") -> "$packageName$clean"
            !clean.contains(".") -> "$packageName.$clean"
            else -> clean
        }
        return "$packageName/$fullClass"
    }

    private fun parseStringPool(
        data: ByteArray,
        buf: ByteBuffer,
        chunkPos: Int,
        headerSize: Int,
        chunkSize: Int
    ): List<String> {
        if (chunkPos + 28 > chunkPos + chunkSize) return emptyList()
        val stringCount = buf.getInt(chunkPos + 8)
        val flags = buf.getInt(chunkPos + 16)
        val stringsStart = buf.getInt(chunkPos + 20)
        if (stringCount <= 0 || stringCount > 200_000) return emptyList()

        val isUtf8 = (flags and (1 shl 8)) != 0
        val offsetsStart = chunkPos + headerSize
        val poolStart = chunkPos + stringsStart
        val chunkEnd = chunkPos + chunkSize
        val result = ArrayList<String>(stringCount)

        for (i in 0 until stringCount) {
            val offPos = offsetsStart + i * 4
            if (offPos + 4 > chunkEnd) break
            val relOff = buf.getInt(offPos)
            var sOff = poolStart + relOff
            if (sOff < poolStart || sOff >= chunkEnd) {
                result.add("")
                continue
            }
            val str = if (isUtf8) {
                // Skip UTF-16 char count (1 or 2 bytes)
                val c1 = data[sOff].toInt() and 0xFF
                sOff += if ((c1 and 0x80) != 0) 2 else 1
                if (sOff >= chunkEnd) {
                    ""
                } else {
                    var byteLen = data[sOff].toInt() and 0xFF
                    sOff += 1
                    if ((byteLen and 0x80) != 0 && sOff < chunkEnd) {
                        byteLen = ((byteLen and 0x7F) shl 8) or (data[sOff].toInt() and 0xFF)
                        sOff += 1
                    }
                    val safeLen = byteLen.coerceAtMost((chunkEnd - sOff).coerceAtLeast(0))
                    String(data, sOff, safeLen, Charsets.UTF_8)
                }
            } else {
                if (sOff + 2 > chunkEnd) {
                    ""
                } else {
                    var charLen = buf.getShort(sOff).toInt() and 0xFFFF
                    sOff += 2
                    if ((charLen and 0x8000) != 0 && sOff + 2 <= chunkEnd) {
                        charLen = ((charLen and 0x7FFF) shl 16) or (buf.getShort(sOff).toInt() and 0xFFFF)
                        sOff += 2
                    }
                    val byteLen = (charLen * 2).coerceAtMost((chunkEnd - sOff).coerceAtLeast(0))
                    String(data, sOff, byteLen, Charsets.UTF_16LE)
                }
            }
            result.add(str)
        }
        return result
    }

    private fun readBoundedBytes(inp: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
}
