package com.flymeauto.carhelper.install

import org.json.JSONArray
import org.json.JSONObject

enum class PermissionGrantStatus {
    GRANTED,
    SKIPPED_UNSUPPORTED,
    MANUAL_REQUIRED,
    FAILED
}

data class PermissionGrantItem(
    val name: String,
    val category: String,
    val status: PermissionGrantStatus,
    val detail: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("category", category)
        .put("status", status.name)
        .put("detail", detail)
}

data class PermissionGrantReport(
    val packageName: String,
    val items: List<PermissionGrantItem>,
    val needsAppRestartHint: Boolean,
    val summary: String
) {
    val grantedCount: Int get() = items.count { it.status == PermissionGrantStatus.GRANTED }
    val skippedCount: Int get() = items.count { it.status == PermissionGrantStatus.SKIPPED_UNSUPPORTED }
    val manualCount: Int get() = items.count { it.status == PermissionGrantStatus.MANUAL_REQUIRED }
    val failedCount: Int get() = items.count { it.status == PermissionGrantStatus.FAILED }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("packageName", packageName)
            .put("grantedCount", grantedCount)
            .put("skippedCount", skippedCount)
            .put("manualCount", manualCount)
            .put("failedCount", failedCount)
            .put("needsAppRestartHint", needsAppRestartHint)
            .put("summary", summary)
            .put("items", arr)
    }
}

interface PermissionCommandBridge {
    fun getCurrentUser(): String?
    fun dumpPackage(packageName: String): String?
    fun grantRuntimeOrSpecialPermission(packageName: String, permission: String): Pair<Boolean, String>
    fun setAndVerifyAppOp(packageName: String, op: String, mode: String): Pair<Boolean, String>
    fun addAndVerifyBatteryWhitelist(packageName: String): Pair<Boolean, String>
    fun getSecureSetting(key: String): String?
    fun putSecureSetting(key: String, value: String): Boolean
}

/**
 * 通用 5 类应用权限自动授予 + 逐项写后回读校验引擎（不硬编码任何包名）：
 * 1. RUNTIME：核对 APK 声明且当前系统支持的运行时危险权限（-g 未授予的自动 pm grant + 回读）；
 * 2. APPOPS：仅针对 APK 实际声明的高级 appops（悬浮窗/所有文件/修改系统设置/使用情况/未知来源/通知/精确闹钟）；
 * 3. SPECIAL_ADB：严格受控白名单（READ_LOGS / WRITE_SECURE_SETTINGS / DUMP），仅在 <uses-permission> 显式声明时授予；
 * 4. BATTERY_WHITELIST：声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 时加入 deviceidle 白名单并回读；
 * 5. ACCESSIBILITY / NOTIFICATION_LISTENER：安全追加保留原有服务并双回读；高危组件（设备管理员/VPN/输入法）仅标 MANUAL_REQUIRED。
 */
class AppPermissionGrantEngine(
    private val bridge: PermissionCommandBridge,
    private val apiLevel: Int,
    private val permissionExistsOnDevice: (String) -> Boolean,
    private val log: (String) -> Unit = {}
) {

    fun grantAllDeclared(manifest: ApkManifestInfo): PermissionGrantReport {
        val pkg = manifest.packageName
        val items = mutableListOf<PermissionGrantItem>()
        var needsRestartHint = false

        val currentUser = bridge.getCurrentUser()?.trim()
        if (currentUser != null && currentUser != "0") {
            val msg = "当前车机用户为 $currentUser，仅允许操作用户 0"
            items.add(PermissionGrantItem(pkg, CATEGORY_RUNTIME, PermissionGrantStatus.FAILED, msg))
            return PermissionGrantReport(pkg, items, needsAppRestartHint = false, summary = msg)
        }

        val declaredPerms = manifest.requestedPermissions.associateBy { it.name }
        var packageDump = bridge.dumpPackage(pkg).orEmpty()

        // 1. 运行时危险权限（RUNTIME）
        for (req in manifest.requestedPermissions) {
            val perm = req.name
            if (perm !in RUNTIME_DANGEROUS_PERMISSIONS) continue
            // POST_NOTIFICATIONS 按 API < 33 / >= 33 规则在下方统一处理，避免重复记录
            if (perm == PERM_POST_NOTIFICATIONS) continue

            if ((req.maxSdkVersion > 0 && apiLevel > req.maxSdkVersion) || !permissionExistsOnDevice(perm)) {
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_RUNTIME,
                        status = PermissionGrantStatus.SKIPPED_UNSUPPORTED,
                        detail = "当前车机系统 (API $apiLevel) 不支持该权限，已安全跳过"
                    )
                )
                continue
            }

            if (isPermissionGrantedInDump(packageDump, perm)) {
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_RUNTIME,
                        status = PermissionGrantStatus.GRANTED,
                        detail = "安装 -g 已授予并回读确认"
                    )
                )
            } else {
                val (ok, detail) = bridge.grantRuntimeOrSpecialPermission(pkg, perm)
                if (ok) {
                    packageDump = bridge.dumpPackage(pkg) ?: packageDump
                    items.add(
                        PermissionGrantItem(
                            name = perm,
                            category = CATEGORY_RUNTIME,
                            status = PermissionGrantStatus.GRANTED,
                            detail = detail
                        )
                    )
                } else {
                    items.add(
                        PermissionGrantItem(
                            name = perm,
                            category = CATEGORY_RUNTIME,
                            status = PermissionGrantStatus.FAILED,
                            detail = detail
                        )
                    )
                }
            }
        }

        // 2. 高级 appops 权限（APPOPS，仅针对 APK 实际声明）
        for ((perm, rule) in APPOPS_RULES) {
            val req = declaredPerms[perm] ?: continue
            if (req.maxSdkVersion > 0 && apiLevel > req.maxSdkVersion) {
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_APPOPS,
                        status = PermissionGrantStatus.SKIPPED_UNSUPPORTED,
                        detail = "超出权限 maxSdkVersion (${req.maxSdkVersion})，已跳过"
                    )
                )
                continue
            }

            if (perm == PERM_POST_NOTIFICATIONS) {
                if (apiLevel >= 33) {
                    val (ok, detail) = bridge.grantRuntimeOrSpecialPermission(pkg, perm)
                    items.add(
                        PermissionGrantItem(
                            name = perm,
                            category = CATEGORY_APPOPS,
                            status = if (ok) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
                            detail = detail
                        )
                    )
                } else {
                    val (ok, detail) = bridge.setAndVerifyAppOp(pkg, "POST_NOTIFICATION", "allow")
                    items.add(
                        PermissionGrantItem(
                            name = perm,
                            category = CATEGORY_APPOPS,
                            status = if (ok) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
                            detail = detail
                        )
                    )
                }
                continue
            }

            if (apiLevel < rule.minApi) {
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_APPOPS,
                        status = PermissionGrantStatus.SKIPPED_UNSUPPORTED,
                        detail = "需 Android API ${rule.minApi}+，当前 API $apiLevel 已安全跳过"
                    )
                )
                continue
            }

            val (ok, detail) = bridge.setAndVerifyAppOp(pkg, rule.opName, "allow")
            items.add(
                PermissionGrantItem(
                    name = perm,
                    category = CATEGORY_APPOPS,
                    status = if (ok) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
                    detail = detail
                )
            )
        }

        // 3. 需 ADB 的受控特殊 development 权限（SPECIAL_ADB，严格白名单 + 仅 <uses-permission>）
        for (perm in SPECIAL_ADB_WHITELIST) {
            if (perm !in declaredPerms) continue
            if (perm in FORBIDDEN_DESTRUCTIVE_PERMISSIONS) continue

            val (ok, detail) = bridge.grantRuntimeOrSpecialPermission(pkg, perm)
            if (ok) {
                needsRestartHint = true
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_SPECIAL_ADB,
                        status = PermissionGrantStatus.GRANTED,
                        detail = "$detail（需重启目标应用生效）"
                    )
                )
            } else {
                items.add(
                    PermissionGrantItem(
                        name = perm,
                        category = CATEGORY_SPECIAL_ADB,
                        status = PermissionGrantStatus.FAILED,
                        detail = detail
                    )
                )
            }
        }

        // 4. 电池优化白名单（BATTERY_WHITELIST）
        if (PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in declaredPerms) {
            val (ok, detail) = bridge.addAndVerifyBatteryWhitelist(pkg)
            items.add(
                PermissionGrantItem(
                    name = PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    category = CATEGORY_BATTERY_WHITELIST,
                    status = if (ok) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
                    detail = detail
                )
            )
        }

        // 5a. 无障碍服务（ACCESSIBILITY）安全追加 + 双回读
        for (component in manifest.accessibilityServices) {
            val item = enableAccessibilityServiceSafely(component)
            items.add(item)
        }

        // 5b. 通知监听服务（NOTIFICATION_LISTENER）安全追加 + 回读
        for (component in manifest.notificationListenerServices) {
            val item = enableNotificationListenerSafely(component)
            items.add(item)
        }

        // 5c. 安全红线：高危组件严禁自动启用，仅提示用户手动前往系统设置开启
        for (component in manifest.deviceAdminComponents) {
            items.add(
                PermissionGrantItem(
                    name = component,
                    category = CATEGORY_MANUAL_HIGH_RISK,
                    status = PermissionGrantStatus.MANUAL_REQUIRED,
                    detail = "设备管理员（BIND_DEVICE_ADMIN）属于高危权限，禁止自动启用，请按需在系统设置中手动开启"
                )
            )
        }
        for (component in manifest.vpnServices) {
            items.add(
                PermissionGrantItem(
                    name = component,
                    category = CATEGORY_MANUAL_HIGH_RISK,
                    status = PermissionGrantStatus.MANUAL_REQUIRED,
                    detail = "VPN 服务（BIND_VPN_SERVICE）属于高危权限，禁止自动启用，请按需在系统设置中手动授权"
                )
            )
        }
        for (component in manifest.inputMethodServices) {
            items.add(
                PermissionGrantItem(
                    name = component,
                    category = CATEGORY_MANUAL_HIGH_RISK,
                    status = PermissionGrantStatus.MANUAL_REQUIRED,
                    detail = "输入法服务（BIND_INPUT_METHOD）属于高危权限，禁止自动启用，请按需在系统设置中手动开启"
                )
            )
        }

        val granted = items.count { it.status == PermissionGrantStatus.GRANTED }
        val skipped = items.count { it.status == PermissionGrantStatus.SKIPPED_UNSUPPORTED }
        val manual = items.count { it.status == PermissionGrantStatus.MANUAL_REQUIRED }
        val failed = items.count { it.status == PermissionGrantStatus.FAILED }

        val summary = buildString {
            if (items.isEmpty()) {
                append("该应用无额外权限需授予")
            } else {
                append("已授予 $granted 项")
                if (skipped > 0) append("，跳过不支持 $skipped 项")
                if (manual > 0) append("，需手动开启 $manual 项")
                if (failed > 0) append("，失败 $failed 项")
            }
            if (needsRestartHint) {
                append("；部分特殊权限需重启目标应用生效")
            }
        }

        log("[权限] $pkg 赋权汇总：$summary")
        return PermissionGrantReport(
            packageName = pkg,
            items = items,
            needsAppRestartHint = needsRestartHint,
            summary = summary
        )
    }

    private fun enableAccessibilityServiceSafely(component: String): PermissionGrantItem {
        val currentRaw = bridge.getSecureSetting(SETTING_ENABLED_ACCESSIBILITY_SERVICES)
        val merged = mergeColonSeparatedServices(currentRaw, component)
        val putServicesOk = bridge.putSecureSetting(SETTING_ENABLED_ACCESSIBILITY_SERVICES, merged)
        val putEnabledOk = bridge.putSecureSetting(SETTING_ACCESSIBILITY_ENABLED, "1")
        if (!putServicesOk || !putEnabledOk) {
            return PermissionGrantItem(
                name = component,
                category = CATEGORY_ACCESSIBILITY,
                status = PermissionGrantStatus.FAILED,
                detail = "写入无障碍服务设置失败"
            )
        }
        val readbackServices = bridge.getSecureSetting(SETTING_ENABLED_ACCESSIBILITY_SERVICES)
        val readbackEnabled = bridge.getSecureSetting(SETTING_ACCESSIBILITY_ENABLED)?.trim()
        val hasComponent = containsServiceEntry(readbackServices, component)
        val verified = hasComponent && readbackEnabled == "1"
        return PermissionGrantItem(
            name = component,
            category = CATEGORY_ACCESSIBILITY,
            status = if (verified) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
            detail = if (verified) {
                "已安全追加无障碍服务并双回读确认（保留原有服务）"
            } else {
                "无障碍服务回读校验未通过 (enabled=$readbackEnabled, hasService=$hasComponent)"
            }
        )
    }

    private fun enableNotificationListenerSafely(component: String): PermissionGrantItem {
        val currentRaw = bridge.getSecureSetting(SETTING_ENABLED_NOTIFICATION_LISTENERS)
        val merged = mergeColonSeparatedServices(currentRaw, component)
        val putOk = bridge.putSecureSetting(SETTING_ENABLED_NOTIFICATION_LISTENERS, merged)
        if (!putOk) {
            return PermissionGrantItem(
                name = component,
                category = CATEGORY_NOTIFICATION_LISTENER,
                status = PermissionGrantStatus.FAILED,
                detail = "写入通知监听服务设置失败"
            )
        }
        val readback = bridge.getSecureSetting(SETTING_ENABLED_NOTIFICATION_LISTENERS)
        val verified = containsServiceEntry(readback, component)
        return PermissionGrantItem(
            name = component,
            category = CATEGORY_NOTIFICATION_LISTENER,
            status = if (verified) PermissionGrantStatus.GRANTED else PermissionGrantStatus.FAILED,
            detail = if (verified) {
                "已安全追加通知监听服务并回读确认（保留原有服务）"
            } else {
                "通知监听服务回读校验未通过"
            }
        )
    }

    private data class AppOpRule(val opName: String, val minApi: Int)

    companion object {
        const val CATEGORY_RUNTIME = "RUNTIME"
        const val CATEGORY_APPOPS = "APPOPS"
        const val CATEGORY_SPECIAL_ADB = "SPECIAL_ADB"
        const val CATEGORY_BATTERY_WHITELIST = "BATTERY_WHITELIST"
        const val CATEGORY_ACCESSIBILITY = "ACCESSIBILITY"
        const val CATEGORY_NOTIFICATION_LISTENER = "NOTIFICATION_LISTENER"
        const val CATEGORY_MANUAL_HIGH_RISK = "MANUAL_HIGH_RISK"

        const val SETTING_ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
        const val SETTING_ACCESSIBILITY_ENABLED = "accessibility_enabled"
        const val SETTING_ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

        const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        const val PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS =
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"

        val SPECIAL_ADB_WHITELIST: List<String> = listOf(
            "android.permission.READ_LOGS",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.DUMP"
        )

        val FORBIDDEN_DESTRUCTIVE_PERMISSIONS: Set<String> = setOf(
            "android.permission.INSTALL_PACKAGES",
            "android.permission.DELETE_PACKAGES",
            "android.permission.REBOOT",
            "android.permission.MASTER_CLEAR",
            "android.permission.FACTORY_TEST",
            "android.permission.RECOVERY"
        )

        private val APPOPS_RULES: Map<String, AppOpRule> = linkedMapOf(
            "android.permission.SYSTEM_ALERT_WINDOW" to AppOpRule("SYSTEM_ALERT_WINDOW", 23),
            "android.permission.MANAGE_EXTERNAL_STORAGE" to AppOpRule("MANAGE_EXTERNAL_STORAGE", 30),
            "android.permission.WRITE_SETTINGS" to AppOpRule("WRITE_SETTINGS", 23),
            "android.permission.PACKAGE_USAGE_STATS" to AppOpRule("GET_USAGE_STATS", 23),
            "android.permission.REQUEST_INSTALL_PACKAGES" to AppOpRule("REQUEST_INSTALL_PACKAGES", 26),
            PERM_POST_NOTIFICATIONS to AppOpRule("POST_NOTIFICATION", 23),
            "android.permission.SCHEDULE_EXACT_ALARM" to AppOpRule("SCHEDULE_EXACT_ALARM", 31)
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

        fun isPermissionGrantedInDump(dumpOutput: String, permission: String): Boolean {
            return dumpOutput.contains("$permission: granted=true")
        }

        fun mergeColonSeparatedServices(existingRaw: String?, componentToAdd: String): String {
            val cleaned = existingRaw?.trim().orEmpty()
            val list = linkedSetOf<String>()
            if (cleaned.isNotEmpty() && !cleaned.equals("null", ignoreCase = true)) {
                cleaned.split(':')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                    .forEach { list.add(it) }
            }
            if (!list.any { isSameComponent(it, componentToAdd) }) {
                list.add(componentToAdd)
            }
            return list.joinToString(":")
        }

        fun containsServiceEntry(raw: String?, component: String): Boolean {
            val cleaned = raw?.trim().orEmpty()
            if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true)) return false
            return cleaned.split(':')
                .map { it.trim() }
                .any { isSameComponent(it, component) }
        }

        private fun isSameComponent(a: String, b: String): Boolean {
            if (a == b) return true
            val na = expandComponentShorthand(a)
            val nb = expandComponentShorthand(b)
            return na != null && nb != null && na == nb
        }

        private fun expandComponentShorthand(entry: String): String? {
            val slash = entry.indexOf('/')
            if (slash <= 0 || slash == entry.lastIndex) return null
            val pkg = entry.substring(0, slash)
            val cls = entry.substring(slash + 1)
            val fullCls = if (cls.startsWith(".")) "$pkg$cls" else cls
            return "$pkg/$fullCls"
        }

        fun isBatteryWhitelisted(whitelistOutput: String, packageName: String): Boolean {
            val pattern = Regex("""(?:^|,|\s)${Regex.escape(packageName)}(?:,|\s|$)""")
            return pattern.containsMatchIn(whitelistOutput)
        }
    }
}
