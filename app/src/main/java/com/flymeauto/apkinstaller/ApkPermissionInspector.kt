package com.flymeauto.apkinstaller

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class RequestedApkPermission(
    val name: String,
    val maxSdkVersion: Int = 0
)

data class ManualRequiredComponent(
    val componentName: String,
    val type: String, // DEVICE_ADMIN / VPN_SERVICE / INPUT_METHOD
    val label: String
)

data class ApkPermissionProfile(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdkVersion: Int = 0,
    val targetSdkVersion: Int = 0,
    val allRequestedPermissions: List<RequestedApkPermission> = emptyList(),
    val runtimePermissions: List<RequestedApkPermission> = emptyList(),
    val appOpsPermissions: List<RequestedApkPermission> = emptyList(),
    val specialAdbPermissions: List<String> = emptyList(),
    val requestsBatteryWhitelist: Boolean = false,
    val accessibilityServices: List<String> = emptyList(),
    val notificationListenerServices: List<String> = emptyList(),
    val manualRequiredComponents: List<ManualRequiredComponent> = emptyList()
) {
    fun hasAdvancedDeclarations(): Boolean =
        appOpsPermissions.isNotEmpty() ||
            specialAdbPermissions.isNotEmpty() ||
            requestsBatteryWhitelist ||
            accessibilityServices.isNotEmpty() ||
            notificationListenerServices.isNotEmpty()

    /**
     * 生成手机端首页「安装时赋予应用全部权限」开启时的精简中文摘要。
     */
    fun formatGrantAllSummary(): String {
        val labels = linkedSetOf<String>()
        for (p in appOpsPermissions) {
            APPOPS_DISPLAY_LABELS[p.name]?.let { labels.add(it) }
        }
        for (p in specialAdbPermissions) {
            SPECIAL_DISPLAY_LABELS[p]?.let { labels.add(it) }
        }
        if (requestsBatteryWhitelist) {
            labels.add("电池优化白名单")
        }
        if (accessibilityServices.isNotEmpty()) {
            labels.add("无障碍服务")
        }
        if (notificationListenerServices.isNotEmpty()) {
            labels.add("通知监听服务")
        }

        val manualSuffix = if (manualRequiredComponents.isNotEmpty()) {
            val manualTypes = manualRequiredComponents.map { it.label }.distinct().joinToString("/")
            "（${manualTypes}需手动开启）"
        } else {
            ""
        }

        return if (labels.isEmpty()) {
            "该应用无额外高级权限声明$manualSuffix"
        } else {
            "将自动授予：${labels.joinToString("、")}$manualSuffix"
        }
    }

    companion object {
        private val APPOPS_DISPLAY_LABELS = mapOf(
            "android.permission.SYSTEM_ALERT_WINDOW" to "悬浮窗",
            "android.permission.MANAGE_EXTERNAL_STORAGE" to "所有文件访问",
            "android.permission.WRITE_SETTINGS" to "修改系统设置",
            "android.permission.PACKAGE_USAGE_STATS" to "应用使用情况",
            "android.permission.REQUEST_INSTALL_PACKAGES" to "安装未知应用",
            "android.permission.POST_NOTIFICATIONS" to "通知权限",
            "android.permission.SCHEDULE_EXACT_ALARM" to "精确闹钟"
        )

        private val SPECIAL_DISPLAY_LABELS = mapOf(
            "android.permission.READ_LOGS" to "日志读取",
            "android.permission.WRITE_SECURE_SETTINGS" to "安全设置写入",
            "android.permission.DUMP" to "系统状态转储"
        )
    }
}

/**
 * 通用 APK AndroidManifest.xml 权限与特殊组件解析器：
 * - 仅从 ZIP 中流式读取 AndroidManifest.xml，无需复制大包即可秒级解析；
 * - 严格区分 <uses-permission> 与组件保护 <receiver>/<service android:permission="...">，
 *   绝不把组件的 DUMP 保护误当成应用请求的特殊权限；
 * - 自动分类基础运行时权限、高级 appops、受控特殊 ADB 权限、电池优化白名单、无障碍/通知监听服务及高危手动组件。
 */
object ApkPermissionInspector {

    private const val CHUNK_AXML_FILE = 0x0003
    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_FIRST = 0x10
    private const val TYPE_INT_LAST = 0x1f
    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024

    const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    const val PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS =
        "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
    const val PERM_BIND_ACCESSIBILITY_SERVICE = "android.permission.BIND_ACCESSIBILITY_SERVICE"
    const val PERM_BIND_NOTIFICATION_LISTENER_SERVICE = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
    const val PERM_BIND_DEVICE_ADMIN = "android.permission.BIND_DEVICE_ADMIN"
    const val PERM_BIND_VPN_SERVICE = "android.permission.BIND_VPN_SERVICE"
    const val PERM_BIND_INPUT_METHOD = "android.permission.BIND_INPUT_METHOD"

    val APPOPS_PERMISSION_NAMES: Set<String> = linkedSetOf(
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.WRITE_SETTINGS",
        "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        PERM_POST_NOTIFICATIONS,
        "android.permission.SCHEDULE_EXACT_ALARM"
    )

    val SPECIAL_ADB_WHITELIST: List<String> = listOf(
        "android.permission.READ_LOGS",
        "android.permission.WRITE_SECURE_SETTINGS",
        "android.permission.DUMP"
    )

    val RUNTIME_DANGEROUS_PERMISSIONS: Set<String> = setOf(
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.ACCESS_MEDIA_LOCATION",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.BLUETOOTH_ADVERTISE",
        "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.READ_PHONE_STATE",
        "android.permission.READ_PHONE_NUMBERS",
        "android.permission.CALL_PHONE",
        "android.permission.ANSWER_PHONE_CALLS",
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG",
        "android.permission.ADD_VOICEMAIL",
        "android.permission.USE_SIP",
        "android.permission.PROCESS_OUTGOING_CALLS",
        "android.permission.READ_CONTACTS",
        "android.permission.WRITE_CONTACTS",
        "android.permission.GET_ACCOUNTS",
        "android.permission.READ_CALENDAR",
        "android.permission.WRITE_CALENDAR",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.READ_SMS",
        "android.permission.RECEIVE_WAP_PUSH",
        "android.permission.RECEIVE_MMS",
        "android.permission.BODY_SENSORS",
        "android.permission.BODY_SENSORS_BACKGROUND",
        "android.permission.ACTIVITY_RECOGNITION",
        "android.permission.UWB_RANGING",
        PERM_POST_NOTIFICATIONS
    )

    fun inspectApkUri(context: Context, uri: Uri): ApkPermissionProfile? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                inspectApkStream(inp)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun inspectApkFile(file: File): ApkPermissionProfile? {
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: return null
                val bytes = zip.getInputStream(entry).use { readBoundedBytes(it, MAX_MANIFEST_BYTES) }
                    ?: return null
                inspectAxmlBytes(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun inspectApkStream(inputStream: InputStream): ApkPermissionProfile? {
        return try {
            ZipInputStream(inputStream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == "AndroidManifest.xml") {
                        val bytes = readBoundedBytes(zis, MAX_MANIFEST_BYTES) ?: return null
                        return inspectAxmlBytes(bytes)
                    }
                    zis.closeEntry()
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun inspectAxmlBytes(data: ByteArray): ApkPermissionProfile? {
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

        val allRequested = requestedPerms.map { (name, maxSdk) -> RequestedApkPermission(name, maxSdk) }
        val runtimeList = allRequested.filter { it.name in RUNTIME_DANGEROUS_PERMISSIONS && it.name != PERM_POST_NOTIFICATIONS }
        val appOpsList = allRequested.filter { it.name in APPOPS_PERMISSION_NAMES }
        val specialList = SPECIAL_ADB_WHITELIST.filter { it in requestedPerms }
        val battery = PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in requestedPerms

        val manualList = mutableListOf<ManualRequiredComponent>()
        rawDeviceAdmins.forEach {
            manualList.add(ManualRequiredComponent(normalizeComponentName(packageName, it), "DEVICE_ADMIN", "设备管理员"))
        }
        rawVpnServices.forEach {
            manualList.add(ManualRequiredComponent(normalizeComponentName(packageName, it), "VPN_SERVICE", "VPN"))
        }
        rawInputMethods.forEach {
            manualList.add(ManualRequiredComponent(normalizeComponentName(packageName, it), "INPUT_METHOD", "输入法"))
        }

        return ApkPermissionProfile(
            packageName = packageName,
            versionName = versionName.ifBlank { "unknown" },
            versionCode = (versionCodeMajor shl 32) or versionCodeLow,
            minSdkVersion = minSdkVersion,
            targetSdkVersion = targetSdkVersion,
            allRequestedPermissions = allRequested,
            runtimePermissions = runtimeList,
            appOpsPermissions = appOpsList,
            specialAdbPermissions = specialList,
            requestsBatteryWhitelist = battery,
            accessibilityServices = rawAccessibility.map { normalizeComponentName(packageName, it) },
            notificationListenerServices = rawNotificationListeners.map { normalizeComponentName(packageName, it) },
            manualRequiredComponents = manualList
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
}
