package com.flymeauto.carhelper.install

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import com.flymeauto.shared.StrictXml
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
    val inputMethodServices: List<String> = emptyList(),
    val sha256: String = ""
) {
    fun matchesInstalled(pkg: String, version: Long, digest: String, requests: Set<String>,
                         services: Map<String, String?>, sdk: Int): Boolean {
        val expected = requestedPermissions.filter { it.maxSdkVersion == 0 || sdk <= it.maxSdkVersion }.map { it.name }.toSet()
        return sdk > 0 && pkg == packageName && version == versionCode && sha256.length == 64 && sha256 == digest &&
            requests == expected &&
            accessibilityServices.toSet() == services.filterValues { it == BinaryManifestParser.PERM_BIND_ACCESSIBILITY_SERVICE }.keys &&
            notificationListenerServices.toSet() == services.filterValues { it == BinaryManifestParser.PERM_BIND_NOTIFICATION_LISTENER_SERVICE }.keys &&
            vpnServices.toSet() == services.filterValues { it == BinaryManifestParser.PERM_BIND_VPN_SERVICE }.keys &&
            inputMethodServices.toSet() == services.filterValues { it == BinaryManifestParser.PERM_BIND_INPUT_METHOD }.keys
    }
}

/**
 * 纯 Kotlin 二进制 AndroidManifest.xml (AXML) 解析器：
 * - 仅提取 <uses-permission>/<uses-permission-sdk-23> 作为应用请求的权限，
 *   绝不把 <receiver>/<service android:permission="..."> 组件访问保护误当成应用权限；
 * - 精确识别无障碍服务、通知监听服务以及需手动启用的高危组件（设备管理员/VPN/输入法）；
 * - 纯 JVM 可测，不依赖 Android Framework。
 */
object BinaryManifestParser {


    const val PERM_BIND_ACCESSIBILITY_SERVICE = "android.permission.BIND_ACCESSIBILITY_SERVICE"
    const val PERM_BIND_NOTIFICATION_LISTENER_SERVICE = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
    const val PERM_BIND_DEVICE_ADMIN = "android.permission.BIND_DEVICE_ADMIN"
    const val PERM_BIND_VPN_SERVICE = "android.permission.BIND_VPN_SERVICE"
    const val PERM_BIND_INPUT_METHOD = "android.permission.BIND_INPUT_METHOD"

    fun parseApkFile(apkFile: File): ApkManifestInfo? {
        if (!apkFile.isFile || apkFile.length() <= 0L) return null
        return try {
            ZipFile(apkFile).use { zip ->
                if (zip.size() > 65535) return null
                val entry = zip.entries().asSequence().singleOrNull { it.name == "AndroidManifest.xml" } ?: return null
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
                if (!StrictXml.findManifest(zis)) return null
                val bytes = readBoundedBytes(zis, MAX_MANIFEST_BYTES) ?: return null
                parseAxmlBytes(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseAxmlBytes(data: ByteArray): ApkManifestInfo? {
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

        try {
            StrictXml.parse(data) { tagName, strAttrs, intAttrs ->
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

                    "uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m" -> {
                        val permName = strAttrs["name"]?.trim().orEmpty()
                        if (permName.isNotEmpty()) {
                            val maxSdk = intAttrs["maxSdkVersion"] ?: 0
                            val existing = requestedPerms[permName]
                            if (existing == null || maxSdk == 0 || (existing != 0 && maxSdk > existing)) {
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
        } catch (_: Exception) {
            return null
        }
        if (packageName.length !in 3..160 || requestedPerms.size > 4096 ||
            rawAccessibility.size + rawNotificationListeners.size + rawDeviceAdmins.size +
            rawVpnServices.size + rawInputMethods.size > 1024) return null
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
