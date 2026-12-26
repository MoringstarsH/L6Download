package com.flymeauto.apkinstaller

import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.doAfterTextChanged

abstract class CarHelperDetailHost(source: HelperPortSource) : HelperPortSource by source {
    abstract fun currentCarHost(): String
    abstract fun currentMode(): ConnectionMode
    abstract fun onEditCarAddressRequested()
    abstract fun onOneClickDeployRequested()
    abstract fun onDeployExternalPluginRequested()
    abstract fun onPickExternalPluginRequested()
    abstract fun onLaunchCarHelperRequested()
    abstract fun onPairCarHelperRequested(code: String)
    abstract fun onUnpairCarHelperRequested()
    abstract fun onRefreshStatusRequested()
    abstract fun onEnsureAdbRequested()
    abstract fun onDefaultChannelToggled(useCarHelper: Boolean)
    abstract fun onOpenOverlayRequested()
    abstract fun onHelperPortChanged(portText: String)
}

/**
 * 负责「更多能力」中的车机插件主入口卡片状态同步，以及独立「车机插件」二级详情页的
 * 状态驱动渲染（部署引导 → 6 位码配对 → 已连接快捷操作）与高级设置折叠交互。
 */
class CarHelperDetailController(
    private val activity: AppCompatActivity,
    private val host: CarHelperDetailHost
) {
    // 「更多能力」主入口卡片
    private val tvHelperMenuSummary: TextView = activity.findViewById(R.id.tvHelperMenuSummary)
    private val tvHelperMenuBadge: TextView = activity.findViewById(R.id.tvHelperMenuBadge)

    // 详情页顶栏刷新按钮
    private val btnDetailRefresh: ImageButton = activity.findViewById(R.id.btnDetailRefresh)

    // 卡片 1：状态总览
    private val tvHelperDetailBadge: TextView = activity.findViewById(R.id.tvHelperDetailBadge)
    private val rowHelperAddress: View = activity.findViewById(R.id.rowHelperAddress)
    private val tvHelperAddressValue: TextView = activity.findViewById(R.id.tvHelperAddressValue)
    private val tvHelperAdbValue: TextView = activity.findViewById(R.id.tvHelperAdbValue)
    private val tvHelperVersionValue: TextView = activity.findViewById(R.id.tvHelperVersionValue)
    private val tvHelperUpgradeNotice: TextView = activity.findViewById(R.id.tvHelperUpgradeNotice)

    // 卡片 2：核心操作（三态渐进引导）
    private val tvHelperDeployProgress: TextView = activity.findViewById(R.id.tvHelperDeployProgress)
    private val helperStepDeploy: View = activity.findViewById(R.id.helperStepDeploy)
    private val tvHelperDeployHint: TextView = activity.findViewById(R.id.tvHelperDeployHint)
    private val btnOneClickDeploy: Button = activity.findViewById(R.id.btnOneClickDeploy)
    private val btnGoToPairStep: Button = activity.findViewById(R.id.btnGoToPairStep)

    private val helperStepPair: View = activity.findViewById(R.id.helperStepPair)
    val etHelperPairCode: EditText = activity.findViewById(R.id.etHelperPairCode)
    private val btnHelperPair: Button = activity.findViewById(R.id.btnHelperPair)
    private val btnBackToDeployStep: Button = activity.findViewById(R.id.btnBackToDeployStep)
    private val btnLaunchPluginFromPair: Button = activity.findViewById(R.id.btnLaunchPluginFromPair)

    private val helperStepConnected: View = activity.findViewById(R.id.helperStepConnected)
    private val rowDefaultChannel: View = activity.findViewById(R.id.rowDefaultChannel)
    private val swDefaultCarHelper: SwitchCompat = activity.findViewById(R.id.swDefaultCarHelper)
    private val rowOpenOverlayFromHelper: View = activity.findViewById(R.id.rowOpenOverlayFromHelper)
    private val rowEnsureAdbFromHelper: View = activity.findViewById(R.id.rowEnsureAdbFromHelper)
    private val rowDeployFromConnected: View = activity.findViewById(R.id.rowDeployFromConnected)
    private val tvConnectedDeployTitle: TextView = activity.findViewById(R.id.tvConnectedDeployTitle)
    private val tvConnectedDeploySub: TextView = activity.findViewById(R.id.tvConnectedDeploySub)
    private val tvConnectedUpgradeBadge: TextView = activity.findViewById(R.id.tvConnectedUpgradeBadge)
    private val rowLaunchFromConnected: View = activity.findViewById(R.id.rowLaunchFromConnected)
    private val btnHelperUnpair: Button = activity.findViewById(R.id.btnHelperUnpair)

    // 卡片 3：可折叠高级设置
    private val toggleHelperAdvanced: View = activity.findViewById(R.id.toggleHelperAdvanced)
    private val tvHelperAdvancedSummary: TextView = activity.findViewById(R.id.tvHelperAdvancedSummary)
    private val ivHelperAdvancedArrow: ImageView = activity.findViewById(R.id.ivHelperAdvancedArrow)
    private val layoutHelperAdvancedBody: LinearLayout = activity.findViewById(R.id.layoutHelperAdvancedBody)
    val etHelperPort: EditText = activity.findViewById(R.id.etHelperPort)
    private val tvPluginApkInfo: TextView = activity.findViewById(R.id.tvPluginApkInfo)
    private val btnPickPluginApk: Button = activity.findViewById(R.id.btnPickPluginApk)
    private val btnInstallExternalPlugin: Button = activity.findViewById(R.id.btnInstallExternalPlugin)

    private var suppressSwitchCallback = false
    private var lastAutoFocusedDeploy = false
    private var advancedExpanded = false

    fun bind(viewModel: InstallerViewModel) {
        rowHelperAddress.setOnClickListener { host.onEditCarAddressRequested() }
        btnDetailRefresh.setOnClickListener { host.onRefreshStatusRequested() }

        btnOneClickDeploy.setOnClickListener { host.onOneClickDeployRequested() }
        btnGoToPairStep.setOnClickListener {
            viewModel.setAwaitingPairingCode(true)
            etHelperPairCode.requestFocus()
        }

        btnHelperPair.setOnClickListener {
            val code = etHelperPairCode.text.toString().trim()
            if (code.length != 6 || !code.all { it.isDigit() }) {
                etHelperPairCode.error = "请输入 6 位数字配对码"
                return@setOnClickListener
            }
            host.onPairCarHelperRequested(code)
        }
        btnBackToDeployStep.setOnClickListener {
            viewModel.setAwaitingPairingCode(false)
        }
        btnLaunchPluginFromPair.setOnClickListener { host.onLaunchCarHelperRequested() }

        rowDefaultChannel.setOnClickListener {
            if (swDefaultCarHelper.isEnabled) {
                swDefaultCarHelper.isChecked = !swDefaultCarHelper.isChecked
            }
        }
        swDefaultCarHelper.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallback) {
                host.onDefaultChannelToggled(isChecked)
            }
        }
        rowOpenOverlayFromHelper.setOnClickListener { host.onOpenOverlayRequested() }
        rowEnsureAdbFromHelper.setOnClickListener { host.onEnsureAdbRequested() }
        rowDeployFromConnected.setOnClickListener { host.onOneClickDeployRequested() }
        rowLaunchFromConnected.setOnClickListener { host.onLaunchCarHelperRequested() }

        btnHelperUnpair.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("解除当前配对？")
                .setMessage("解除后需要重新输入车机屏幕上的 6 位配对码才能连接插件。")
                .setNegativeButton("取消", null)
                .setPositiveButton("解除配对") { _, _ -> host.onUnpairCarHelperRequested() }
                .show()
        }

        toggleHelperAdvanced.setOnClickListener {
            setAdvancedExpanded(!advancedExpanded)
        }
        etHelperPort.doAfterTextChanged { text ->
            val portStr = text?.toString()?.trim().orEmpty()
            tvHelperAdvancedSummary.text = "端口 $portStr · 导入外部插件包"
            host.onHelperPortChanged(portStr)
        }
        btnPickPluginApk.setOnClickListener { host.onPickExternalPluginRequested() }
        btnInstallExternalPlugin.setOnClickListener { host.onDeployExternalPluginRequested() }
    }

    fun setAdvancedExpanded(expanded: Boolean) {
        advancedExpanded = expanded
        layoutHelperAdvancedBody.visibility = if (expanded) View.VISIBLE else View.GONE
        ivHelperAdvancedArrow.rotation = if (expanded) 90f else 0f
    }

    fun isAdvancedExpanded(): Boolean = advancedExpanded

    fun render(state: InstallerUiState, isCarHelperDetailVisible: Boolean) {
        val carHost = host.currentCarHost()
        val helperPort = host.currentHelperPort()
        val pairing = state.carHelperPairing
        val status = state.carHelperStatus
        val embeddedVer = state.embeddedCarHelperMeta?.versionName
        val running = state.isRunning
        val hasCarHost = carHost.isNotBlank() && helperPort in 1..65535
        val targetMismatch = pairing != null && (!hasCarHost || !pairing.matchesTarget(carHost, helperPort))
        val effectivePaired = pairing != null && !targetMismatch

        // 1. 「更多能力」主入口卡片同步
        val entry = CarHelperUiFormatter.formatEntry(
            pairing = pairing,
            status = status,
            awaitingPair = state.awaitingPairingCode,
            targetMismatch = targetMismatch
        )
        tvHelperMenuSummary.text = entry.subtitle
        applyBadgeStyle(tvHelperMenuBadge, entry.badgeText, entry.badgeTone)

        // 2. 详情页顶部总览卡
        val overview = CarHelperUiFormatter.formatOverview(
            pairing = pairing,
            status = status,
            statusError = state.carHelperStatusError,
            carHost = carHost,
            embeddedVersion = embeddedVer,
            awaitingPair = state.awaitingPairingCode,
            targetMismatch = targetMismatch
        )
        applyBadgeStyle(tvHelperDetailBadge, overview.badgeText, overview.badgeTone)
        tvHelperAddressValue.text = overview.addressSummary
        tvHelperAddressValue.setTextColor(
            Color.parseColor(if (overview.hasAddress) "#131E32" else "#215BD7")
        )
        tvHelperAdbValue.text = overview.adbSummary
        tvHelperAdbValue.setTextColor(
            Color.parseColor(if (overview.adbReady) "#0D8A5A" else "#5C6F88")
        )
        tvHelperVersionValue.text = overview.versionSummary

        if (overview.upgradeNotice != null) {
            tvHelperUpgradeNotice.visibility = View.VISIBLE
            tvHelperUpgradeNotice.text = overview.upgradeNotice
        } else {
            tvHelperUpgradeNotice.visibility = View.GONE
        }

        // 顶栏刷新按钮（仅在车机插件详情页且已配对当前目标时展示，防切车后携带旧凭证刷新）
        btnDetailRefresh.visibility = if (isCarHelperDetailVisible && effectivePaired) View.VISIBLE else View.GONE
        btnDetailRefresh.isEnabled = hasCarHost && !running && effectivePaired
        btnDetailRefresh.alpha = if (btnDetailRefresh.isEnabled) 1f else 0.4f

        // 3. 分步进度 / 结果提示条
        val progressText = CarHelperUiFormatter.formatDeployProgress(state.pluginDeployState)
        if (progressText != null) {
            tvHelperDeployProgress.visibility = View.VISIBLE
            tvHelperDeployProgress.text = progressText
            val isError = state.pluginDeployState is PluginDeployState.Failed
            tvHelperDeployProgress.setBackgroundResource(
                if (isError) R.drawable.bg_notice_warn else R.drawable.bg_notice_soft
            )
            tvHelperDeployProgress.setTextColor(
                Color.parseColor(if (isError) "#C63636" else "#215BD7")
            )
        } else {
            tvHelperDeployProgress.visibility = View.GONE
        }

        // 4. 核心操作卡三态切换（目标变更允许先部署，也可手动进入配对）
        val showConnected = effectivePaired
        val showPair = HelperPort.showPair(showConnected, state.awaitingPairingCode)
        val showDeploy = !showConnected && !showPair

        helperStepDeploy.visibility = if (showDeploy) View.VISIBLE else View.GONE
        helperStepPair.visibility = if (showPair) View.VISIBLE else View.GONE
        helperStepConnected.visibility = if (showConnected) View.VISIBLE else View.GONE

        // 部署完成自动切到配对态时，自动把焦点放到 6 位配对码框
        val deployCompleted = state.pluginDeployState is PluginDeployState.Completed
        if (deployCompleted && showPair && !lastAutoFocusedDeploy && isCarHelperDetailVisible) {
            lastAutoFocusedDeploy = true
            etHelperPairCode.requestFocus()
        } else if (!deployCompleted) {
            lastAutoFocusedDeploy = false
        }

        // State 1: 一键部署引导
        tvHelperDeployHint.text = CarHelperUiFormatter.formatDeployHint(embeddedVer)
        btnOneClickDeploy.text = overview.deployButtonLabel
        btnOneClickDeploy.isEnabled = hasCarHost && !running && state.embeddedCarHelperMeta != null
        btnGoToPairStep.isEnabled = !running

        // State 2: 配对连接
        etHelperPairCode.isEnabled = !running
        btnHelperPair.isEnabled = hasCarHost && !running
        btnBackToDeployStep.isEnabled = !running
        btnLaunchPluginFromPair.isEnabled = hasCarHost && !running

        // State 3: 已连接快捷操作
        suppressSwitchCallback = true
        swDefaultCarHelper.isChecked = host.currentMode() == ConnectionMode.CAR_HELPER
        swDefaultCarHelper.isEnabled = !running
        suppressSwitchCallback = false

        rowOpenOverlayFromHelper.isEnabled = hasCarHost && !running
        rowEnsureAdbFromHelper.isEnabled = hasCarHost && !running
        rowDeployFromConnected.isEnabled = hasCarHost && !running && state.embeddedCarHelperMeta != null
        rowLaunchFromConnected.isEnabled = hasCarHost && !running
        btnHelperUnpair.isEnabled = !running

        val canUpgrade = CarHelperUiFormatter.shouldOfferUpgrade(embeddedVer, status?.pluginVersion)
        tvConnectedDeployTitle.text = overview.deployButtonLabel
        tvConnectedDeploySub.text = if (canUpgrade) {
            "内置 v$embeddedVer 比车机当前版本更新，点此一键升级"
        } else {
            val verLabel = embeddedVer?.let { "v$it" } ?: "内置版"
            "重新推送内置 L6Helper（$verLabel）到车机"
        }
        tvConnectedUpgradeBadge.visibility = if (canUpgrade) View.VISIBLE else View.GONE

        // 5. 高级设置区
        etHelperPort.isEnabled = !running
        tvPluginApkInfo.text = state.pluginApkValidationText
        btnPickPluginApk.isEnabled = !running
        val hasExternal = state.selectedPluginApkUri != null && state.selectedPluginApkMeta != null
        btnInstallExternalPlugin.visibility = if (hasExternal) View.VISIBLE else View.GONE
        btnInstallExternalPlugin.isEnabled = hasCarHost && !running && hasExternal
    }

    private fun applyBadgeStyle(view: TextView, text: String, tone: CarHelperBadgeTone) {
        view.text = text
        when (tone) {
            CarHelperBadgeTone.CONNECTED -> {
                view.setBackgroundResource(R.drawable.bg_pill_connected)
                view.setTextColor(Color.parseColor("#0D8A5A"))
            }
            CarHelperBadgeTone.PAIRED -> {
                view.setBackgroundResource(R.drawable.bg_pill_paired)
                view.setTextColor(Color.parseColor("#215BD7"))
            }
            CarHelperBadgeTone.PENDING_PAIR -> {
                view.setBackgroundResource(R.drawable.bg_pill_pending)
                view.setTextColor(Color.parseColor("#C26B00"))
            }
            CarHelperBadgeTone.UNDEPLOYED -> {
                view.setBackgroundResource(R.drawable.bg_pill_neutral)
                view.setTextColor(Color.parseColor("#60718B"))
            }
        }
    }
}
