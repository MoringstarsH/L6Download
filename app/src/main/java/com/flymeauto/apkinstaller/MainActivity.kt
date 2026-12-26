package com.flymeauto.apkinstaller

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: LinearLayout
    private lateinit var mainHeader: View
    private lateinit var detailHeader: View
    private lateinit var detailHeaderDivider: View
    private lateinit var detailTitle: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rbCarHelper: RadioButton
    private lateinit var rbAdb: RadioButton
    private lateinit var rbTelnet: RadioButton
    private lateinit var layoutCarHelperHint: LinearLayout
    private lateinit var layoutCarPortGroup: LinearLayout
    private lateinit var tvCarHelperHint: TextView
    private lateinit var btnOpenHelperFromOptions: Button
    private lateinit var tvMoreCarTargetSummary: TextView
    private lateinit var tvToolTargetHost: TextView
    private lateinit var btnSwitchOverlayToHelper: Button
    private lateinit var etCarIp: EditText
    private lateinit var etCarPort: EditText
    private lateinit var btnScanHotspot: Button
    private lateinit var btnTestConn: Button
    private lateinit var layoutTelnetHttp: LinearLayout
    private lateinit var tvAdbStatus: TextView
    private lateinit var btnQueryAdb: Button
    private lateinit var btnEnableAdb: Button
    private lateinit var btnDisableAdb: Button
    private lateinit var etPhoneIp: EditText
    private lateinit var etHttpPort: EditText
    private lateinit var btnRefreshIp: Button
    private lateinit var btnPickApk: Button
    private lateinit var tvSelectedFile: TextView
    private lateinit var grantAllRow: View
    private lateinit var swGrantAllPermissions: SwitchCompat
    private lateinit var tvGrantAllSummary: TextView
    private lateinit var etUserId: EditText
    private lateinit var cbCleanup: CheckBox
    private lateinit var btnInstall: Button
    private lateinit var btnClearLog: Button
    private lateinit var scrollLog: ScrollView
    private lateinit var tvLog: TextView

    private lateinit var viewModel: InstallerViewModel
    private lateinit var carHelperController: CarHelperDetailController
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var suppressPhoneIpWatcher = false
    private var suppressGrantAllSwitch = false
    private var phoneIpManuallyEdited = false
    private var lastRenderedLog: String = ""
    private var activeDialog: AlertDialog? = null

    private enum class Tool { MENU, CAR_HELPER, OVERLAY, ADB }
    private var tool = Tool.MENU
    private var editingAddress = false
    private var showingHistory = false
    private var navigateToTool: ((Tool) -> Unit)? = null

    private val pickApkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val (name, size) = queryFileMeta(uri)
        viewModel.inspectSelectedApk(uri, name, size)
        viewModel.coordinator.appendLog("[文件] 已选择: $name (${formatSize(size)})")
        if (!name.lowercase().endsWith(".apk")) {
            viewModel.coordinator.appendLog("[提示] 所选文件名未以 .apk 结尾，请确认是否为有效安装包。")
        }
    }

    private val pickPluginApkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val (name, size) = queryFileMeta(uri)
        viewModel.inspectAndSelectPluginApk(uri, name, size)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<android.widget.TextView>(R.id.versionLabel).text = "L6Download ${BuildConfig.VERSION_NAME}"

        viewModel = ViewModelProvider(this)[InstallerViewModel::class.java]

        rootContainer = findViewById(R.id.rootContainer)
        mainHeader = findViewById(R.id.mainHeader)
        detailHeader = findViewById(R.id.detailHeader)
        detailHeaderDivider = findViewById(R.id.detailHeaderDivider)
        detailTitle = findViewById(R.id.detailTitle)
        rgMode = findViewById(R.id.rgMode)
        rbCarHelper = findViewById(R.id.rbCarHelper)
        rbAdb = findViewById(R.id.rbAdb)
        rbTelnet = findViewById(R.id.rbTelnet)
        layoutCarHelperHint = findViewById(R.id.layoutCarHelperHint)
        layoutCarPortGroup = findViewById(R.id.layoutCarPortGroup)
        tvCarHelperHint = findViewById(R.id.tvCarHelperHint)
        btnOpenHelperFromOptions = findViewById(R.id.btnOpenHelperFromOptions)
        tvMoreCarTargetSummary = findViewById(R.id.tvMoreCarTargetSummary)
        tvToolTargetHost = findViewById(R.id.tvToolTargetHost)
        btnSwitchOverlayToHelper = findViewById(R.id.btnSwitchOverlayToHelper)
        etCarIp = findViewById(R.id.etCarIp)
        etCarPort = findViewById(R.id.etCarPort)
        btnScanHotspot = findViewById(R.id.btnScanHotspot)
        btnTestConn = findViewById(R.id.btnTestConn)
        layoutTelnetHttp = findViewById(R.id.layoutTelnetHttp)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        btnQueryAdb = findViewById(R.id.btnQueryAdb)
        btnEnableAdb = findViewById(R.id.btnEnableAdb)
        btnDisableAdb = findViewById(R.id.btnDisableAdb)
        etPhoneIp = findViewById(R.id.etPhoneIp)
        etHttpPort = findViewById(R.id.etHttpPort)
        btnRefreshIp = findViewById(R.id.btnRefreshIp)
        btnPickApk = findViewById(R.id.btnPickApk)
        tvSelectedFile = findViewById(R.id.tvSelectedFile)
        grantAllRow = findViewById(R.id.grantAllRow)
        swGrantAllPermissions = findViewById(R.id.swGrantAllPermissions)
        tvGrantAllSummary = findViewById(R.id.tvGrantAllSummary)
        etUserId = findViewById(R.id.etUserId)
        cbCleanup = findViewById(R.id.cbCleanup)
        btnInstall = findViewById(R.id.btnInstall)
        btnClearLog = findViewById(R.id.btnClearLog)
        scrollLog = findViewById(R.id.scrollLog)
        tvLog = findViewById(R.id.tvLog)

        carHelperController = CarHelperDetailController(
            activity = this,
            host = object : CarHelperDetailHost(helperPortReader) {
                override fun currentCarHost(): String = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
                override fun currentMode(): ConnectionMode = selectedMode()
                override fun onEditCarAddressRequested() = openCarAddressEditorOnHome()
                override fun onOneClickDeployRequested() = startOneClickDeployCarHelper(useExternal = false)
                override fun onDeployExternalPluginRequested() = startOneClickDeployCarHelper(useExternal = true)
                override fun onPickExternalPluginRequested() {
                    pickPluginApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
                }
                override fun onLaunchCarHelperRequested() = startLaunchCarHelper()
                override fun onPairCarHelperRequested(code: String) = startPairCarHelper(code)
                override fun onUnpairCarHelperRequested() {
                    viewModel.unpairCarHelper()
                    if (rbCarHelper.isChecked) {
                        rbTelnet.isChecked = true
                    }
                    savePrefs()
                }
                override fun onRefreshStatusRequested() = startQueryCarHelperStatus()
                override fun onEnsureAdbRequested() = startEnsureCarHelperAdbShell()
                override fun onDefaultChannelToggled(useCarHelper: Boolean) {
                    if (useCarHelper) {
                        val helperPort = currentHelperPort()
                        rbCarHelper.isChecked = true
                        etCarPort.setText(helperPort.toString())
                    } else {
                        rbTelnet.isChecked = true
                        etCarPort.setText("23")
                    }
                    savePrefs()
                    updateChannel()
                }
                override fun onOpenOverlayRequested() {
                    if (viewModel.uiState.value.carHelperPairing != null && !rbCarHelper.isChecked) {
                        rbCarHelper.isChecked = true
                        etCarPort.setText(currentHelperPort().toString())
                        savePrefs()
                    }
                    navigateToTool?.invoke(Tool.OVERLAY)
                }
                override fun onHelperPortChanged(portText: String) {
                    updateChannel()
                    if (rbCarHelper.isChecked) {
                        val parsed = portText.toIntOrNull()?.takeIf { it in 1..65535 }
                        if (parsed != null) {
                            etCarPort.setText(parsed.toString())
                        }
                    }
                }
            }
        )
        carHelperController.bind(viewModel)

        restorePrefs()
        setupPages(savedInstanceState)
        if (savedInstanceState == null && etPhoneIp.text.toString().isBlank()) {
            refreshLocalIp(silent = true, preferredIface = viewModel.uiState.value.selectedTargetIface, forceAuto = false)
        }

        etPhoneIp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressPhoneIpWatcher) {
                    phoneIpManuallyEdited = !s.isNullOrBlank()
                }
            }
        })

        etCarIp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val current = LocalApkHttpServer.normalizeHost(s?.toString().orEmpty())
                val trackedIp = viewModel.uiState.value.selectedTargetIp
                if (trackedIp != null && current != trackedIp) {
                    viewModel.coordinator.updateSelectedTargetIface(null, null)
                }
            }
        })

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            updateChannel()
            val currentPort = etCarPort.text.toString().trim()
            val isDefaultPort = currentPort.isEmpty() || currentPort == "23" || currentPort == "5555" ||
                currentPort == CarHelperStore.DEFAULT_PORT.toString() ||
                currentPort == currentHelperPort().toString()
            when (checkedId) {
                R.id.rbCarHelper -> {
                    layoutTelnetHttp.visibility = View.GONE
                    layoutCarPortGroup.visibility = View.GONE
                    layoutCarHelperHint.visibility = View.VISIBLE
                    if (isDefaultPort) {
                        etCarPort.setText(currentHelperPort().toString())
                    }
                }
                R.id.rbAdb -> {
                    layoutTelnetHttp.visibility = View.GONE
                    layoutCarPortGroup.visibility = View.VISIBLE
                    layoutCarHelperHint.visibility = View.GONE
                    if (isDefaultPort) {
                        etCarPort.setText("5555")
                    }
                }
                else -> {
                    layoutTelnetHttp.visibility = View.VISIBLE
                    layoutCarPortGroup.visibility = View.VISIBLE
                    layoutCarHelperHint.visibility = View.GONE
                    if (isDefaultPort) {
                        etCarPort.setText("23")
                    }
                    if (!phoneIpManuallyEdited) {
                        refreshLocalIp(silent = true, preferredIface = viewModel.uiState.value.selectedTargetIface, forceAuto = false)
                    }
                }
            }
        }

        btnScanHotspot.setOnClickListener { startScanHotspot() }
        btnScanHotspot.setOnLongClickListener {
            showLocalAdbSetupDialog()
            true
        }
        btnTestConn.setOnClickListener { startTestConnection() }
        btnQueryAdb.setOnClickListener { startAdbControlAction("query") }
        btnEnableAdb.setOnClickListener { confirmAdbControl(true) }
        btnDisableAdb.setOnClickListener { confirmAdbControl(false) }
        btnRefreshIp.setOnClickListener {
            phoneIpManuallyEdited = false
            refreshLocalIp(silent = false, preferredIface = viewModel.uiState.value.selectedTargetIface, forceAuto = true)
        }

        btnPickApk.setOnClickListener {
            pickApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
        }

        grantAllRow.setOnClickListener {
            if (swGrantAllPermissions.isEnabled) {
                swGrantAllPermissions.isChecked = !swGrantAllPermissions.isChecked
            }
        }
        swGrantAllPermissions.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressGrantAllSwitch) {
                viewModel.setGrantAllPermissions(isChecked)
            }
        }

        btnSwitchOverlayToHelper.setOnClickListener {
            rbCarHelper.isChecked = true
            etCarPort.setText(currentHelperPort().toString())
            savePrefs()
            updateChannel()
        }

        btnClearLog.setOnClickListener {
            viewModel.coordinator.clearLog()
        }

        btnInstall.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isRunning) {
                if (state.canCancel) {
                    viewModel.cancelActiveTask()
                }
            } else {
                when {
                    etCarIp.text.isNullOrBlank() -> openCarAddressEditorOnHome()
                    state.apkInspectionState is ApkInspectionState.Inspecting -> {
                        viewModel.coordinator.appendLog("[提示] 正在解析所选 APK 权限清单与快照，请稍候完成后再安装。")
                    }
                    state.selectedApkUri == null -> btnPickApk.performClick()
                    else -> startInstall()
                }
            }
        }

        viewModel.ensureStartupBanner()
        observeViewModelState()
    }

    private val helperPortReader = HelperPort { carHelperController.etHelperPort.text.toString() }
    private fun currentHelperPort() = helperPortReader.currentHelperPort()

    private fun validHelperPort(): Boolean {
        if (currentHelperPort() != 0) return true
        carHelperController.etHelperPort.error = "请输入 1–65535 的端口"
        return false
    }

    private fun selectedMode(): ConnectionMode = when {
        rbCarHelper.isChecked -> ConnectionMode.CAR_HELPER
        rbAdb.isChecked -> ConnectionMode.ADB
        else -> ConnectionMode.TELNET_HTTP
    }

    private fun defaultPortFor(mode: ConnectionMode): Int = when (mode) {
        ConnectionMode.CAR_HELPER -> currentHelperPort()
        ConnectionMode.ADB -> 5555
        ConnectionMode.TELNET_HTTP -> 23
    }

    private fun openCarAddressEditorOnHome() {
        editingAddress = true
        showingHistory = false
        findViewById<RadioGroup>(R.id.pages).check(R.id.tabInstall)
        findViewById<View>(R.id.connection).visibility = View.VISIBLE
        etCarIp.requestFocus()
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.mainScroll)
        scroll.post { scroll.smoothScrollTo(0, 0) }
    }

    private fun setupPages(saved: Bundle?) {
        val pages = findViewById<RadioGroup>(R.id.pages)
        val options = findViewById<View>(R.id.options)
        val toggle = findViewById<View>(R.id.toggleOptions)
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.mainScroll)
        val connection = findViewById<View>(R.id.connection)
        val history = findViewById<View>(R.id.historyPanel)
        val hero = findViewById<View>(R.id.hero)
        val toolsCancel = findViewById<Button>(R.id.cancelTask)

        hero.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val density = resources.displayMetrics.density
            val height = ((right - left) * 0.62f).coerceIn(202 * density, 238 * density)
            val required = maxOf(height, v.findViewById<View>(R.id.heroContent).measuredHeight.toFloat()).toInt()
            if (required != v.layoutParams.height) v.layoutParams = v.layoutParams.apply { this.height = required }
        }

        fun expanded(show: Boolean) {
            options.visibility = if (show) View.VISIBLE else View.GONE
            findViewById<View>(R.id.optionArrow).rotation = if (show) 90f else 0f
            if (show) scroll.post { scroll.smoothScrollTo(0, findViewById<View>(R.id.installPage).top + toggle.top) }
        }
        expanded(saved?.getBoolean("expanded") == true)
        carHelperController.setAdvancedExpanded(saved?.getBoolean("helperAdvanced") == true)
        toggle.setOnClickListener { expanded(options.visibility != View.VISIBLE) }

        val back = findViewById<View>(R.id.toolBack)
        val target = findViewById<View>(R.id.toolTarget)
        editingAddress = saved?.getBoolean("editing") == true
        showingHistory = saved?.getBoolean("history") == true

        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { back.performClick() }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        fun display() {
            val more = pagesOnMore()
            val home = !more && !showingHistory
            val detail = more && tool != Tool.MENU && !showingHistory
            val inSubScreen = detail || showingHistory

            fun View.show(visible: Boolean) {
                visibility = if (visible) View.VISIBLE else View.GONE
            }

            backCallback.isEnabled = inSubScreen
            mainHeader.show(!inSubScreen)
            detailHeader.show(inSubScreen)
            detailHeaderDivider.show(inSubScreen)
            btnClearLog.show(showingHistory)

            val surfaceColor = if (detail || (more && tool == Tool.MENU && !showingHistory)) {
                Color.parseColor("#F5F7FA")
            } else {
                Color.WHITE
            }
            rootContainer.setBackgroundColor(surfaceColor)

            if (inSubScreen) {
                detailTitle.text = when {
                    showingHistory -> "操作记录"
                    tool == Tool.CAR_HELPER -> "车机插件"
                    tool == Tool.OVERLAY -> "悬浮窗权限"
                    tool == Tool.ADB -> "车机 ADB"
                    else -> ""
                }
            }

            history.show(showingHistory)
            toolsCancel.show((detail || more) && !showingHistory && viewModel.uiState.value.isRunning)
            hero.show(home)
            findViewById<View>(R.id.installPage).show(home)
            findViewById<View>(R.id.installFooter).show(home)
            connection.show(home && editingAddress)
            findViewById<View>(R.id.morePage).show(more && !showingHistory)
            findViewById<View>(R.id.toolMenu).show(tool == Tool.MENU)
            target.show(detail && tool != Tool.CAR_HELPER)
            findViewById<View>(R.id.carHelperPanel).show(tool == Tool.CAR_HELPER)
            findViewById<View>(R.id.overlayPanel).show(tool == Tool.OVERLAY)
            findViewById<View>(R.id.layoutAdbControl).show(tool == Tool.ADB)

            findViewById<RadioButton>(R.id.tabInstall).textSize = if (more) 16f else 22f
            findViewById<RadioButton>(R.id.tabMore).textSize = if (more) 22f else 16f

            carHelperController.render(
                state = viewModel.uiState.value,
                isCarHelperDetailVisible = detail && tool == Tool.CAR_HELPER
            )
            scroll.scrollTo(0, 0)
            if (showingHistory) scrollLog.post(scrollDownRunnable)
        }

        fun navigate(destination: Tool) {
            tool = destination
            showingHistory = false
            display()
        }
        navigateToTool = ::navigate

        back.setOnClickListener {
            if (showingHistory) {
                showingHistory = false
                display()
            } else {
                navigate(Tool.MENU)
            }
        }
        findViewById<View>(R.id.history).setOnClickListener {
            showingHistory = !showingHistory
            display()
        }
        findViewById<View>(R.id.openHistory).setOnClickListener {
            showingHistory = true
            display()
        }
        findViewById<View>(R.id.openCarHelper).setOnClickListener { navigate(Tool.CAR_HELPER) }
        btnOpenHelperFromOptions.setOnClickListener {
            pages.check(R.id.tabMore)
            navigate(Tool.CAR_HELPER)
        }
        findViewById<View>(R.id.openOverlay).setOnClickListener { navigate(Tool.OVERLAY) }
        findViewById<View>(R.id.openAdb).setOnClickListener { navigate(Tool.ADB) }
        findViewById<View>(R.id.openTargetCar).setOnClickListener { openCarAddressEditorOnHome() }
        hero.setOnClickListener {
            editingAddress = !editingAddress
            connection.visibility = if (editingAddress) View.VISIBLE else View.GONE
            if (editingAddress) scroll.post { scroll.smoothScrollTo(0, connection.top / 2) }
        }
        target.setOnClickListener { openCarAddressEditorOnHome() }
        findViewById<View>(R.id.fileRow).setOnClickListener { btnPickApk.performClick() }

        pages.check(if (saved?.getBoolean("more") == true) R.id.tabMore else R.id.tabInstall)
        tool = Tool.values().firstOrNull { it.name == saved?.getString("tool") } ?: Tool.MENU
        pages.setOnCheckedChangeListener { _, _ -> navigate(Tool.MENU) }
        findViewById<View>(R.id.tabMore).setOnClickListener { navigate(Tool.MENU) }
        findViewById<View>(R.id.tabInstall).setOnClickListener { navigate(Tool.MENU) }
        display()

        etCarPort.doAfterTextChanged { updateChannel() }
        etCarIp.doAfterTextChanged { updateChannel() }
        etPhoneIp.doAfterTextChanged { updateOptions() }
        cbCleanup.setOnCheckedChangeListener { _, _ -> updateOptions() }
        updateOptions()
        updateChannel()

        findViewById<View>(R.id.btnLocal).setOnClickListener { showLocalAdbSetupDialog() }
        findViewById<Button>(R.id.cancelTask).setOnClickListener { viewModel.cancelActiveTask() }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            val host = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
            val mode = selectedMode()
            val portText = etCarPort.text.toString().trim()
            val port = if (portText.isEmpty() || mode == ConnectionMode.CAR_HELPER) {
                defaultPortFor(mode)
            } else {
                portText.toIntOrNull()
            }
            when {
                host.isBlank() -> {
                    findViewById<TextView>(R.id.overlayResult).text = "请先前往首页选择车机地址"
                }
                port == null || port !in 1..65535 -> {
                    findViewById<TextView>(R.id.overlayResult).text = "车机端口无效，请检查安装选项中的端口设置"
                }
                else -> {
                    savePrefs()
                    viewModel.overlay.load(OverlayTarget(mode, host, port))
                }
            }
        }

        uiScope.launch {
            viewModel.overlay.screen.collectLatest { screen ->
                val result = findViewById<TextView>(R.id.overlayResult)
                when (screen) {
                    OverlayScreen.Idle -> result.text = "仅处理用户 0，不会重启应用。"
                    is OverlayScreen.Message -> result.text = screen.text
                    is OverlayScreen.Apps -> {
                        result.text = "已读取 ${screen.items.size} 个应用"
                        showAppPicker(screen)
                    }
                    is OverlayScreen.CarHelperApps -> {
                        result.text = "已读取 ${screen.items.size} 个第三方应用"
                        showCarHelperAppPicker(screen)
                    }
                    is OverlayScreen.Confirm -> {
                        result.text = "${screen.snapshot.app.name} · 当前 ${screen.snapshot.mode}"
                        showGrantDialog(screen)
                    }
                }
            }
        }
    }

    private fun pagesOnMore() = findViewById<RadioButton>(R.id.tabMore).isChecked

    private fun isCarHelperDetailVisible(): Boolean =
        pagesOnMore() && !showingHistory && tool == Tool.CAR_HELPER

    private fun updateOptions() {
        val address = if (phoneIpManuallyEdited) "手动地址" else "自动匹配地址"
        val transport = when (selectedMode()) {
            ConnectionMode.CAR_HELPER -> "车机插件"
            ConnectionMode.ADB -> "无线 ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet · $address"
        }
        val cleanup = if (cbCleanup.isChecked) "安装后清理" else "保留临时文件"
        findViewById<TextView>(R.id.optionSummary).text = "$transport · $cleanup"
    }

    private fun updateChannel() {
        val state = viewModel.uiState.value
        val host = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        tvToolTargetHost.text = if (host.isBlank()) "前往首页选择车机" else host
        tvMoreCarTargetSummary.text = if (host.isBlank()) "尚未设置车机地址" else host

        val ready = host.isNotBlank() && !state.isRunning
        findViewById<Button>(R.id.btnOverlay).isEnabled = ready
        btnQueryAdb.isEnabled = ready
        btnEnableAdb.isEnabled = ready
        btnDisableAdb.isEnabled = ready

        val port = etCarPort.text.toString().trim().toIntOrNull()
        val mode = selectedMode()
        val channel = when (mode) {
            ConnectionMode.CAR_HELPER -> "车机插件"
            ConnectionMode.ADB -> "无线 ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet"
        }
        val effectivePort = if (mode == ConnectionMode.CAR_HELPER) currentHelperPort() else port ?: defaultPortFor(mode)

        findViewById<TextView>(R.id.overlayChannel).text = when (mode) {
            ConnectionMode.CAR_HELPER ->
                "通过车机插件实时读取第三方应用与悬浮窗状态，一键开关并校验结果。"
            ConnectionMode.ADB ->
                "通过车机无线 ADB（端口 $effectivePort）读取应用列表并授权悬浮窗。"
            ConnectionMode.TELNET_HTTP ->
                "通过车机 Telnet（端口 $effectivePort）读取应用列表并授权悬浮窗。"
        }
        btnSwitchOverlayToHelper.visibility =
            if (state.carHelperPairing != null && mode != ConnectionMode.CAR_HELPER) View.VISIBLE else View.GONE

        val targetMismatch = state.carHelperPairing != null && host.isNotBlank() &&
            !state.carHelperPairing.matchesTarget(host, currentHelperPort())
        tvCarHelperHint.text = CarHelperUiFormatter.formatHomeChannelHint(
            pairing = state.carHelperPairing,
            status = state.carHelperStatus,
            targetMismatch = targetMismatch
        )

        val check = state.lastCheck?.takeIf { it.mode == mode && it.host == host && it.port == effectivePort }
        val status = when {
            host.isBlank() -> "未选择车机"
            mode == ConnectionMode.CAR_HELPER && targetMismatch -> "目标已变更"
            mode == ConnectionMode.CAR_HELPER && state.carHelperStatus != null -> "已连接"
            mode == ConnectionMode.CAR_HELPER && state.carHelperPairing != null -> "已配对"
            check == null -> "未测试"
            check.passed -> "已连接"
            else -> "连接失败"
        }
        val label = findViewById<TextView>(R.id.channelLabel)
        label.text = "●  $status   ·   $channel"
        findViewById<View>(R.id.hero).contentDescription = "吉利银河，$status，$channel，切换车机"
        val isPositive = (mode == ConnectionMode.CAR_HELPER && state.carHelperPairing != null && !targetMismatch) || check?.passed == true
        label.setTextColor(
            Color.parseColor(
                when {
                    check?.passed == false -> "#FFBBB7"
                    isPositive -> "#8CF6D5"
                    else -> "#DFECFF"
                }
            )
        )
        findViewById<TextView>(R.id.switchLabel).text = if (host.isBlank()) "选择" else "切换"
        if (!state.isRunning) {
            btnInstall.text = when {
                host.isBlank() -> "选择车机"
                state.apkInspectionState is ApkInspectionState.Inspecting -> "正在解析安装包..."
                state.selectedApkUri == null -> "选择安装包"
                else -> "推送并安装"
            }
        }
        carHelperController.render(state, isCarHelperDetailVisible())
        updateOptions()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("editing", editingAddress)
        outState.putString("tool", tool.name)
        outState.putBoolean("history", showingHistory)
        outState.putBoolean("expanded", findViewById<View>(R.id.options).visibility == View.VISIBLE)
        outState.putBoolean("helperAdvanced", carHelperController.isAdvancedExpanded())
        outState.putBoolean("more", findViewById<RadioButton>(R.id.tabMore).isChecked)
        super.onSaveInstanceState(outState)
    }

    private fun showAppPicker(screen: OverlayScreen.Apps) {
        activeDialog?.dismiss()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val query = EditText(this).apply {
            hint = "搜索完整包名或关键词"
            isSingleLine = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
            addView(query)
        }
        val list = android.widget.ListView(this)
        val empty = TextView(this).apply { text = "没有匹配的应用"; setPadding(0, pad, 0, pad) }
        container.addView(empty)
        list.emptyView = empty
        container.addView(list, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.45f).toInt()))
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择车机应用")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()
        fun filter(term: String) {
            val matches = screen.items.filter { it.name.contains(term.trim(), ignoreCase = true) }
            list.adapter = android.widget.ArrayAdapter(
                this,
                android.R.layout.simple_list_item_1,
                matches.map { "${it.name}\nUID ${it.uid}" }
            )
            list.setOnItemClickListener { _, _, position, _ ->
                val app = matches.getOrNull(position) ?: return@setOnItemClickListener
                dialog.dismiss()
                viewModel.overlay.preview(screen.target, app)
            }
        }
        filter("")
        query.doAfterTextChanged { filter(it.toString()) }
        dialog.setOnDismissListener { viewModel.overlay.screen.compareAndSet(screen, OverlayScreen.Idle) }
        activeDialog = dialog
        dialog.show()
    }

    private fun showCarHelperAppPicker(screen: OverlayScreen.CarHelperApps) {
        activeDialog?.dismiss()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val query = EditText(this).apply {
            hint = "搜索应用名称或包名"
            isSingleLine = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
            addView(query)
        }
        val list = android.widget.ListView(this)
        val empty = TextView(this).apply { text = "没有匹配的应用"; setPadding(0, pad, 0, pad) }
        container.addView(empty)
        list.emptyView = empty
        container.addView(list, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.48f).toInt()))
        val dialog = AlertDialog.Builder(this)
            .setTitle("车机第三方应用")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()
        fun filter(term: String) {
            val t = term.trim()
            val matches = screen.items.filter {
                t.isEmpty() || it.label.contains(t, ignoreCase = true) || it.packageName.contains(t, ignoreCase = true)
            }
            list.adapter = android.widget.ArrayAdapter(
                this,
                android.R.layout.simple_list_item_1,
                matches.map { app ->
                    val statusTag = if (app.overlayMode == "allow") "已允许" else "未允许"
                    "${app.label}  v${app.versionName}\n${app.packageName} · $statusTag"
                }
            )
            list.setOnItemClickListener { _, _, position, _ ->
                val app = matches.getOrNull(position) ?: return@setOnItemClickListener
                dialog.dismiss()
                showCarHelperOverlayConfirmDialog(screen.target, app)
            }
        }
        filter("")
        query.doAfterTextChanged { filter(it.toString()) }
        dialog.setOnDismissListener { viewModel.overlay.screen.compareAndSet(screen, OverlayScreen.Idle) }
        activeDialog = dialog
        dialog.show()
    }

    private fun showCarHelperOverlayConfirmDialog(target: OverlayTarget, app: CarHelperAppInfo) {
        activeDialog?.dismiss()
        val currentlyAllowed = app.overlayMode == "allow"
        val nextAllow = !currentlyAllowed
        val actionTitle = if (nextAllow) "允许悬浮窗" else "恢复默认"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (currentlyAllowed) "悬浮窗已允许" else "允许显示悬浮窗？")
            .setMessage(
                "${app.label}\n${app.packageName}\n" +
                    "版本 ${app.versionName} · 用户 0\n" +
                    "当前状态：${if (currentlyAllowed) "已允许" else "默认"}\n\n" +
                    "仅针对此应用写入并自动校验结果，不影响其他应用。"
            )
            .setNegativeButton("关闭", null)
            .setPositiveButton(actionTitle) { _, _ ->
                viewModel.overlay.setCarHelperOverlay(target, app, nextAllow)
            }
            .create()
        activeDialog = dialog
        dialog.show()
    }

    private fun showGrantDialog(screen: OverlayScreen.Confirm) {
        activeDialog?.dismiss()
        val t = screen.target
        val info = screen.snapshot
        val builder = AlertDialog.Builder(this)
            .setTitle(if (info.mode == "allow") "悬浮窗已允许" else "允许显示悬浮窗？")
            .setMessage(
                "${info.app.name}\n版本 ${info.version} · UID ${info.app.uid}\n" +
                    "targetSdk ${info.targetSdk} · 用户 0\n" +
                    "连接通道 ${t.channelName} · 当前状态 ${info.mode}\n\n" +
                    "允许后，该应用可以覆盖其他应用的画面。请确认来源可信，仅在驻车时操作。"
            )
            .setNegativeButton("关闭", null)
        if (info.mode != "allow") {
            builder.setPositiveButton("仅允许此应用") { _, _ -> viewModel.overlay.grant(t, info) }
        }
        activeDialog = builder.create().also { dialog ->
            dialog.setOnDismissListener { viewModel.overlay.screen.compareAndSet(screen, OverlayScreen.Idle) }
            dialog.show()
        }
    }

    private fun observeViewModelState() {
        uiScope.launch {
            viewModel.uiState.collectLatest { state ->
                val running = state.isRunning
                btnInstall.isEnabled = !running || state.canCancel
                btnInstall.text = when {
                    !running -> "推送并安装"
                    state.canCancel -> state.statusText.ifBlank { "取消当前任务" }
                    else -> state.statusText
                }
                findViewById<View>(R.id.btnLocal).isEnabled = !running
                etCarIp.isEnabled = !running
                findViewById<Button>(R.id.cancelTask).apply {
                    visibility = if (running && pagesOnMore() && !showingHistory) View.VISIBLE else View.GONE
                    isEnabled = state.canCancel
                    text = if (state.canCancel) "取消当前任务" else state.statusText
                }
                btnPickApk.isEnabled = !running
                val canToggleGrantAll = !running && state.apkInspectionState is ApkInspectionState.Ready
                grantAllRow.isEnabled = canToggleGrantAll
                swGrantAllPermissions.isEnabled = canToggleGrantAll
                val targetChecked = state.grantAllPermissions && canToggleGrantAll
                if (swGrantAllPermissions.isChecked != targetChecked) {
                    suppressGrantAllSwitch = true
                    swGrantAllPermissions.isChecked = targetChecked
                    suppressGrantAllSwitch = false
                }
                btnRefreshIp.isEnabled = !running
                etCarPort.isEnabled = !running
                etPhoneIp.isEnabled = !running
                etHttpPort.isEnabled = !running
                etUserId.isEnabled = !running
                cbCleanup.isEnabled = !running
                btnScanHotspot.isEnabled = !running
                btnTestConn.isEnabled = !running
                rbCarHelper.isEnabled = !running
                rbAdb.isEnabled = !running
                rbTelnet.isEnabled = !running
                tvAdbStatus.text = state.adbStatusText

                updateChannel()
                updateGrantAllSummary(state)

                val selected = state.selectedApkUri != null || state.apkInspectionState is ApkInspectionState.Inspecting
                btnPickApk.text = if (selected) "更换" else "选择"
                findViewById<View>(R.id.fileRow).isEnabled = !running
                findViewById<TextView>(R.id.fileInfo).text = when (val ins = state.apkInspectionState) {
                    ApkInspectionState.None -> "从手机存储选择"
                    ApkInspectionState.Inspecting -> "${formatSize(state.selectedApkSize)} · 正在解析清单..."
                    is ApkInspectionState.Ready -> "${formatSize(state.selectedApkSize)} · ${ins.profile.packageName}"
                    is ApkInspectionState.Failed -> "${formatSize(state.selectedApkSize)} · 清单解析失败（仅走 -g 基础安装）"
                }
                tvSelectedFile.text = if (selected) state.selectedApkName else "选择本地 APK"

                if (state.logText != lastRenderedLog) {
                    lastRenderedLog = state.logText
                    tvLog.text = state.logText
                    val last = state.logText.trim().substringAfterLast('\n').substringAfter("] ")
                    findViewById<TextView>(R.id.feedback).text =
                        if (last.isBlank() || last.contains("L6Download 1.7.") || last.contains("已内置车机插件")) {
                            "请在驻车状态下操作"
                        } else {
                            last
                        }
                    scrollLog.removeCallbacks(scrollDownRunnable)
                    scrollLog.post(scrollDownRunnable)
                }

                val dialogEvent = state.scanDialogEvent
                if (dialogEvent != null && !isFinishing && !isDestroyed) {
                    viewModel.coordinator.consumeScanDialogEvent(dialogEvent.id)
                    showGroupedHotspotDialog(dialogEvent.result, dialogEvent.targetPort)
                }
            }
        }
    }

    private val scrollDownRunnable = Runnable {
        scrollLog.fullScroll(View.FOCUS_DOWN)
    }

    private fun scanPort(): Int? {
        val mode = selectedMode()
        val port = if (mode == ConnectionMode.CAR_HELPER) currentHelperPort()
            else etCarPort.text.toString().trim().toIntOrNull() ?: defaultPortFor(mode)
        if (port in 1..65535) return port
        viewModel.coordinator.appendLog("[错误] 车机端口无效。")
        return null
    }

    private fun startScanHotspot() {
        if (viewModel.coordinator.isTaskRunning()) return
        val port = scanPort() ?: return
        val savedLocalAdbPort = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)
            .getInt("local_adb_conn_port", -1)
            .takeIf { it in 1..65535 }
        viewModel.startScanHotspot(port, savedLocalAdbPort)
    }

    private fun showGroupedHotspotDialog(result: HotspotScanResult, targetPort: Int) {
        activeDialog?.dismiss()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val statusBanner = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
            text = if (result.usedLocalAdb) {
                "已通过本机无线调试读取热点设备，已过滤链路本地地址。"
            } else {
                "当前未开启本机无线调试授权。若未找到车机，请点下方「本机调试授权」完成一次配对。"
            }
            setTextColor(if (result.usedLocalAdb) Color.parseColor("#0D8A5A") else Color.parseColor("#C26B00"))
        }
        root.addView(statusBanner)

        var dialogRef: AlertDialog? = null

        if (result.devices.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "未扫描到热点内设备的 IPv6 地址。\n\n" +
                    "请点下方「本机调试授权」，在手机「开发者选项 → 无线调试」用 6 位配对码完成一次配对即可列出热点设备。"
                textSize = 13f
                setPadding(0, dp(4), 0, dp(8))
            }
            root.addView(emptyTv)
        } else {
            val scroll = ScrollView(this)
            val listBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }

            result.devices.forEachIndexed { idx, device ->
                val header = TextView(this).apply {
                    val v4Info = device.ipv4?.let { " · $it" }.orEmpty()
                    text = "设备 ${idx + 1} (${device.mac}$v4Info)"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#131E32"))
                    setPadding(0, if (idx == 0) 0 else dp(10), 0, dp(4))
                }
                listBox.addView(header)

                for (entry in device.globalIpv6List) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = GradientDrawable().apply {
                            setColor(if (entry.portOpen) Color.parseColor("#E6F7F0") else Color.parseColor("#F5F7FA"))
                            cornerRadius = dp(10).toFloat()
                            setStroke(
                                dp(1),
                                if (entry.portOpen) Color.parseColor("#5CC49A") else Color.parseColor("#DCE4EE")
                            )
                        }
                        val lp = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        lp.bottomMargin = dp(6)
                        layoutParams = lp
                        isClickable = true
                        isFocusable = true
                    }

                    val ipTv = TextView(this).apply {
                        text = entry.ip
                        textSize = 13f
                        typeface = Typeface.MONOSPACE
                        setTextColor(Color.parseColor("#131E32"))
                    }
                    val metaTv = TextView(this).apply {
                        text = if (entry.portOpen) {
                            "端口 $targetPort 可达 (${entry.rttMs} ms) · 点击选用"
                        } else {
                            "端口 $targetPort 暂未响应 · 仍可点击尝试"
                        }
                        textSize = 11f
                        setTextColor(
                            if (entry.portOpen) Color.parseColor("#0D8A5A") else Color.parseColor("#60718B")
                        )
                        setPadding(0, dp(2), 0, 0)
                    }

                    card.addView(ipTv)
                    card.addView(metaTv)
                    card.setOnClickListener {
                        dialogRef?.dismiss()
                        onDeviceIpv6Selected(entry.ip, entry.iface)
                    }
                    listBox.addView(card)
                }
            }

            scroll.addView(listBox)
            root.addView(scroll)
        }

        val title = if (result.devices.isEmpty()) {
            "热点设备列表"
        } else {
            "选择热点设备（共 ${result.devices.size} 台）"
        }

        dialogRef = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(root)
            .setNeutralButton("本机调试授权") { _, _ ->
                showLocalAdbSetupDialog()
            }
            .setPositiveButton("重新扫描") { _, _ ->
                startScanHotspot()
            }
            .setNegativeButton("关闭", null)
            .create()

        activeDialog = dialogRef
        dialogRef.show()
    }

    private fun onDeviceIpv6Selected(ip: String, iface: String) {
        viewModel.coordinator.updateSelectedTargetIface(ip, iface)
        etCarIp.setText(ip)
        savePrefs()
        if (!phoneIpManuallyEdited) {
            refreshLocalIp(silent = false, preferredIface = iface, forceAuto = true)
        }
        viewModel.coordinator.appendLog("[选择] 已填入车机地址: $ip，正在自动测试连接 ...")
        startTestConnection()
    }

    private fun showLocalAdbSetupDialog() {
        activeDialog?.dismiss()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val prefs = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
        }

        val guide = TextView(this).apply {
            text = "使用手机自带「开发者选项 → 无线调试」即可读取热点内的车机地址：\n" +
                "1) 首次使用：分屏打开「无线调试 → 使用配对码配对设备」，填入配对端口和 6 位配对码；\n" +
                "2) 日常使用：保持无线调试开启即可。"
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(guide)

        val etPairPort = EditText(this).apply {
            hint = "配对端口（首次配对填）"
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }
        val etPairCode = EditText(this).apply {
            hint = "6 位配对码（首次配对填）"
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }
        val etConnPort = EditText(this).apply {
            hint = "无线调试连接端口（可选，留空自动发现）"
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            val saved = prefs.getInt("local_adb_conn_port", -1)
            if (saved in 1..65535) setText(saved.toString())
        }

        val btnOpenDev = Button(this).apply {
            text = "打开系统「开发者选项」"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        root.addView(etPairPort)
        root.addView(etPairCode)
        root.addView(etConnPort)
        root.addView(btnOpenDev)

        activeDialog = AlertDialog.Builder(this)
            .setTitle("手机无线调试授权")
            .setView(root)
            .setPositiveButton("配对并扫描") { _, _ ->
                val pairPort = etPairPort.text.toString().trim().toIntOrNull()
                val pairCode = etPairCode.text.toString().trim()
                val connPort = etConnPort.text.toString().trim().toIntOrNull()

                prefs.edit().apply {
                    if (connPort != null && connPort in 1..65535) {
                        putInt("local_adb_conn_port", connPort)
                    } else {
                        remove("local_adb_conn_port")
                    }
                    apply()
                }

                val targetPort = scanPort() ?: return@setPositiveButton

                if (pairPort != null && pairCode.isNotEmpty()) {
                    viewModel.startPairLocalAdb(pairPort, pairCode, targetPort, connPort)
                } else {
                    startScanHotspot()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmAdbControl(enable: Boolean) {
        val host = etCarIp.text.toString().trim()
        if (host.isEmpty()) {
            etCarIp.error = "请先填写车机地址"
            return
        }
        val action = if (enable) "开启" else "关闭"
        activeDialog = AlertDialog.Builder(this)
            .setTitle("$action 车机 ADB？")
            .setMessage("$host\n\n此操作会更改调试设置，可能中断现有连接。仅在可信网络和驻车状态下操作。")
            .setNegativeButton("取消", null)
            .setPositiveButton(action) { _, _ -> startAdbControlAction(if (enable) "enable" else "disable") }
            .show()
    }

    private fun startAdbControlAction(action: String) {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 未指定目标车机地址，请先输入或查找热点设备。")
            return
        }
        val portText = if (rbTelnet.isChecked) etCarPort.text.toString().trim() else ""
        val telnetPort = portText.ifEmpty { CarAdbControlManager.DEFAULT_TELNET_PORT.toString() }.toIntOrNull()
        if (telnetPort == null || telnetPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 请填写有效的 Telnet 端口（1–65535）。")
            return
        }
        savePrefs()
        when (action) {
            "query" -> viewModel.startQueryCarAdbStatus(carIp, telnetPort)
            "enable" -> viewModel.startEnableCarAdb(carIp, telnetPort)
            "disable" -> viewModel.startDisableCarAdb(carIp, telnetPort)
        }
    }

    private fun startTestConnection() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val mode = selectedMode()
        val carPort = if (mode == ConnectionMode.CAR_HELPER) {
            currentHelperPort()
        } else {
            etCarPort.text.toString().trim().toIntOrNull() ?: defaultPortFor(mode)
        }

        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 未指定目标车机地址，请先手动输入或查找热点设备。")
            return
        }
        if (carPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 车机端口无效。")
            return
        }

        savePrefs()
        viewModel.startTestConnection(mode, carIp, carPort)
    }

    private fun updateGrantAllSummary(state: InstallerUiState) {
        when (val ins = state.apkInspectionState) {
            ApkInspectionState.None -> {
                tvGrantAllSummary.text = "默认仅授予基础运行时权限（-g）；选择 APK 并完成清单解析后可按需开启"
                tvGrantAllSummary.setTextColor(Color.parseColor("#60718B"))
            }
            ApkInspectionState.Inspecting -> {
                tvGrantAllSummary.text = "正在解析 APK 权限清单与快照，请稍候..."
                tvGrantAllSummary.setTextColor(Color.parseColor("#215BD7"))
            }
            is ApkInspectionState.Failed -> {
                tvGrantAllSummary.text = "清单解析失败（${ins.reason}），已禁用全量赋权，仅执行基础安装（-g）"
                tvGrantAllSummary.setTextColor(Color.parseColor("#C63636"))
            }
            is ApkInspectionState.Ready -> {
                if (!state.grantAllPermissions) {
                    tvGrantAllSummary.text = "默认仅授予基础运行时权限（-g）；清单已就绪（${ins.profile.packageName}），开启后可自动授予高级权限"
                    tvGrantAllSummary.setTextColor(Color.parseColor("#60718B"))
                } else {
                    tvGrantAllSummary.text = ins.profile.formatGrantAllSummary()
                    tvGrantAllSummary.setTextColor(Color.parseColor("#0D8A5A"))
                }
            }
        }
    }

    private fun startOneClickDeployCarHelper(useExternal: Boolean) {
        if (!validHelperPort()) return
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            openCarAddressEditorOnHome()
            return
        }
        val state = viewModel.uiState.value
        val telnetPort = if (rbTelnet.isChecked) {
            etCarPort.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 23
        } else {
            23
        }
        val httpPort = etHttpPort.text.toString().trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: 8088
        val rawManualPhoneIp = etPhoneIp.text.toString()
        if (phoneIpManuallyEdited && rawManualPhoneIp.isNotEmpty() && !LocalApkHttpServer.isValidNumericIpLiteral(rawManualPhoneIp)) {
            viewModel.coordinator.appendLog("[错误] 手机回传地址格式非法（禁止单边括号或控制字符），请输入合法的纯数字 IPv4 或 IPv6 地址。")
            return
        }
        val phoneIp = resolvePhoneIpForTelnet(carIp)
        if (phoneIp.isNotEmpty() && !LocalApkHttpServer.isValidNumericIpLiteral(phoneIp)) {
            viewModel.coordinator.appendLog("[错误] 手机回传地址格式非法，请输入合法的纯数字 IPv4 或 IPv6 地址。")
            return
        }
        savePrefs()

        viewModel.startOneClickDeployCarHelper(
            request = PluginDeployRequest(
                carIp = carIp,
                telnetPort = telnetPort,
                phoneIp = phoneIp,
                httpPort = httpPort,
                preferredIface = state.selectedTargetIface,
                phoneIpManuallyEdited = phoneIpManuallyEdited,
                externalApkUri = if (useExternal) state.selectedPluginApkUri else null,
                externalApkMeta = if (useExternal) state.selectedPluginApkMeta else null
            ),
            helperPort = currentHelperPort()
        )
    }

    private fun startLaunchCarHelper() {
        if (!validHelperPort()) return
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            openCarAddressEditorOnHome()
            return
        }
        val telnetPort = if (rbTelnet.isChecked) {
            etCarPort.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 23
        } else {
            23
        }
        savePrefs()
        viewModel.startLaunchCarHelperOnCar(carIp, telnetPort)
    }

    private fun startPairCarHelper(code: String) {
        if (!validHelperPort()) return
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val pluginPort = currentHelperPort()
        if (carIp.isEmpty()) {
            openCarAddressEditorOnHome()
            return
        }
        savePrefs()
        viewModel.startPairCarHelper(carIp, pluginPort, code)
    }

    private fun startQueryCarHelperStatus() {
        if (!validHelperPort()) return
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            openCarAddressEditorOnHome()
            return
        }
        savePrefs()
        viewModel.startQueryCarHelperStatus(carIp, currentHelperPort())
    }

    private fun startEnsureCarHelperAdbShell() {
        if (!validHelperPort()) return
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            openCarAddressEditorOnHome()
            return
        }
        savePrefs()
        viewModel.startEnsureCarHelperAdbShell(carIp, currentHelperPort())
    }

    private fun resolvePhoneIpForTelnet(carIp: String): String {
        val phoneIp = LocalApkHttpServer.normalizeHost(etPhoneIp.text.toString())
        val state = viewModel.uiState.value
        return if (!phoneIpManuallyEdited) {
            val carIsV6 = LocalApkHttpServer.isIpv6(carIp)
            if (phoneIp.isEmpty() || LocalApkHttpServer.isIpv6(phoneIp) != carIsV6) {
                val (autoIp, reason) = LocalApkHttpServer.detectLocalIpForTarget(
                    targetHost = carIp,
                    preferredIface = state.selectedTargetIface,
                    preferIpv6 = carIsV6
                )
                if (!autoIp.isNullOrBlank()) {
                    setPhoneIpProgrammatically(autoIp)
                    viewModel.coordinator.appendLog("[网络] 已自动选定手机回传地址: $autoIp（$reason）")
                    autoIp
                } else {
                    phoneIp
                }
            } else {
                phoneIp
            }
        } else {
            phoneIp
        }
    }

    private fun startInstall() {
        if (viewModel.coordinator.isTaskRunning()) return

        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val mode = selectedMode()
        val carPort = if (mode == ConnectionMode.CAR_HELPER) {
            currentHelperPort()
        } else {
            etCarPort.text.toString().trim().toIntOrNull() ?: defaultPortFor(mode)
        }
        val httpPort = etHttpPort.text.toString().trim().toIntOrNull() ?: 8088
        val userId = etUserId.text.toString().trim()
        val state = viewModel.uiState.value
        val snapshot = state.snapshot

        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 请先选择或填写车机地址。")
            return
        }
        if (carPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 车机端口无效。")
            return
        }
        if (state.apkInspectionState is ApkInspectionState.Inspecting) {
            viewModel.coordinator.appendLog("[提示] 正在解析 APK 权限清单，请等待解析完成后再开始安装。")
            return
        }
        if (snapshot == null) {
            viewModel.coordinator.appendLog("[错误] 请先选择本地 APK 安装包。")
            return
        }
        if (userId.isNotEmpty() && userId != "0") {
            viewModel.coordinator.appendLog("[错误] 仅允许安装至用户 0。")
            return
        }
        if (mode == ConnectionMode.TELNET_HTTP && (httpPort !in 1024..65535)) {
            viewModel.coordinator.appendLog("[错误] 本地传输端口建议在 1024~65535 之间（默认 8088）。")
            return
        }

        val rawManualPhoneIp = etPhoneIp.text.toString()
        if (mode == ConnectionMode.TELNET_HTTP && phoneIpManuallyEdited && rawManualPhoneIp.isNotEmpty() &&
            !LocalApkHttpServer.isValidNumericIpLiteral(rawManualPhoneIp)
        ) {
            viewModel.coordinator.appendLog("[错误] 手机回传地址格式非法（禁止单边括号或控制字符），仅支持纯数字 IPv4 或 IPv6 地址。")
            return
        }
        val finalPhoneIp = if (mode == ConnectionMode.TELNET_HTTP) {
            resolvePhoneIpForTelnet(carIp)
        } else {
            LocalApkHttpServer.normalizeHost(etPhoneIp.text.toString())
        }
        if (mode == ConnectionMode.TELNET_HTTP && finalPhoneIp.isNotEmpty() && !LocalApkHttpServer.isValidNumericIpLiteral(finalPhoneIp)) {
            viewModel.coordinator.appendLog("[错误] 手机回传地址格式非法，仅支持纯数字 IPv4 或 IPv6 地址（拒绝非法/控制字符）。")
            return
        }

        savePrefs()
        val grantAllReady = state.grantAllPermissions && state.apkInspectionState is ApkInspectionState.Ready
        val config = InstallConfig(
            mode = mode,
            carIp = carIp,
            carPort = carPort,
            phoneIp = finalPhoneIp,
            httpPort = httpPort,
            apkUri = null,
            apkFile = snapshot.file,
            snapshotSha = snapshot.sha256,
            apkName = state.selectedApkName,
            apkSize = state.selectedApkSize,
            userId = userId,
            cleanupAfterInstall = cbCleanup.isChecked,
            preferredIface = state.selectedTargetIface,
            phoneIpManuallyEdited = phoneIpManuallyEdited,
            grantAllPermissions = grantAllReady && snapshot.profile != null,
            apkPermissionProfile = snapshot.profile,
            helperPairing = state.carHelperPairing,
            helperStatus = state.carHelperStatus
        )
        viewModel.startInstall(config)
    }

    private fun refreshLocalIp(silent: Boolean, preferredIface: String?, forceAuto: Boolean) {
        if (!forceAuto && phoneIpManuallyEdited) return
        val carHost = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val preferIpv6 = if (carHost.isNotEmpty()) LocalApkHttpServer.isIpv6(carHost) else true
        val (detected, reason) = LocalApkHttpServer.detectLocalIpForTarget(
            targetHost = carHost.takeIf { it.isNotEmpty() },
            preferredIface = preferredIface,
            preferIpv6 = preferIpv6
        )
        if (detected != null) {
            setPhoneIpProgrammatically(detected)
            if (!silent) {
                viewModel.coordinator.appendLog("[网络] 已选定本机回传地址: $detected（来源: $reason）")
            }
        } else if (!silent) {
            viewModel.coordinator.appendLog("[网络] 未检测到本机可用 IPv6/IPv4 地址，请检查热点或 Wi-Fi 状态。")
        }

        if (!silent) {
            val v6List = LocalApkHttpServer.detectAllCandidateIps(ipv6Only = true)
            val v4List = LocalApkHttpServer.detectAllCandidateIps(ipv6Only = false)
            if (v6List.isNotEmpty()) {
                viewModel.coordinator.appendLog("[网络] 本机所有候选 IPv6:")
                v6List.forEach { (iface, ip) -> viewModel.coordinator.appendLog("  - $iface: $ip") }
            }
            if (v4List.isNotEmpty()) {
                viewModel.coordinator.appendLog("[网络] 本机所有候选 IPv4:")
                v4List.forEach { (iface, ip) -> viewModel.coordinator.appendLog("  - $iface: $ip") }
            }
        }
    }

    private fun setPhoneIpProgrammatically(ip: String) {
        suppressPhoneIpWatcher = true
        etPhoneIp.setText(ip)
        suppressPhoneIpWatcher = false
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "selected.apk"
        var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            name = cursor.getString(nameIdx)
                        }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            size = cursor.getLong(sizeIdx)
                        }
                    }
                }
        } catch (_: Exception) {
        }
        return name to size
    }

    private fun savePrefs() {
        val prefs = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)
        val mode = selectedMode()
        val editor = prefs.edit()
            .putString("car_ip", etCarIp.text.toString().trim())
            .putString("car_port", etCarPort.text.toString().trim())
            .putString("helper_port", carHelperController.etHelperPort.text.toString().trim())
            .putString("http_port", etHttpPort.text.toString().trim())
            .putString("user_id", etUserId.text.toString().trim())
            .putString("channel_mode", mode.name)
            .putBoolean("is_telnet", mode == ConnectionMode.TELNET_HTTP)
            .putBoolean("cleanup", cbCleanup.isChecked)
            .remove("grant_all_permissions")
        if (phoneIpManuallyEdited) {
            editor.putString("manual_phone_ip", etPhoneIp.text.toString().trim())
        } else {
            editor.remove("manual_phone_ip")
        }
        editor.apply()
    }

    private fun restorePrefs() {
        val prefs = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)
        val savedIp = prefs.getString("car_ip", "") ?: ""
        etCarIp.setText(savedIp)

        val savedHelperPort = prefs.getString("helper_port", CarHelperStore.DEFAULT_PORT.toString())
            ?.takeIf { it.isNotBlank() } ?: CarHelperStore.DEFAULT_PORT.toString()
        carHelperController.etHelperPort.setText(savedHelperPort)

        val savedManualPhoneIp = prefs.getString("manual_phone_ip", null)
        if (!savedManualPhoneIp.isNullOrBlank()) {
            setPhoneIpProgrammatically(savedManualPhoneIp)
            phoneIpManuallyEdited = true
        }

        val savedModeStr = prefs.getString("channel_mode", null)
        val restoredMode = when (savedModeStr) {
            ConnectionMode.CAR_HELPER.name -> ConnectionMode.CAR_HELPER
            ConnectionMode.ADB.name -> ConnectionMode.ADB
            ConnectionMode.TELNET_HTTP.name -> ConnectionMode.TELNET_HTTP
            else -> if (prefs.getBoolean("is_telnet", true)) ConnectionMode.TELNET_HTTP else ConnectionMode.ADB
        }
        when (restoredMode) {
            ConnectionMode.CAR_HELPER -> {
                rbCarHelper.isChecked = true
                layoutTelnetHttp.visibility = View.GONE
                layoutCarPortGroup.visibility = View.GONE
                layoutCarHelperHint.visibility = View.VISIBLE
                etCarPort.setText(prefs.getString("car_port", savedHelperPort))
            }
            ConnectionMode.ADB -> {
                rbAdb.isChecked = true
                layoutTelnetHttp.visibility = View.GONE
                layoutCarPortGroup.visibility = View.VISIBLE
                layoutCarHelperHint.visibility = View.GONE
                etCarPort.setText(prefs.getString("car_port", "5555"))
            }
            ConnectionMode.TELNET_HTTP -> {
                rbTelnet.isChecked = true
                layoutTelnetHttp.visibility = View.VISIBLE
                layoutCarPortGroup.visibility = View.VISIBLE
                layoutCarHelperHint.visibility = View.GONE
                etCarPort.setText(prefs.getString("car_port", "23"))
            }
        }
        etHttpPort.setText(prefs.getString("http_port", "8088"))
        etUserId.setText(prefs.getString("user_id", ""))
        cbCleanup.isChecked = prefs.getBoolean("cleanup", true)
        // S06: 禁止跨会话/跨 APK 持久化高权勾选，每次启动与切包默认关闭
        suppressGrantAllSwitch = true
        swGrantAllPermissions.isChecked = false
        swGrantAllPermissions.isEnabled = false
        suppressGrantAllSwitch = false
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "未知大小"
        return when {
            bytes >= 1024L * 1024L -> "${"%.2f".format(bytes / (1024.0 * 1024.0))} MB"
            bytes >= 1024L -> "${"%.1f".format(bytes / 1024.0)} KB"
            else -> "$bytes B"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss()
        activeDialog = null
        scrollLog.removeCallbacks(scrollDownRunnable)
        uiScope.cancel()
    }
}
