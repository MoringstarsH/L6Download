package com.flymeauto.apkinstaller

enum class CarHelperBadgeTone {
    CONNECTED,
    PAIRED,
    PENDING_PAIR,
    UNDEPLOYED
}

data class CarHelperEntryModel(
    val badgeText: String,
    val badgeTone: CarHelperBadgeTone,
    val subtitle: String
)

data class CarHelperStatusOverview(
    val badgeText: String,
    val badgeTone: CarHelperBadgeTone,
    val versionSummary: String,
    val adbSummary: String,
    val adbReady: Boolean,
    val addressSummary: String,
    val hasAddress: Boolean,
    val upgradeNotice: String?,
    val deployButtonLabel: String
)

/**
 * 统一格式化手机端「车机插件」相关文案与版本比较逻辑：
 * - 全部使用自然直观的中文表达；
 * - 禁止在主界面透出底层内部标识或实现术语。
 */
object CarHelperUiFormatter {

    fun compareVersions(left: String?, right: String?): Int {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 0
        if (left.isNullOrBlank()) return -1
        if (right.isNullOrBlank()) return 1

        val aParts = parseVersionParts(left)
        val bParts = parseVersionParts(right)
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val av = aParts.getOrElse(i) { 0 }
            val bv = bParts.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    private fun parseVersionParts(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .split(".", "-", "_")
            .mapNotNull { part -> part.takeWhile { it.isDigit() }.toIntOrNull() }

    fun shouldOfferUpgrade(embeddedVersion: String?, remoteVersion: String?): Boolean {
        if (embeddedVersion.isNullOrBlank() || remoteVersion.isNullOrBlank()) return false
        return compareVersions(embeddedVersion, remoteVersion) > 0
    }

    fun primaryDeployButtonLabel(
        embeddedVersion: String?,
        remoteVersion: String?,
        isPaired: Boolean
    ): String = when {
        shouldOfferUpgrade(embeddedVersion, remoteVersion) ->
            "一键升级车机插件（v$embeddedVersion）"
        isPaired && !embeddedVersion.isNullOrBlank() ->
            "重新部署车机插件（v$embeddedVersion）"
        else ->
            "一键部署车机插件"
    }

    fun formatDeployHint(embeddedVersion: String?): String {
        val ver = embeddedVersion?.takeIf { it.isNotBlank() }?.let { "L6Helper v$it" } ?: "L6Helper 插件"
        return "已内置 $ver，点击后自动安装到车机并在车机屏幕上打开配对界面。"
    }

    fun formatDeployProgress(state: PluginDeployState): String? = when (state) {
        PluginDeployState.Idle -> null
        PluginDeployState.Preparing -> "1/3 正在准备内置车机插件..."
        PluginDeployState.Installing -> "2/3 正在推送安装到车机..."
        PluginDeployState.Launching -> "3/3 正在车机屏幕上打开配对界面..."
        is PluginDeployState.Completed ->
            if (state.launched) {
                "车机插件 v${state.versionName} 已就绪，请输入车机屏幕上的 6 位配对码"
            } else {
                "车机插件 v${state.versionName} 已安装，请在车机打开 L6Helper 查看配对码"
            }
        is PluginDeployState.Failed -> "部署未完成：${state.reason}"
    }

    fun formatEntry(
        pairing: CarHelperPairing?,
        status: CarHelperStatus?,
        awaitingPair: Boolean,
        targetMismatch: Boolean = false
    ): CarHelperEntryModel {
        return when {
            targetMismatch -> CarHelperEntryModel(
                badgeText = "目标已变更",
                badgeTone = CarHelperBadgeTone.PENDING_PAIR,
                subtitle = "目标地址已变更，请重新配对"
            )
            pairing != null && status != null -> CarHelperEntryModel(
                badgeText = "已连接",
                badgeTone = CarHelperBadgeTone.CONNECTED,
                subtitle = "已连接 · L6Helper v${status.pluginVersion}"
            )
            pairing != null -> CarHelperEntryModel(
                badgeText = "已配对",
                badgeTone = CarHelperBadgeTone.PAIRED,
                subtitle = "已配对车机插件 · 点击管理状态与权限"
            )
            awaitingPair -> CarHelperEntryModel(
                badgeText = "待配对",
                badgeTone = CarHelperBadgeTone.PENDING_PAIR,
                subtitle = "已部署插件 · 请输入车机屏幕 6 位配对码"
            )
            else -> CarHelperEntryModel(
                badgeText = "未部署",
                badgeTone = CarHelperBadgeTone.UNDEPLOYED,
                subtitle = "免远程 ADB · 一键权限与快速安装"
            )
        }
    }

    fun formatOverview(
        pairing: CarHelperPairing?,
        status: CarHelperStatus?,
        statusError: String?,
        carHost: String,
        embeddedVersion: String?,
        awaitingPair: Boolean,
        targetMismatch: Boolean = false
    ): CarHelperStatusOverview {
        val effectiveStatus = if (targetMismatch) null else status
        val entry = formatEntry(pairing, effectiveStatus, awaitingPair, targetMismatch)
        val remoteVersion = effectiveStatus?.pluginVersion?.takeIf { it.isNotBlank() }

        val versionSummary = when {
            remoteVersion != null && !embeddedVersion.isNullOrBlank() ->
                "车机 v$remoteVersion · 内置 v$embeddedVersion"
            remoteVersion != null ->
                "车机 v$remoteVersion"
            !embeddedVersion.isNullOrBlank() ->
                "内置 L6Helper v$embeddedVersion"
            else ->
                "未读取到版本信息"
        }

        val adbReady = effectiveStatus?.adbConnected == true
        val adbSummary = when {
            targetMismatch ->
                "目标地址已变更，请重新配对"
            pairing == null ->
                "配对后自动启用"
            effectiveStatus != null && effectiveStatus.adbConnected -> {
                val rootTag = if (effectiveStatus.adbShellUid == 0) " (Root)" else ""
                "已就绪$rootTag"
            }
            effectiveStatus != null ->
                "未就绪，可点下方重新初始化"
            !statusError.isNullOrBlank() ->
                "暂未连通，请确认车机已打开插件后刷新"
            else ->
                "点击右上角刷新查看"
        }

        val effectiveHost = carHost.trim().ifBlank { pairing?.host.orEmpty() }
        val hasAddress = effectiveHost.isNotBlank()
        val addressSummary = if (hasAddress) effectiveHost else "未设置，点击前往选择车机"

        val lacksModernCapabilities = effectiveStatus != null &&
            (!effectiveStatus.capabilities.asyncInstall || !effectiveStatus.capabilities.grantAllPermissions)

        val upgradeNotice = when {
            targetMismatch ->
                "可先部署插件，已部署的车机可直接输入新配对码"
            lacksModernCapabilities ->
                "当前车机插件版本较旧（缺少异步队列/全量赋权能力），请先一键升级至 v${embeddedVersion ?: "最新"}"
            shouldOfferUpgrade(embeddedVersion, remoteVersion) ->
                "内置插件已更新至 v$embeddedVersion，建议一键升级"
            else ->
                null
        }

        val deployLabel = primaryDeployButtonLabel(
            embeddedVersion = embeddedVersion,
            remoteVersion = remoteVersion,
            isPaired = pairing != null && !targetMismatch
        )

        return CarHelperStatusOverview(
            badgeText = entry.badgeText,
            badgeTone = entry.badgeTone,
            versionSummary = versionSummary,
            adbSummary = adbSummary,
            adbReady = adbReady,
            addressSummary = addressSummary,
            hasAddress = hasAddress,
            upgradeNotice = upgradeNotice,
            deployButtonLabel = deployLabel
        )
    }

    fun formatHomeChannelHint(
        pairing: CarHelperPairing?,
        status: CarHelperStatus?,
        targetMismatch: Boolean = false
    ): String = when {
        targetMismatch ->
            "目标地址已变更，请前往「车机插件」重新配对后再使用。"
        pairing != null && status != null ->
            "已连接 L6Helper v${status.pluginVersion}，将直接推送并校验安装。"
        pairing != null ->
            "已配对车机插件，安装与悬浮窗管理将优先使用此通道。"
        else ->
            "尚未配对车机插件，请先前往「车机插件」完成一键部署与配对。"
    }
}
