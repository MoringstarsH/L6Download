package com.flymeauto.carhelper.root

import com.flymeauto.shared.GrantSafety
import org.json.JSONObject

object RootServiceProtocol {
    const val SOCKET_NAME = "l6helper_rootsvc"
    const val PER_USER_RANGE = 100_000
    const val PROTOCOL_VERSION = 3
    const val INSTALL_TIMEOUT_MS = 1_080_000
    val buildVersion = com.flymeauto.carhelper.BuildConfig.VERSION_CODE.toString() + "/" +
        com.flymeauto.carhelper.BuildConfig.VERSION_NAME

    fun compatible(ping: RootServiceResponse): Boolean = ping.ok &&
        ping.data["protocolVersion"] == PROTOCOL_VERSION.toString() && ping.data["buildVersion"] == buildVersion

    fun timeout(action: String, default: Int) =
        if (action == ACTION_INSTALL_APK) maxOf(INSTALL_TIMEOUT_MS, default) else default

    val INSTALL_FAILURE = Regex("""(?im)^\s*Failure\s*\[[^\r\n]+]\s*$""")
    val INSTALL_SUCCESS = Regex("""(?im)^\s*Success\s*$""")

    fun installUncertain(response: RootServiceResponse): Boolean {
        if (response.data["dispatched"] == "false") return false
        if (response.data["uncertain"] == "true") return true
        val failure = INSTALL_FAILURE.containsMatchIn(response.output)
        val success = INSTALL_SUCCESS.containsMatchIn(response.output)
        return !failure && !(response.ok && response.exitCode == 0 && success)
    }

    const val ACTION_PING = "ping"
    const val ACTION_ENABLE_WIRELESS_ADB = "enable_wireless_adb"
    const val ACTION_GET_TLS_PORT_INFO = "get_tls_port_info"
    const val ACTION_INJECT_ADB_KEY = "inject_adb_key"
    const val ACTION_RESTART_ADBD = "restart_adbd"
    const val ACTION_GET_DEVICE_INFO = "get_device_info"
    const val ACTION_LIST_THIRD_PARTY_PACKAGES = "list_third_party_packages"
    const val ACTION_INSPECT_OVERLAY = "inspect_overlay"
    const val ACTION_SET_OVERLAY = "set_overlay"
    const val ACTION_GRANT_PERMISSION = "grant_permission"
    const val ACTION_INSTALL_APK = "install_apk"
    const val ACTION_SET_APPOP = "set_appop"
    const val ACTION_GET_APPOP = "get_appop"
    const val ACTION_DUMP_PACKAGE = "dump_package"
    const val ACTION_ADD_BATTERY_WHITELIST = "add_battery_whitelist"
    const val ACTION_GET_BATTERY_WHITELIST = "get_battery_whitelist"
    const val ACTION_GET_SECURE_SETTING = "get_secure_setting"
    const val ACTION_PUT_SECURE_SETTING = "put_secure_setting"
    const val ACTION_SHUTDOWN = "shutdown"

    internal val WRITE_ACTIONS = setOf(
        ACTION_ENABLE_WIRELESS_ADB,
        ACTION_INJECT_ADB_KEY,
        ACTION_RESTART_ADBD,
        ACTION_SET_OVERLAY,
        ACTION_GRANT_PERMISSION,
        ACTION_SET_APPOP,
        ACTION_ADD_BATTERY_WHITELIST,
        ACTION_PUT_SECURE_SETTING,
        ACTION_INSTALL_APK
    )

    private val PACKAGE_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")
    private val PERMISSION_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val ADB_PUBKEY_LINE_REGEX = Regex("""^[A-Za-z0-9+/=]{200,1400} l6helper@adb$""")
    private val MANAGED_APK_PATH_REGEX = Regex(
        """^(?:/data/local/tmp|/data/(?:user/\d+|data)/com\.flymeauto\.carhelper/cache(?:/staging)?)/l6helper_[a-zA-Z0-9_-]{4,64}\.apk$"""
    )
    private val AUTH_EPOCH_FILE_PATH_REGEX = Regex(
        """^/data/(?:user/0|data)/com\.flymeauto\.carhelper/no_backup/[a-zA-Z0-9._-]{1,64}\.revocation_epoch$"""
    )
    private val ALLOWED_APPOPS = setOf(
        "SYSTEM_ALERT_WINDOW",
        "MANAGE_EXTERNAL_STORAGE",
        "WRITE_SETTINGS",
        "GET_USAGE_STATS",
        "REQUEST_INSTALL_PACKAGES",
        "POST_NOTIFICATION",
        "SCHEDULE_EXACT_ALARM"
    )
    private val ALLOWED_SECURE_SETTING_KEYS = setOf(
        "enabled_accessibility_services",
        "accessibility_enabled",
        "enabled_notification_listeners"
    )

    /**
     * 严格校验 Unix 域套接字对端 UID：仅允许 root (uid 0) 或用户 0 下本应用的完整 UID。
     */
    fun isPeerAllowed(peerUid: Int, allowedAppUid: Int): Boolean {
        if (peerUid < 0) return false
        if (peerUid == 0) return true
        return allowedAppUid in 1 until PER_USER_RANGE && peerUid == allowedAppUid
    }

    fun isValidPackageName(pkg: String): Boolean {
        return pkg.length in 3..160 && PACKAGE_REGEX.matches(pkg)
    }

    fun isValidOverlayMode(mode: String): Boolean {
        return mode == "allow" || mode == "default"
    }

    fun isValidPermissionName(permission: String): Boolean {
        return permission.length in 5..180 && PERMISSION_REGEX.matches(permission)
    }

    fun isValidAdbPubKeyLine(line: String): Boolean {
        return ADB_PUBKEY_LINE_REGEX.matches(line.trim())
    }

    fun isValidManagedApkPath(path: String): Boolean {
        return !path.contains("..") && MANAGED_APK_PATH_REGEX.matches(path)
    }

    fun isValidAuthEpochFilePath(path: String): Boolean {
        return !path.contains("..") && AUTH_EPOCH_FILE_PATH_REGEX.matches(path)
    }

    fun isValidAppOp(op: String): Boolean = op in ALLOWED_APPOPS

    fun isValidSecureSettingKey(key: String): Boolean = key in ALLOWED_SECURE_SETTING_KEYS

    fun isValidSecureSettingValue(key: String, value: String): Boolean = when (key) {
        "accessibility_enabled" -> value == "0" || value == "1"
        "enabled_accessibility_services",
        "enabled_notification_listeners" -> value.isNotBlank() && GrantSafety.list(value)
        else -> false
    }

    fun encodeRequest(action: String, params: Map<String, String> = emptyMap()): String {
        val root = JSONObject()
        root.put("action", action)
        val p = JSONObject()
        params.forEach { (k, v) -> p.put(k, v) }
        root.put("params", p)
        return root.toString()
    }

    fun decodeRequest(line: String): Pair<String, Map<String, String>> {
        val obj = JSONObject(line)
        val action = obj.optString("action", "")
        val paramsObj = obj.optJSONObject("params")
        val map = linkedMapOf<String, String>()
        if (paramsObj != null) {
            val keys = paramsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = paramsObj.optString(k, "")
            }
        }
        return action to map
    }

    fun encodeResponse(response: RootServiceResponse): String {
        val obj = JSONObject()
        obj.put("ok", response.ok)
        obj.put("exitCode", response.exitCode)
        obj.put("output", response.output)
        if (response.error != null) obj.put("error", response.error)
        if (response.data.isNotEmpty()) {
            val d = JSONObject()
            response.data.forEach { (k, v) -> d.put(k, v) }
            obj.put("data", d)
        }
        return obj.toString()
    }

    fun decodeResponse(line: String): RootServiceResponse {
        val obj = JSONObject(line)
        val dataObj = obj.optJSONObject("data")
        val data = linkedMapOf<String, String>()
        if (dataObj != null) {
            val keys = dataObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                data[k] = dataObj.optString(k, "")
            }
        }
        return RootServiceResponse(
            ok = obj.optBoolean("ok", false),
            exitCode = obj.optInt("exitCode", -1),
            output = obj.optString("output", ""),
            error = if (obj.has("error") && !obj.isNull("error")) obj.optString("error") else null,
            data = data
        )
    }
}

data class RootServiceResponse(
    val ok: Boolean,
    val exitCode: Int = 0,
    val output: String = "",
    val error: String? = null,
    val data: Map<String, String> = emptyMap()
)

interface RootServiceBridge {
    fun ping(): RootServiceResponse
    fun enableWirelessAdb(): RootServiceResponse
    fun getTlsPortInfo(): RootServiceResponse
    fun injectAdbKey(pubkeyLine: String): RootServiceResponse
    fun restartAdbd(): RootServiceResponse
    fun getDeviceInfo(): RootServiceResponse
    fun listThirdPartyPackages(): RootServiceResponse
    fun inspectOverlay(packageName: String): RootServiceResponse
    fun setOverlay(packageName: String, mode: String): RootServiceResponse
    fun grantPermission(packageName: String, permission: String): RootServiceResponse
    fun installApk(managedApkPath: String): RootServiceResponse
    fun installApk(
        managedApkPath: String,
        expectedAuthEpoch: Long?,
        authEpochFilePath: String?
    ): RootServiceResponse = installApk(managedApkPath)
    fun setAppOp(packageName: String, op: String, mode: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun getAppOp(packageName: String, op: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun dumpPackage(packageName: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun addBatteryWhitelist(packageName: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun getBatteryWhitelist(): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun getSecureSetting(key: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
    fun putSecureSetting(key: String, value: String): RootServiceResponse =
        RootServiceResponse(ok = false, exitCode = -1, error = "not supported")
}
