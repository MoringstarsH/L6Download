package com.flymeauto.carhelper.install

/**
 * 统一提取包管理器 INSTALL_FAILED_* / INSTALL_PARSE_FAILED_* 错误码并转为清晰中文提示。
 * 绝不静默卸载车机已有应用。
 */
object InstallErrorTranslator {

    private val ERROR_CODE_REGEX = Regex("""\b(INSTALL_(?:PARSE_)?FAILED_[A-Z0-9_]+)\b""")

    fun extractErrorCode(output: String?): String? {
        if (output.isNullOrBlank()) return null
        return ERROR_CODE_REGEX.find(output)?.groupValues?.getOrNull(1)
    }

    fun explain(errorCode: String?, rawOutput: String? = null, exitCode: Int? = null): String {
        val code = errorCode ?: extractErrorCode(rawOutput)
        if (code != null) {
            val human = when (code) {
                "INSTALL_FAILED_UPDATE_INCOMPATIBLE" ->
                    "签名与车机已安装的同名应用不一致，请先在车机手动卸载旧版后再安装"
                "INSTALL_FAILED_VERSION_DOWNGRADE" ->
                    "安装包版本低于车机当前版本（禁止降级覆盖），请先手动卸载旧版或使用更高版本"
                "INSTALL_FAILED_INSUFFICIENT_STORAGE" ->
                    "车机存储空间不足，请清理车机空间后重试"
                "INSTALL_FAILED_NO_MATCHING_ABIS" ->
                    "安装包 CPU 架构（ABI）与当前车机不兼容"
                "INSTALL_FAILED_OLDER_SDK", "INSTALL_FAILED_NEWER_SDK" ->
                    "安装包要求的 Android 版本与当前车机系统不兼容"
                "INSTALL_FAILED_INVALID_APK",
                "INSTALL_PARSE_FAILED_NOT_APK",
                "INSTALL_PARSE_FAILED_NO_CERTIFICATES",
                "INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES",
                "INSTALL_PARSE_FAILED_UNEXPECTED_EXCEPTION" ->
                    "安装包损坏、未签名或格式无效"
                "INSTALL_FAILED_CONFLICTING_PROVIDER",
                "INSTALL_FAILED_DUPLICATE_PERMISSION" ->
                    "与车机已有应用的组件或权限定义冲突"
                "INSTALL_FAILED_USER_RESTRICTED" ->
                    "车机系统策略限制了当前用户的应用安装"
                "INSTALL_FAILED_VERIFICATION_FAILURE",
                "INSTALL_FAILED_VERIFICATION_TIMEOUT" ->
                    "系统包校验未通过或校验超时"
                "INSTALL_FAILED_ALREADY_EXISTS" ->
                    "目标应用已存在且未能覆盖安装"
                else ->
                    "车机包管理器拒绝安装 ($code)"
            }
            return "$human [$code]"
        }
        val tail = rawOutput?.trim()?.takeLast(180).orEmpty()
        return when {
            tail.isNotEmpty() -> "安装失败：$tail"
            exitCode != null -> "安装失败（退出码 $exitCode）"
            else -> "安装失败"
        }
    }
}
