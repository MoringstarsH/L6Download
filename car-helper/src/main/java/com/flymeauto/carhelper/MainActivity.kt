package com.flymeauto.carhelper

import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.doAfterTextChanged
import com.flymeauto.carhelper.adb.AdbKeysState
import com.flymeauto.carhelper.adb.RootServiceState
import com.flymeauto.carhelper.server.CarAppInfo
import com.flymeauto.carhelper.service.CarHelperRuntime
import com.flymeauto.carhelper.service.CarHelperService
import com.flymeauto.carhelper.service.CarHelperUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 吉利银河 L6 车机端本地控制界面（适配 1440x1920 竖屏）：
 * - 状态总览卡片（RootService ::1:23 自举、本机无线 ADB Shell、局域网 IP:端口、6 位配对码）；
 * - 一键初始化 / 重连本机 ADB Shell、刷新配对码、一键撤销已配对设备、配置端口与开机自启；
 * - 车机本地「应用悬浮窗权限」管理列表（实时开关 + 回读校验状态）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var runtime: CarHelperRuntime
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var tvRootStatus: TextView
    private lateinit var tvAdbStatus: TextView
    private lateinit var tvAdbMeta: TextView
    private lateinit var tvAdbError: TextView
    private lateinit var tvLanInfo: TextView
    private lateinit var tvPairingCode: TextView
    private lateinit var tvPairingMeta: TextView
    private lateinit var btnEnsureAdb: Button
    private lateinit var btnRefreshCode: Button
    private lateinit var btnRevokeAll: Button
    private lateinit var btnConfigPort: Button
    private lateinit var swBootAutoStart: SwitchCompat
    private lateinit var etAppFilter: EditText
    private lateinit var btnRefreshApps: Button
    private lateinit var layoutAppList: LinearLayout
    private lateinit var tvAppSummary: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    private var currentApps: List<CarAppInfo> = emptyList()
    private var suppressBootSwitch = false
    private var lastLogVersion: Long = -1L
    private var countdownJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_car_helper)
        findViewById<android.widget.TextView>(R.id.versionLabel).text = "银河 L6 专属 · 本机无线 ADB Shell + 局域网受控联动（v${BuildConfig.VERSION_NAME}）"

        runtime = CarHelperRuntime.getInstance(this)
        CarHelperService.start(this)

        tvRootStatus = findViewById(R.id.tvRootStatus)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        tvAdbMeta = findViewById(R.id.tvAdbMeta)
        tvAdbError = findViewById(R.id.tvAdbError)
        tvLanInfo = findViewById(R.id.tvLanInfo)
        tvPairingCode = findViewById(R.id.tvPairingCode)
        tvPairingMeta = findViewById(R.id.tvPairingMeta)
        btnEnsureAdb = findViewById(R.id.btnEnsureAdb)
        btnRefreshCode = findViewById(R.id.btnRefreshCode)
        btnRevokeAll = findViewById(R.id.btnRevokeAll)
        btnConfigPort = findViewById(R.id.btnConfigPort)
        swBootAutoStart = findViewById(R.id.swBootAutoStart)
        etAppFilter = findViewById(R.id.etAppFilter)
        btnRefreshApps = findViewById(R.id.btnRefreshApps)
        layoutAppList = findViewById(R.id.layoutAppList)
        tvAppSummary = findViewById(R.id.tvAppSummary)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        btnEnsureAdb.setOnClickListener { runtime.ensureAdbShellAsync() }
        btnRefreshCode.setOnClickListener { runtime.refreshPairingCode() }
        btnRevokeAll.setOnClickListener { confirmRevokeAll() }
        btnConfigPort.setOnClickListener { showPortConfigDialog() }
        btnRefreshApps.setOnClickListener { runtime.refreshAppsAsync() }
        etAppFilter.doAfterTextChanged { renderAppList(currentApps, it?.toString().orEmpty()) }

        swBootAutoStart.setOnCheckedChangeListener { _, checked ->
            if (!suppressBootSwitch) {
                runtime.setBootAutoStartEnabled(checked)
            }
        }

        uiScope.launch {
            runtime.uiState.collectLatest { st -> renderState(st) }
        }
    }

    override fun onStart() {
        super.onStart()
        runtime.refreshUiSnapshot()
        countdownJob?.cancel()
        countdownJob = uiScope.launch {
            while (isActive) {
                delay(1_000L)
                runtime.refreshUiSnapshot()
            }
        }
    }

    override fun onStop() {
        countdownJob?.cancel()
        countdownJob = null
        super.onStop()
    }

    private fun renderState(st: CarHelperUiState) {
        val adb = st.adbStatus
        tvRootStatus.text = when (adb.rootServiceState) {
            RootServiceState.CONNECTED -> "● RootService 已连接 (::1:23 自举 · UID ${adb.rootServiceUid ?: 0})"
            RootServiceState.DISCONNECTED -> "○ RootService 未启动（点击下方按钮自举）"
            RootServiceState.ERROR -> "✕ RootService 异常"
        }
        tvRootStatus.setTextColor(
            Color.parseColor(
                when (adb.rootServiceState) {
                    RootServiceState.CONNECTED -> "#15803D"
                    RootServiceState.DISCONNECTED -> "#475569"
                    RootServiceState.ERROR -> "#B91C1C"
                }
            )
        )

        val portText = adb.tlsPort?.let { "127.0.0.1:$it (TLS)" } ?: "未发现 TLS 端口"
        val uidText = adb.adbShellUid?.let { "uid=$it" } ?: "uid=未知"
        tvAdbStatus.text = if (adb.adbConnected) {
            "● 本机无线 ADB Shell 已就绪 · $portText · $uidText"
        } else {
            "○ 本机无线 ADB Shell：${adb.stage} · $portText"
        }
        tvAdbStatus.setTextColor(
            Color.parseColor(if (adb.adbConnected) "#0F766E" else "#B45309")
        )

        val keyBadge = if (adb.hasPersistentKey) "持久 RSA-2048 密钥" else "待生成密钥"
        val keysBadge = when (adb.adbKeysState) {
            AdbKeysState.INJECTED -> "已注入 adb_keys"
            AdbKeysState.PENDING -> "待检测 adb_keys"
            AdbKeysState.FAILED -> "adb_keys 注入失败"
        }
        tvAdbMeta.text = "$keyBadge  ·  $keysBadge"

        val error = st.localError ?: adb.lastError
        if (!error.isNullOrBlank()) {
            tvAdbError.visibility = View.VISIBLE
            tvAdbError.text = "最近错误：$error"
        } else {
            tvAdbError.visibility = View.GONE
        }

        val lanList = if (st.lanAddresses.isEmpty()) {
            "暂未检测到局域网 IP（请连接手机热点或 Wi-Fi）"
        } else {
            st.lanAddresses.joinToString("\n") { ip ->
                val formatted = if (ip.contains(":")) "[$ip]" else ip
                "http://$formatted:${st.serverPort}"
            }
        }
        val srvLabel = if (st.serverRunning) "局域网服务运行中 (端口 ${st.serverPort})" else "局域网服务已停止"
        tvLanInfo.text = "$srvLabel\n$lanList"

        tvPairingCode.text = st.pairingCode.code
        tvPairingMeta.text = "有效期剩余 ${st.pairingCode.remainingSeconds} 秒  ·  已配对手机 ${st.pairedCount} 台（仅限局域网 + Bearer 鉴权）"

        btnEnsureAdb.isEnabled = !st.busy
        btnRefreshApps.isEnabled = !st.busy

        suppressBootSwitch = true
        swBootAutoStart.isChecked = st.bootAutoStart
        suppressBootSwitch = false

        if (st.apps != currentApps) {
            currentApps = st.apps
            renderAppList(st.apps, etAppFilter.text?.toString().orEmpty())
        }

        if (st.logVersion != lastLogVersion) {
            lastLogVersion = st.logVersion
            tvLog.text = st.logText.ifBlank { "等待服务初始化..." }
        }
    }

    private fun renderAppList(apps: List<CarAppInfo>, query: String) {
        layoutAppList.removeAllViews()
        val term = query.trim()
        val filtered = if (term.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.label.contains(term, ignoreCase = true) ||
                    it.packageName.contains(term, ignoreCase = true)
            }
        }
        tvAppSummary.text = "用户 0 第三方应用：共 ${apps.size} 个（当前显示 ${filtered.size} 个，仅单包生效并回读校验）"

        if (filtered.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (apps.isEmpty()) "点击「刷新列表」加载车机第三方应用" else "无匹配应用"
                textSize = 15f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(12, 24, 12, 24)
            }
            layoutAppList.addView(empty)
            return
        }

        val inflater = LayoutInflater.from(this)
        for (app in filtered) {
            val row = inflater.inflate(R.layout.item_car_app, layoutAppList, false)
            val tvName = row.findViewById<TextView>(R.id.tvAppName)
            val tvPkg = row.findViewById<TextView>(R.id.tvAppPkg)
            val tvMode = row.findViewById<TextView>(R.id.tvOverlayMode)
            val sw = row.findViewById<SwitchCompat>(R.id.swOverlay)

            tvName.text = "${app.label}  (v${app.versionName})"
            tvPkg.text = "${app.packageName}  ·  UID ${app.uid}"
            val isAllowed = app.overlayMode == "allow"
            val declTag = if (app.declaresOverlay) "已声明悬浮窗" else "未声明悬浮窗"
            tvMode.text = "$declTag  ·  当前状态: ${app.overlayMode}"
            tvMode.setTextColor(
                Color.parseColor(if (isAllowed) "#15803D" else "#475569")
            )

            sw.isChecked = isAllowed
            sw.setOnCheckedChangeListener { buttonView, isChecked ->
                buttonView.isEnabled = false
                runtime.setOverlayAsync(app.packageName, isChecked) { outcome ->
                    runOnUiThread {
                        buttonView.isEnabled = true
                        if (!outcome.ok) {
                            AlertDialog.Builder(this)
                                .setTitle("悬浮窗设置未生效")
                                .setMessage("${app.packageName}\n${outcome.message}")
                                .setPositiveButton("确定", null)
                                .show()
                        }
                    }
                }
            }
            layoutAppList.addView(row)
        }
    }

    private fun confirmRevokeAll() {
        AlertDialog.Builder(this)
            .setTitle("撤销所有已配对手机？")
            .setMessage("撤销后，所有已绑定的手机端 L6Download 需要重新输入车机 6 位配对码才能连接。")
            .setNegativeButton("取消", null)
            .setPositiveButton("一键撤销") { _, _ ->
                if (!runtime.revokeAllPairedDevices()) {
                    AlertDialog.Builder(this)
                        .setTitle("撤销配对失败")
                        .setMessage("配对凭证写盘失败，原有已配对设备仍然有效，请检查车机存储状态后重试。")
                        .setNegativeButton("关闭", null)
                        .setPositiveButton("重试") { _, _ -> confirmRevokeAll() }
                        .show()
                }
            }
            .show()
    }

    private fun showPortConfigDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(runtime.getConfiguredPort().toString())
            hint = "默认 18623（1024-65535）"
        }
        AlertDialog.Builder(this)
            .setTitle("配置局域网 API 端口")
            .setMessage("修改后将立即重启本机局域网服务（手机端需同步端口）。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存并重启") { _, _ ->
                val port = input.text.toString().trim().toIntOrNull()
                if (port != null && port in 1024..65535) {
                    runtime.setConfiguredPort(port)
                }
            }
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }
}
