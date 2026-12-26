package com.flymeauto.apkinstaller

import com.flymeauto.shared.GrantSafety

internal object InstalledPackageVerifier {
    private val RESTRICTED_REQUESTED_PERMISSION = Regex("""^([A-Za-z0-9._]+): restricted=(true|false)$""")

    internal fun normalizeRequestedPermissionLine(line: String): String {
        val trimmed = line.trim()
        return RESTRICTED_REQUESTED_PERMISSION.matchEntire(trimmed)?.groupValues?.get(1) ?: trimmed
    }

    fun failure(profile: ApkPermissionProfile, sha: String, shell: (String) -> ShellResult): String? {
        val pkg = profile.packageName
        if (!Regex("[0-9a-fA-F]{64}").matches(sha)) return "快照摘要无效"
        if (!GrantSafety.component("$pkg/.Check")) return "包名无效"
        fun read(command: String) = shell(command).takeIf { it.exitCode == 0 }?.output
        val path = read("pm path --user 0 $pkg")?.trim()?.takeIf { it.startsWith("package:") }
            ?.removePrefix("package:") ?: return "无法确认用户 0 的安装路径"
        if (!Regex("""/data/app/[a-zA-Z0-9._~=/+-]+/base\.apk""").matches(path)) return "安装路径异常"
        val sdk = read("getprop ro.build.version.sdk")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            ?: return "无法确认车机 API 级别"
        val dump = read("dumpsys package $pkg")?.lines() ?: return "无法读取安装包信息"
        val packages = dump.indexOfFirst { it.trim() == "Packages:" }
        if (packages < 0) return "缺少已安装包记录"
        val entries = dump.drop(packages + 1).filter { it.isNotBlank() }.takeWhile { it.first().isWhitespace() }
        val header = entries.firstOrNull() ?: return "缺少安装包标识"
        if (!header.trim().startsWith("Package [$pkg] (")) return "安装包名不符"
        fun indent(line: String) = line.indexOfFirst { !it.isWhitespace() }
        val block = entries.drop(1).takeWhile { indent(it) > indent(header) }
        val code = block.singleOrNull { it.trimStart().startsWith("versionCode=") }
            ?.trim()?.substringAfter('=')?.substringBefore(' ')?.toLongOrNull()
        if (code != profile.versionCode) return "安装版本码不符或缺失"
        if (block.none { it.trim().startsWith("User 0:") && "installed=true" in it.trim().split(' ') })
            return "未确认用户 0 已安装"
        val expected = profile.allRequestedPermissions.filter { it.maxSdkVersion == 0 || sdk <= it.maxSdkVersion }
            .map { it.name }.toSet()
        val requested = block.indexOfFirst { it.trim() == "requested permissions:" }
        val actual = if (requested < 0) emptySet() else block.drop(requested + 1)
            .takeWhile { indent(it) > indent(block[requested]) }
            .map(::normalizeRequestedPermissionLine)
            .toSet()
        if (actual != expected) return "请求权限清单不符"

        // Resolver tables omit services without intent filters. Query each explicit component instead.
        val services = profile.declaredServices
        val resolver = dump.indexOfFirst { it.trim() == "Service Resolver Table:" }
        if (resolver >= 0) {
            for (line in dump.drop(resolver + 1).takeWhile { it.isBlank() || it.first().isWhitespace() }) {
                val entry = line.trim().split(Regex("""\s+""")).firstOrNull { it.startsWith("$pkg/") } ?: continue
                if (ApkPermissionInspector.normalizeComponentName(pkg, entry.substringAfter('/')) !in services)
                    return "系统登记了清单外服务 $entry"
            }
        }
        if (profile.accessibilityServices.toSet() != services.filterValues {
                it == ApkPermissionInspector.PERM_BIND_ACCESSIBILITY_SERVICE }.keys ||
            profile.notificationListenerServices.toSet() != services.filterValues {
                it == ApkPermissionInspector.PERM_BIND_NOTIFICATION_LISTENER_SERVICE }.keys) return "服务清单不完整"
        for ((component, permission) in services) {
            if (!GrantSafety.component(component, pkg)) return "无效服务组件"
            val info = read("cmd package query-services --user 0 --query-flags 512 -n '$component'")
                ?.lines()?.map { it.trim() } ?: return "无法查询服务 $component"
            val fields = info.dropWhile { it != "ServiceInfo:" }.drop(1).takeWhile { it != "ApplicationInfo:" }
            val protection = fields.filter { it.startsWith("permission=") }
            if (info.count { it == "ServiceInfo:" } != 1 || "packageName=$pkg" !in fields ||
                "name=" + component.substringAfter('/') !in fields || protection.size > 1 ||
                protection.singleOrNull()?.substringAfter('=')?.takeUnless { it == "null" }.orEmpty() != permission)
                return "服务注册或保护权限不符 $component"
        }
        if (read("sha256sum '$path'")?.trim()?.substringBefore(' ') != sha) return "已安装 APK 摘要不符"
        return null
    }
}
