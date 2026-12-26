package com.flymeauto.apkinstaller

import com.flymeauto.shared.GrantSafety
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
        if (pkg.length !in 3..160 || !SAFE_PACKAGE_REGEX.matches(pkg)) {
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
        fun blocked(reason: String) = PermissionGrantReportSummary(pkg, 0, 0, 0, 1, false, reason,
            listOf(PermissionGrantReportItem(pkg, "RUNTIME", "FAILED", reason)))
        fun read(cmd: String) = runShell(cmd).takeIf { it.exitCode == 0 }?.output?.trim()
        if (userId.trim() != "0" || read("am get-current-user") != "0") return blocked("仅允许已确认的用户 0")
        val effectiveUser = "0"
        val apiLevel = read("getprop ro.build.version.sdk")?.toIntOrNull()?.takeIf { it > 0 }
            ?: return blocked("无法确认车机 SDK，已停止授权")
        val effective = profile.allRequestedPermissions.filter { it.maxSdkVersion == 0 || apiLevel <= it.maxSdkVersion }
            .map { it.name }.toSet()
        val items = mutableListOf<PermissionGrantReportItem>()
        var needsRestartHint = false

        var dumpOutput = read("dumpsys package $pkg").orEmpty()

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
            if (GrantSafety.granted(dumpOutput, perm)) {
                items.add(PermissionGrantReportItem(perm, "RUNTIME", "GRANTED", "安装 -g 已授予并回读确认"))
            } else {
                val res = runShell("pm grant --user $effectiveUser $pkg $perm 2>&1")
                dumpOutput = read("dumpsys package $pkg").orEmpty()
                val verified = res.exitCode == 0 && GrantSafety.granted(dumpOutput, perm)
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
                val dump = read("dumpsys package $pkg").orEmpty()
                val verified = res.exitCode == 0 && GrantSafety.granted(dump, perm)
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
            if (perm !in effective || perm !in ApkPermissionInspector.SPECIAL_ADB_WHITELIST) continue
            val res = runShell("pm grant --user $effectiveUser $pkg $perm 2>&1")
            val dump = read("dumpsys package $pkg").orEmpty()
            val verified = res.exitCode == 0 && GrantSafety.granted(dump, perm)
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
        if (profile.requestsBatteryWhitelist && ApkPermissionInspector.PERM_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in effective) {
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

        fun appendService(component: String, key: String, category: String) {
            val ok = GrantSafety.append(pkg, component, key,
                { read("settings --user 0 get secure $it") },
                { k, v -> runShell("settings --user 0 put secure $k '$v'").exitCode == 0 })
            items.add(PermissionGrantReportItem(component, category, if (ok) "GRANTED" else "FAILED",
                if (ok) "服务列表已完整回读" else "服务校验、读取或写入失败，已停止"))
        }
        profile.accessibilityServices.forEach { appendService(it, "enabled_accessibility_services", "ACCESSIBILITY") }
        profile.notificationListenerServices.forEach { appendService(it, "enabled_notification_listeners", "NOTIFICATION_LISTENER") }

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
        val boundedItems = items.take(MAX_REPORT_ITEMS).map { item ->
            if (item.detail.length > MAX_DETAIL_CHARS) item.copy(detail = item.detail.take(MAX_DETAIL_CHARS - 3) + "...") else item
        }
        val truncSuffix = if (items.size > MAX_REPORT_ITEMS) "（明细已截断，仅保留前 $MAX_REPORT_ITEMS 项）" else ""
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
            if (truncSuffix.isNotEmpty()) append(truncSuffix)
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
            items = boundedItems
        )
    }

    private const val MAX_REPORT_ITEMS = 128
    private const val MAX_DETAIL_CHARS = 240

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
}
