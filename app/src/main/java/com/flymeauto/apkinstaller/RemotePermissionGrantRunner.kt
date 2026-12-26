package com.flymeauto.apkinstaller

data class PermissionGrantReportItem(
    val name: String,
    val category: String,
    val status: String, // GRANTED / SKIPPED_UNSUPPORTED / MANUAL_REQUIRED / FAILED
    val detail: String
)

data class PermissionGrantReportSummary(
    val packageName: String,
    val grantedCount: Int,
    val skippedCount: Int,
    val manualCount: Int,
    val failedCount: Int,
    val needsAppRestartHint: Boolean,
    val summary: String,
    val items: List<PermissionGrantReportItem>
)

/**
 * Telnet / 无线 ADB 兜底通道共用的 5 类权限授予与写后回读校验执行器，
 * 与车机端 L6Helper AppPermissionGrantEngine 保持完全一致的规则。
 */
object RemotePermissionGrantRunner {

    private val SAFE_PACKAGE_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")
    private val SAFE_PERM_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val SAFE_COMPONENT_REGEX = Regex("""^[a-zA-Z0-9._/$]{3,320}$""")

    private val APPOP_MIN_API = mapOf(
        "android.permission.SYSTEM_ALERT_WINDOW" to ("SYSTEM_ALERT_WINDOW" to 23),
        "android.permission.MANAGE_EXTERNAL_STORAGE" to ("MANAGE_EXTERNAL_STORAGE" to 30),
        "android.permission.WRITE_SETTINGS" to ("WRITE_SETTINGS" to 23),
        "android.permission.PACKAGE_USAGE_STATS" to ("GET_USAGE_STATS" to 23),
        "android.permission.REQUEST_INSTALL_PACKAGES" to ("REQUEST_INSTALL_PACKAGES" to 26),
        ApkPermissionInspector.PERM_POST_NOTIFICATIONS to ("POST_NOTIFICATION" to 23),
        "android.permission.SCHEDULE_EXACT_ALARM" to ("SCHEDULE_EXACT_ALARM" to 31)
    )

    private val API31_PLUS_RUNTIME_PERMS = setOf(
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.BLUETOOTH_ADVERTISE",
        "android.permission.UWB_RANGING"
    )

    private val API33_PLUS_RUNTIME_PERMS = setOf(
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.BODY_SENSORS_BACKGROUND"
    )

    private val API34_PLUS_RUNTIME_PERMS = setOf(
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    )

    fun grantAllDeclared(
        profile: ApkPermissionProfile,
        userId: String,
        runShell: (String) -> ShellResult,
        log: (String) -> Unit
    ): PermissionGrantReportSummary {
        val pkg = profile.packageName
        if (!SAFE_PACKAGE_REGEX.matches(pkg)) {
            return PermissionGrantReportSummary(
                packageName = pkg,
                grantedCount = 0,
                skippedCount = 0,
                manualCount = 0,
                failedCount = 1,
                needsAppRestartHint = false,
                summary = "包名格式无效，已跳过权限授予",
                items = listOf(PermissionGrantReportItem(pkg, "RUNTIME", "FAILED", "非法包名"))
            )
        }
        val effectiveUser = userId.trim().ifBlank { "0" }
        val apiLevel = runShell("getprop ro.build.version.sdk").output.trim().toIntOrNull() ?: 30
        val items = mutableListOf<PermissionGrantReportItem>()
        var needsRestartHint = false

        var dumpOutput = runShell("dumpsys package $pkg").output

        // 1. 运行时危险权限核对与补授
        for (req in profile.runtimePermissions) {
            val perm = req.name
            if (!SAFE_PERM_REGEX.matches(perm)) continue
            if ((req.maxSdkVersion > 0 && apiLevel > req.maxSdkVersion) || !isRuntimeSupportedOnApi(perm, apiLevel)) {
                items.add(
                    PermissionGrantReportItem(
                        name = perm,
                        category = "RUNTIME",
                        status = "SKIPPED_UNSUPPORTED",
                        detail = "当前车机系统 (API $apiLevel) 不支持该权限，已安全跳过"
                    )
                )
                continue
            }
            if (dumpOutput.contains("$perm: granted=true")) {
                items.add(PermissionGrantReportItem(perm, "RUNTIME", "GRANTED", "安装 -g 已授予并回读确认"))
            } else {
                val res = runShell("pm grant --user $effectiveUser $pkg $perm 2>&1")
                dumpOutput = runShell("dumpsys package $pkg").output
                val verified = res.exitCode == 0 && dumpOutput.contains("$perm: granted=true")
                items.add(
                    PermissionGrantReportItem(
                        name = perm,
                        category = "RUNTIME",
                        status = if (verified) "GRANTED" else "FAILED",
                        detail = if (verified) "已补授并回读确认" else "授权未生效: ${res.output.take(120)}"
                    )
                )
            }
        }

        // 2. 高级 appops 权限
        for (req in profile.appOpsPermissions) {
            val perm = req.name
            val rule = APPOP_MIN_API[perm] ?: continue
            val (opName, minApi) = rule
            if (req.maxSdkVersion > 0 && apiLevel > req.maxSdkVersion) {
                items.add(PermissionGrantReportItem(perm, "APPOPS", "SKIPPED_UNSUPPORTED", "超出 maxSdkVersion"))
                continue
            }
            if (perm == ApkPermissionInspector.PERM_POST_NOTIFICATIONS && apiLevel >= 33) {
                val res = runShell("pm grant --user $effectiveUser $pkg $perm 2>&1")
                val dump = runShell("dumpsys package $pkg").output
                val verified = res.exitCode == 0 && dump.contains("$perm: granted=true")
                items.add(
                    PermissionGrantReportItem(
                        name = perm,
                        category = "APPOPS",
                        status = if (verified) "GRANTED" else "FAILED",
                        detail = if (verified) "已授予通知权限并回读确认" else "授权未生效: ${res.output.take(120)}"
                    )
                )
                continue
            }
            if (apiLevel < minApi) {
                items.add(
                    PermissionGrantReportItem(
                        name = perm,
                        category = "APPOPS",
                        status = "SKIPPED_UNSUPPORTED",
                        detail = "需 Android API $minApi+，当前 API $apiLevel 已跳过"
                    )
                )
                continue
            }
            val setRes = runShell("appops set --user $effectiveUser $pkg $opName allow 2>&1")
            val getRes = runShell("appops get --user $effectiveUser $pkg $opName 2>&1")
            val verified = setRes.exitCode == 0 && parseAppOpMode(getRes.output, opName) == "allow"
            items.add(
                PermissionGrantReportItem(
                    name = perm,
                    category = "APPOPS",
                    status = if (verified) "GRANTED" else "FAILED",
                    detail = if (verified) "已设置 $opName=allow 并回读确认" else "设置或回读失败: ${getRes.output.take(120)}"
                )
            )
        }

        // 3. 受控特殊 ADB 权限（仅白名单且显式 <uses-permission>）
        for (perm in profile.specialAdbPermissions) {
            if (perm !in ApkPermissionInspector.SPECIAL_ADB_WHITELIST) continue
            val res = runShell("pm grant --user $effectiveUser $pkg $perm 2>&1")
            val dump = runShell("dumpsys package $pkg").output
            val verified = res.exitCode == 0 && dump.contains("$perm: granted=true")
            if (verified) needsRestartHint = true
            items.add(
                PermissionGrantReportItem(
                    name = perm,
                    category = "SPECIAL_ADB",
                    status = if (verified) "GRANTED" else "FAILED",
                    detail = if (verified) "已授予并回读确认（需重启目标应用生效）" else "授权未生效: ${res.output.take(120)}"
                )
            )
        }

        // 4. 电池优化白名单
        if (profile.requestsBatteryWhitelist) {
            val addRes = runShell("cmd deviceidle whitelist +$pkg 2>&1 || dumpsys deviceidle whitelist +$pkg 2>&1")
            val listRes = runShell("dumpsys deviceidle whitelist 2>&1")
            val verified = addRes.exitCode == 0 &&
                Regex("""(?:^|,|\s)${Regex.escape(pkg)}(?:,|\s|$)""").containsMatchIn(listRes.output)
            items.add(
                PermissionGrantReportItem(
                    name = ApkPermissionInspector.PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    category = "BATTERY_WHITELIST",
                    status = if (verified) "GRANTED" else "FAILED",
                    detail = if (verified) "已加入电池优化白名单并回读确认" else "电池白名单回读未通过"
                )
            )
        }

        // 5a. 无障碍服务安全追加 + 双回读
        for (component in profile.accessibilityServices) {
            if (!SAFE_COMPONENT_REGEX.matches(component)) continue
            val existing = runShell("settings get secure enabled_accessibility_services").output
            val merged = mergeServiceList(existing, component)
            val put1 = runShell("settings put secure enabled_accessibility_services \"$merged\"")
            val put2 = runShell("settings put secure accessibility_enabled 1")
            val rb1 = runShell("settings get secure enabled_accessibility_services").output
            val rb2 = runShell("settings get secure accessibility_enabled").output.trim()
            val verified = put1.exitCode == 0 && put2.exitCode == 0 &&
                containsService(rb1, component) && rb2 == "1"
            items.add(
                PermissionGrantReportItem(
                    name = component,
                    category = "ACCESSIBILITY",
                    status = if (verified) "GRANTED" else "FAILED",
                    detail = if (verified) "已安全追加无障碍服务并双回读确认" else "无障碍服务回读校验未通过"
                )
            )
        }

        // 5b. 通知监听服务安全追加 + 回读
        for (component in profile.notificationListenerServices) {
            if (!SAFE_COMPONENT_REGEX.matches(component)) continue
            val existing = runShell("settings get secure enabled_notification_listeners").output
            val merged = mergeServiceList(existing, component)
            val put = runShell("settings put secure enabled_notification_listeners \"$merged\"")
            val rb = runShell("settings get secure enabled_notification_listeners").output
            val verified = put.exitCode == 0 && containsService(rb, component)
            items.add(
                PermissionGrantReportItem(
                    name = component,
                    category = "NOTIFICATION_LISTENER",
                    status = if (verified) "GRANTED" else "FAILED",
                    detail = if (verified) "已安全追加通知监听服务并回读确认" else "通知监听服务回读校验未通过"
                )
            )
        }

        // 5c. 高危组件仅标记 MANUAL_REQUIRED
        for (manual in profile.manualRequiredComponents) {
            items.add(
                PermissionGrantReportItem(
                    name = manual.componentName,
                    category = "MANUAL_HIGH_RISK",
                    status = "MANUAL_REQUIRED",
                    detail = "${manual.label}属于高危组件，禁止自动启用，请按需在车机系统设置中手动开启"
                )
            )
        }

        val granted = items.count { it.status == "GRANTED" }
        val skipped = items.count { it.status == "SKIPPED_UNSUPPORTED" }
        val manual = items.count { it.status == "MANUAL_REQUIRED" }
        val failed = items.count { it.status == "FAILED" }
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
        log("[权限] $pkg 赋权完成：$summary")
        return PermissionGrantReportSummary(
            packageName = pkg,
            grantedCount = granted,
            skippedCount = skipped,
            manualCount = manual,
            failedCount = failed,
            needsAppRestartHint = needsRestartHint,
            summary = summary,
            items = items
        )
    }

    private fun isRuntimeSupportedOnApi(permission: String, apiLevel: Int): Boolean = when {
        permission in API34_PLUS_RUNTIME_PERMS -> apiLevel >= 34
        permission in API33_PLUS_RUNTIME_PERMS -> apiLevel >= 33
        permission in API31_PLUS_RUNTIME_PERMS -> apiLevel >= 31
        else -> true
    }

    private fun parseAppOpMode(raw: String, opName: String): String? {
        val regex = Regex("""(?m)^\s*(?:Uid mode:\s*)?${Regex.escape(opName)}:\s*([a-z_]+)(?=;|\s|$)""")
        return regex.findAll(raw.trim()).map { it.groupValues[1] }.distinct().singleOrNull()
    }

    internal fun mergeServiceList(existingRaw: String, component: String): String {
        val clean = existingRaw.trim()
        val entries = linkedSetOf<String>()
        if (clean.isNotEmpty() && !clean.equals("null", ignoreCase = true)) {
            clean.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                .forEach { entries.add(it) }
        }
        if (!entries.any { sameComponent(it, component) }) {
            entries.add(component)
        }
        return entries.joinToString(":")
    }

    internal fun containsService(raw: String, component: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true)) return false
        return clean.split(':').map { it.trim() }.any { sameComponent(it, component) }
    }

    private fun sameComponent(a: String, b: String): Boolean {
        if (a == b) return true
        val na = expand(a)
        val nb = expand(b)
        return na != null && nb != null && na == nb
    }

    private fun expand(entry: String): String? {
        val idx = entry.indexOf('/')
        if (idx <= 0 || idx == entry.lastIndex) return null
        val pkg = entry.substring(0, idx)
        val cls = entry.substring(idx + 1)
        return "$pkg/${if (cls.startsWith(".")) "$pkg$cls" else cls}"
    }
}
