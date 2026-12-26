package com.flymeauto.apkinstaller

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import com.flymeauto.shared.StrictXml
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
    val manualRequiredComponents: List<ManualRequiredComponent> = emptyList(),
    val declaredServices: Map<String, String> = emptyMap()
) {
    fun hasAdvancedDeclarations(): Boolean =
        appOpsPermissions.isNotEmpty() ||
            specialAdbPermissions.isNotEmpty() ||
            requestsBatteryWhitelist ||
            accessibilityServices.isNotEmpty() ||
            notificationListenerServices.isNotEmpty()

    /**
     * S06: 生成手机端首页「安装时赋予应用全部权限」开启时的精简中文摘要，
     * 明确区分车机自动授予项、高版本自动跳过项与高危手动开启项。
     */
    fun formatGrantAllSummary(targetCarApiLevel: Int = 30): String {
        val labels = linkedSetOf<String>()
        var hasHigherApiPerms = false
        for (p in appOpsPermissions) {
            val minApi = APPOPS_MIN_API[p.name] ?: 23
            if (targetCarApiLevel > 0 && targetCarApiLevel < minApi) {
                hasHigherApiPerms = true
                continue
            }
            APPOPS_DISPLAY_LABELS[p.name]?.let { labels.add(it) }
        }
        for (p in runtimePermissions) {
            if (targetCarApiLevel > 0 && p.name in HIGH_API_RUNTIME_PERMS) {
                hasHigherApiPerms = true
            }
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

        val notes = mutableListOf<String>()
        if (hasHigherApiPerms) {
            notes.add("车机 API $targetCarApiLevel 不支持的高版本权限将自动跳过")
        }
        if (manualRequiredComponents.isNotEmpty()) {
            val manualTypes = manualRequiredComponents.map { it.label }.distinct().joinToString("/")
            notes.add("${manualTypes}需手动开启")
        }
        val suffix = if (notes.isNotEmpty()) "（${notes.joinToString("；")}）" else ""

        return if (labels.isEmpty()) {
            "该应用无额外高级权限声明$suffix"
        } else {
            "将自动授予：${labels.joinToString("、")}$suffix"
        }
    }

    companion object {
        private val APPOPS_MIN_API = mapOf(
            "android.permission.SYSTEM_ALERT_WINDOW" to 23,
            "android.permission.MANAGE_EXTERNAL_STORAGE" to 30,
            "android.permission.WRITE_SETTINGS" to 23,
            "android.permission.PACKAGE_USAGE_STATS" to 23,
            "android.permission.REQUEST_INSTALL_PACKAGES" to 26,
            "android.permission.POST_NOTIFICATIONS" to 23,
            "android.permission.SCHEDULE_EXACT_ALARM" to 31
        )

        private val HIGH_API_RUNTIME_PERMS = setOf(
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.UWB_RANGING",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.NEARBY_WIFI_DEVICES",
            "android.permission.BODY_SENSORS_BACKGROUND",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        )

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
                if (zip.size() > 65535) return null
                val entry = zip.entries().asSequence().singleOrNull { it.name == "AndroidManifest.xml" } ?: return null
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
                if (!StrictXml.findManifest(zis)) return null
                val bytes = readBoundedBytes(zis, MAX_MANIFEST_BYTES) ?: return null
                inspectAxmlBytes(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun inspectAxmlBytes(data: ByteArray): ApkPermissionProfile? {
        var packageName = ""
        var versionName = ""
        var versionCodeLow = 0L
        var versionCodeMajor = 0L
        var minSdkVersion = 0
        var targetSdkVersion = 0

        val requestedPerms = linkedMapOf<String, Int>()
        var applicationPermission = ""
        val services = linkedMapOf<String, String>()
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

                    "application" -> applicationPermission = strAttrs["permission"]?.trim().orEmpty()

                    "service" -> {
                        val svcName = strAttrs["name"]?.trim().orEmpty()
                        val svcPerm = strAttrs["permission"]?.trim() ?: applicationPermission
                        require(svcName.isNotEmpty() && services.size < 1024 && services.put(svcName, svcPerm) == null)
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
            declaredServices = services.mapKeys { normalizeComponentName(packageName, it.key) },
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
