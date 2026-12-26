package com.flymeauto.apkinstaller

import android.content.Context
import androidx.core.widget.doAfterTextChanged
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
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var rgMode: RadioGroup
    private lateinit var rbCarHelper: RadioButton
    private lateinit var rbAdb: RadioButton
    private lateinit var rbTelnet: RadioButton
    private lateinit var layoutCarHelperHint: LinearLayout
    private lateinit var tvCarHelperHint: TextView
    private lateinit var btnOpenHelperFromOptions: Button
    private lateinit var tvHelperQuickSummary: TextView
    private lateinit var tvHelperMenuSummary: TextView
    private lateinit var tvHelperPairState: TextView
    private lateinit var etHelperPort: EditText
    private lateinit var etHelperPairCode: EditText
    private lateinit var btnHelperPair: Button
    private lateinit var btnHelperUnpair: Button
    private lateinit var btnUseCarHelperChannel: Button
    private lateinit var tvHelperStatus: TextView
    private lateinit var btnHelperRefreshStatus: Button
    private lateinit var btnHelperEnsureAdb: Button
    private lateinit var tvPluginApkInfo: TextView
    private lateinit var btnPickPluginApk: Button
    private lateinit var btnInstallPluginApk: Button
    private lateinit var btnLaunchPluginOnCar: Button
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
    private lateinit var etUserId: EditText
    private lateinit var cbCleanup: CheckBox
    private lateinit var btnInstall: Button
    private lateinit var btnClearLog: Button
    private lateinit var scrollLog: ScrollView
    private lateinit var tvLog: TextView

    private lateinit var viewModel: InstallerViewModel
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var suppressPhoneIpWatcher = false
    private var phoneIpManuallyEdited = false
    private var lastRenderedLog: String = ""
    private var activeDialog: AlertDialog? = null

    private val pickApkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val (name, size) = queryFileMeta(uri)
        viewModel.coordinator.updateSelectedApk(uri, name, size)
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

        viewModel = ViewModelProvider(this)[InstallerViewModel::class.java]

        rgMode = findViewById(R.id.rgMode)
        rbCarHelper = findViewById(R.id.rbCarHelper)
        rbAdb = findViewById(R.id.rbAdb)
        rbTelnet = findViewById(R.id.rbTelnet)
        layoutCarHelperHint = findViewById(R.id.layoutCarHelperHint)
        tvCarHelperHint = findViewById(R.id.tvCarHelperHint)
        btnOpenHelperFromOptions = findViewById(R.id.btnOpenHelperFromOptions)
        tvHelperQuickSummary = findViewById(R.id.tvHelperQuickSummary)
        tvHelperMenuSummary = findViewById(R.id.tvHelperMenuSummary)
        tvHelperPairState = findViewById(R.id.tvHelperPairState)
        etHelperPort = findViewById(R.id.etHelperPort)
        etHelperPairCode = findViewById(R.id.etHelperPairCode)
        btnHelperPair = findViewById(R.id.btnHelperPair)
        btnHelperUnpair = findViewById(R.id.btnHelperUnpair)
        btnUseCarHelperChannel = findViewById(R.id.btnUseCarHelperChannel)
        tvHelperStatus = findViewById(R.id.tvHelperStatus)
        btnHelperRefreshStatus = findViewById(R.id.btnHelperRefreshStatus)
        btnHelperEnsureAdb = findViewById(R.id.btnHelperEnsureAdb)
        tvPluginApkInfo = findViewById(R.id.tvPluginApkInfo)
        btnPickPluginApk = findViewById(R.id.btnPickPluginApk)
        btnInstallPluginApk = findViewById(R.id.btnInstallPluginApk)
        btnLaunchPluginOnCar = findViewById(R.id.btnLaunchPluginOnCar)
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
        etUserId = findViewById(R.id.etUserId)
        cbCleanup = findViewById(R.id.cbCleanup)
        btnInstall = findViewById(R.id.btnInstall)
        btnClearLog = findViewById(R.id.btnClearLog)
        scrollLog = findViewById(R.id.scrollLog)
        tvLog = findViewById(R.id.tvLog)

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
            val isDefaultPort = currentPort.isEmpty() || currentPort == "23" || currentPort == "5555" || currentPort == CarHelperStore.DEFAULT_PORT.toString()
            when (checkedId) {
                R.id.rbCarHelper -> {
                    layoutTelnetHttp.visibility = View.GONE
                    layoutCarHelperHint.visibility = View.VISIBLE
                    if (isDefaultPort) {
                        val helperPort = etHelperPort.text.toString().trim().toIntOrNull()
                            ?.takeIf { it in 1..65535 } ?: CarHelperStore.DEFAULT_PORT
                        etCarPort.setText(helperPort.toString())
                    }
                }
                R.id.rbAdb -> {
                    layoutTelnetHttp.visibility = View.GONE
                    layoutCarHelperHint.visibility = View.GONE
                    if (isDefaultPort) {
                        etCarPort.setText("5555")
                    }
                }
                else -> {
                    layoutTelnetHttp.visibility = View.VISIBLE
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

        btnPickPluginApk.setOnClickListener {
            pickPluginApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
        }

        btnInstallPluginApk.setOnClickListener { startInstallPluginApk() }
        btnLaunchPluginOnCar.setOnClickListener { startLaunchCarHelper() }
        btnHelperPair.setOnClickListener { startPairCarHelper() }
        btnHelperUnpair.setOnClickListener { viewModel.unpairCarHelper() }
        btnHelperRefreshStatus.setOnClickListener { startQueryCarHelperStatus() }
        btnHelperEnsureAdb.setOnClickListener { startEnsureCarHelperAdbShell() }
        btnUseCarHelperChannel.setOnClickListener {
            val helperPort = etHelperPort.text.toString().trim().toIntOrNull()
                ?.takeIf { it in 1..65535 } ?: CarHelperStore.DEFAULT_PORT
            rbCarHelper.isChecked = true
            etCarPort.setText(helperPort.toString())
            savePrefs()
            findViewById<RadioGroup>(R.id.pages).check(R.id.tabInstall)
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
                    etCarIp.text.isNullOrBlank() -> {
                        if (findViewById<View>(R.id.connection).visibility != View.VISIBLE) {
                            findViewById<View>(R.id.hero).performClick()
                        }
                        findViewById<androidx.core.widget.NestedScrollView>(R.id.mainScroll).scrollTo(0, 0)
                        etCarIp.requestFocus()
                    }
                    state.selectedApkUri == null -> btnPickApk.performClick()
                    else -> startInstall()
                }
            }
        }

        viewModel.ensureStartupBanner()
        observeViewModelState()
    }


    private enum class Tool { MENU, CAR_HELPER, OVERLAY, ADB }
    private var tool = Tool.MENU
    private var editingAddress = false

    private fun selectedMode(): ConnectionMode = when {
        rbCarHelper.isChecked -> ConnectionMode.CAR_HELPER
        rbAdb.isChecked -> ConnectionMode.ADB
        else -> ConnectionMode.TELNET_HTTP
    }

    private fun defaultPortFor(mode: ConnectionMode): Int = when (mode) {
        ConnectionMode.CAR_HELPER -> etHelperPort.text.toString().trim().toIntOrNull()
            ?.takeIf { it in 1..65535 } ?: CarHelperStore.DEFAULT_PORT
        ConnectionMode.ADB -> 5555
        ConnectionMode.TELNET_HTTP -> 23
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
        // Keep the bitmap's intrinsic pixels out of the layout measurement.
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
        toggle.setOnClickListener { expanded(options.visibility != View.VISIBLE) }
        val back = findViewById<View>(R.id.toolBack)
        val target = findViewById<TextView>(R.id.toolTarget)
        editingAddress = saved?.getBoolean("editing") == true
        var showingHistory = saved?.getBoolean("history") == true
        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { back.performClick() }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        fun display() {
            val more = pagesOnMore()
            val home = !more && !showingHistory
            val detail = more && tool != Tool.MENU && !showingHistory
            fun View.show(visible: Boolean) {
                visibility = if (visible) View.VISIBLE else View.GONE
            }
            backCallback.isEnabled = detail || showingHistory
            back.show(backCallback.isEnabled)
            history.show(showingHistory)
            toolsCancel.show(more && viewModel.uiState.value.isRunning)
            hero.show(home)
            findViewById<View>(R.id.installPage).show(home)
            findViewById<View>(R.id.installFooter).show(home)
            connection.show(home && editingAddress)
            findViewById<View>(R.id.morePage).show(more && !showingHistory)
            findViewById<View>(R.id.toolMenu).show(tool == Tool.MENU)
            target.show(detail)
            findViewById<View>(R.id.carHelperPanel).show(tool == Tool.CAR_HELPER)
            findViewById<View>(R.id.overlayPanel).show(tool == Tool.OVERLAY)
            findViewById<View>(R.id.layoutAdbControl).show(tool == Tool.ADB)
            findViewById<RadioButton>(R.id.tabInstall).textSize = if (more) 16f else 23f
            findViewById<RadioButton>(R.id.tabMore).textSize = if (more) 23f else 16f
            scroll.scrollTo(0, 0)
            if (showingHistory) scrollLog.post(scrollDownRunnable)
        }
        fun navigate(destination: Tool) {
            tool = destination
            showingHistory = false
            display()
        }
        back.setOnClickListener { navigate(if (showingHistory) tool else Tool.MENU) }
        findViewById<View>(R.id.history).setOnClickListener {
            showingHistory = !showingHistory
            display()
        }
        findViewById<View>(R.id.openHistory).setOnClickListener { findViewById<View>(R.id.history).performClick() }
        findViewById<View>(R.id.openCarHelper).setOnClickListener { navigate(Tool.CAR_HELPER) }
        findViewById<View>(R.id.openHelperQuick).setOnClickListener {
            pages.check(R.id.tabMore)
            navigate(Tool.CAR_HELPER)
        }
        btnOpenHelperFromOptions.setOnClickListener {
            pages.check(R.id.tabMore)
            navigate(Tool.CAR_HELPER)
        }
        findViewById<View>(R.id.openOverlay).setOnClickListener { navigate(Tool.OVERLAY) }
        findViewById<View>(R.id.openAdb).setOnClickListener { navigate(Tool.ADB) }
        hero.setOnClickListener {
            editingAddress = !editingAddress
            connection.visibility = if (editingAddress) View.VISIBLE else View.GONE
            if (editingAddress) scroll.post { scroll.smoothScrollTo(0, connection.top / 2) }
        }
        target.setOnClickListener {
            editingAddress = true
            pages.check(R.id.tabInstall)
            etCarIp.requestFocus()
            scroll.post { scroll.smoothScrollTo(0, connection.top) }
        }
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
            val port = if (portText.isEmpty()) {
                defaultPortFor(mode)
            } else {
                portText.toIntOrNull()
            }
            when {
                host.isBlank() -> {
                    findViewById<TextView>(R.id.overlayResult).text = "请先前往首页填写车机地址"
                }
                port == null || port !in 1..65535 -> {
                    findViewById<TextView>(R.id.overlayResult).text = "首页车机端口无效，请检查安装选项中的端口设置"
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
                        result.text = "已读取 " + screen.items.size + " 个应用"
                        showAppPicker(screen)
                    }
                    is OverlayScreen.CarHelperApps -> {
                        result.text = "已通过车机插件读取 " + screen.items.size + " 个第三方应用"
                        showCarHelperAppPicker(screen)
                    }
                    is OverlayScreen.Confirm -> {
                        result.text = screen.snapshot.app.name + " · 当前 " + screen.snapshot.mode
                        showGrantDialog(screen)
                    }
                }
            }
        }
    }

    private fun pagesOnMore() = findViewById<RadioButton>(R.id.tabMore).isChecked

    private fun updateOptions() {
        val address = if (phoneIpManuallyEdited) "手动地址" else "自动匹配地址"
        val transport = when (selectedMode()) {
            ConnectionMode.CAR_HELPER -> "车机插件（免远程 ADB）"
            ConnectionMode.ADB -> "ADB"
            ConnectionMode.TELNET_HTTP -> address
        }
        val cleanup = if (cbCleanup.isChecked) "安装后清理" else "保留临时文件"
        findViewById<TextView>(R.id.optionSummary).text = "$transport · $cleanup"
    }

    private fun updateChannel() {
        val state = viewModel.uiState.value
        val host = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        findViewById<TextView>(R.id.toolTarget).text =
            if (host.isBlank()) "前往首页选择车机" else "当前车机\n$host"
        val ready = host.isNotBlank() && !state.isRunning
        findViewById<Button>(R.id.btnOverlay).isEnabled = ready
        btnQueryAdb.isEnabled = ready
        btnEnableAdb.isEnabled = ready
        btnDisableAdb.isEnabled = ready
        btnHelperPair.isEnabled = ready
        btnHelperRefreshStatus.isEnabled = ready && state.carHelperPairing != null
        btnHelperEnsureAdb.isEnabled = ready && state.carHelperPairing != null
        btnHelperUnpair.isEnabled = !state.isRunning && state.carHelperPairing != null
        btnPickPluginApk.isEnabled = !state.isRunning
        btnInstallPluginApk.isEnabled = ready && state.selectedPluginApkUri != null && state.selectedPluginApkMeta != null
        btnLaunchPluginOnCar.isEnabled = ready

        val port = etCarPort.text.toString().trim().toIntOrNull()
        val mode = selectedMode()
        val channel = when (mode) {
            ConnectionMode.CAR_HELPER -> "车机插件"
            ConnectionMode.ADB -> "ADB"
            ConnectionMode.TELNET_HTTP -> "Telnet"
        }
        val effectivePort = port ?: defaultPortFor(mode)
        findViewById<TextView>(R.id.overlayChannel).text = when (mode) {
            ConnectionMode.CAR_HELPER ->
                "从车机实时拉取第三方应用与悬浮窗状态，一键开关并回读校验。当前复用车机插件通道（推荐，免远程 ADB，端口 $effectivePort）。"
            ConnectionMode.ADB ->
                "从车机已安装的应用中选择一个，确认后授权。当前复用首页 ADB 通道（端口 $effectivePort），也可在首页切回「车机插件」或 Telnet。"
            ConnectionMode.TELNET_HTTP ->
                "从车机已安装的应用中选择一个，确认后授权。当前复用首页 Telnet 通道（端口 $effectivePort），推荐配对后切换至「车机插件」通道。"
        }
        val check = state.lastCheck?.takeIf { it.mode == mode && it.host == host && it.port == port }
        val status = when {
            host.isBlank() -> "未选择车机"
            check == null -> "未测试"
            check.passed -> "测试通过"
            else -> "连接失败"
        }
        val label = findViewById<TextView>(R.id.channelLabel)
        label.text = "●  $status   ·   $channel"
        findViewById<View>(R.id.hero).contentDescription = "吉利银河，$status，$channel，切换车机"
        label.setTextColor(Color.parseColor(when (check?.passed) {
            true -> "#8CF6D5"
            false -> "#FFBBB7"
            null -> "#DFECFF"
        }))
        findViewById<TextView>(R.id.switchLabel).text = if (host.isBlank()) "选择" else "切换"
        if (!state.isRunning) btnInstall.text = when {
            host.isBlank() -> "选择车机"
            state.selectedApkUri == null -> "选择安装包"
            else -> "推送并安装"
        }
        updateOptions()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("editing", editingAddress)
        outState.putString("tool", tool.name)
        outState.putBoolean("history", findViewById<View>(R.id.historyPanel).visibility == View.VISIBLE)
        outState.putBoolean("expanded", findViewById<View>(R.id.options).visibility == View.VISIBLE)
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
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1,
                matches.map { it.name + "\nUID " + it.uid })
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
            .setTitle("车机第三方应用（插件通道）")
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
                    val statusTag = if (app.overlayMode == "allow") "✅ 已允许" else "○ ${app.overlayMode}"
                    val declTag = if (app.declaresOverlay) "已声明" else "未声明"
                    "${app.label} (v${app.versionName})\n${app.packageName} · $declTag · $statusTag"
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
        val actionTitle = if (nextAllow) "允许悬浮窗" else "恢复默认 (default)"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (currentlyAllowed) "悬浮窗已允许" else "允许显示悬浮窗？")
            .setMessage(
                "${app.label}\n${app.packageName}\n" +
                    "版本 ${app.versionName} · UID ${app.uid} · 用户 0\n" +
                    "声明悬浮窗：${if (app.declaresOverlay) "是" else "否"} · 当前状态：${app.overlayMode}\n" +
                    "通道：车机插件 (${LocalApkHttpServer.formatHostForUrl(target.host)}:${target.port})\n\n" +
                    "车机插件仅针对此单包执行 appops set 并独立回读校验，不动其他应用。"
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
                info.app.name + "\n版本 " + info.version + "  ·  UID " + info.app.uid +
                "\ntargetSdk " + info.targetSdk + "  ·  用户 0" +
                "\n车机 " + LocalApkHttpServer.formatHostForUrl(t.host) + ":" + t.port +
                "\n连接通道 " + t.channelName + "  ·  Shell UID " + info.shellUid +
                "\n当前状态 " + info.mode +
                "\n\n允许后，该应用可以覆盖其他应用的画面。请确认包名和来源可信，仅在驻车时操作。"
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
                    state.canCancel -> "取消当前任务"
                    else -> state.statusText
                }
                findViewById<View>(R.id.btnLocal).isEnabled = !running
                etCarIp.isEnabled = !running
                findViewById<Button>(R.id.cancelTask).apply {
                    visibility = if (running && pagesOnMore()) View.VISIBLE else View.GONE
                    isEnabled = state.canCancel
                    text = if (state.canCancel) "取消当前任务" else state.statusText
                }
                btnPickApk.isEnabled = !running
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

                val pairing = state.carHelperPairing
                if (pairing != null) {
                    val pSummary = "已配对 · 端口 ${pairing.port} · ID ${pairing.deviceId}"
                    tvHelperQuickSummary.text = "✅ $pSummary"
                    tvHelperMenuSummary.text = "✅ $pSummary"
                    tvHelperPairState.text = "✅ 已绑定车机插件（${pairing.host.ifBlank { "当前车机" }}:${pairing.port} · deviceId=${pairing.deviceId}），Bearer Token 存放在不备份目录。"
                    tvCarHelperHint.text = "✅ 已配对车机插件（端口 ${pairing.port}），支持流式 SHA-256 校验安装与实时悬浮窗管理。"
                } else {
                    tvHelperQuickSummary.text = "尚未配对 · 点击部署 L6Helper 插件并输入 6 位配对码"
                    tvHelperMenuSummary.text = "安装与拉起车机端插件、配对及 EVCC 本机 ADB Shell"
                    tvHelperPairState.text = "当前未配对。首次使用请先通过下方 Telnet 安装并拉起车机插件，再输入车机屏幕 6 位配对码。"
                    tvCarHelperHint.text = "推荐通道（免远程 ADB）：尚未配对，请先点击下方按钮完成 6 位配对码绑定。"
                }
                tvHelperStatus.text = state.carHelperStatusText
                tvPluginApkInfo.text = state.pluginApkValidationText
                etHelperPort.isEnabled = !running
                etHelperPairCode.isEnabled = !running
                btnUseCarHelperChannel.isEnabled = !running

                updateChannel()
                val selected = state.selectedApkUri != null
                btnPickApk.text = if (selected) "更换" else "选择"
                findViewById<View>(R.id.fileRow).isEnabled = !running
                findViewById<TextView>(R.id.fileInfo).text = if (selected)
                    formatSize(state.selectedApkSize) + " · 手机存储" else "从手机存储选择"
                if (selected) {
                    tvSelectedFile.text = state.selectedApkName
                } else {
                    tvSelectedFile.text = "选择本地 APK"
                }

                if (state.logText != lastRenderedLog) {
                    lastRenderedLog = state.logText
                    tvLog.text = state.logText
                    val last = state.logText.trim().substringAfterLast('\n').substringAfter("] ")
                    findViewById<TextView>(R.id.feedback).text =
                        if (last.isBlank() || last.contains("输入车机地址或查找热点设备")) "请在驻车状态下操作" else last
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

    private fun startScanHotspot() {
        if (viewModel.coordinator.isTaskRunning()) return
        val port = etCarPort.text.toString().trim().toIntOrNull()
            ?: defaultPortFor(selectedMode())
        val savedLocalAdbPort = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)
            .getInt("local_adb_conn_port", -1)
            .takeIf { it in 1..65535 }
        viewModel.startScanHotspot(port, savedLocalAdbPort)
    }

    /**
     * 按设备分组展示热点下的所有公网 IPv6（已过滤 fe80::），标出端口可达状态；
     * 点选任意 IPv6 后保留其所属网口并自动填入车机 IP + 按网口/路由刷新本机地址 + 自动执行连接测试。
     */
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
                "🟢 已通过内置本机无线调试读取（免装 Shizuku），已过滤 fe80:: 链路地址。"
            } else {
                "🟠 当前未连接本机无线调试（仅免权限探测）。若扫不到设备，请点下方「本机调试授权」完成一次性配对。"
            }
            setTextColor(if (result.usedLocalAdb) Color.parseColor("#1B5E20") else Color.parseColor("#E65100"))
        }
        root.addView(statusBanner)

        var dialogRef: AlertDialog? = null

        if (result.devices.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "未扫描到热点内设备的公网 IPv6 地址。\n\n" +
                    "原因：Android 11+ 会拦截未授权 App 读取热点邻居表。\n" +
                    "解决方法：点下方「本机调试授权」，在手机「开发者选项 → 无线调试」用 6 位配对码完成一次配对（无需安装 Shizuku、无需 Root），之后即可列出全部热点设备和它们的多个公网 IPv6。"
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
                    text = "设备 ${idx + 1}  (${device.mac}$v4Info · ${device.iface})"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0D47A1"))
                    setPadding(0, if (idx == 0) 0 else dp(10), 0, dp(4))
                }
                listBox.addView(header)

                for (entry in device.globalIpv6List) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        background = GradientDrawable().apply {
                            setColor(if (entry.portOpen) Color.parseColor("#E8F5E9") else Color.parseColor("#F5F7FA"))
                            cornerRadius = dp(8).toFloat()
                            setStroke(
                                dp(1),
                                if (entry.portOpen) Color.parseColor("#43A047") else Color.parseColor("#CFD8DC")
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
                        setTextColor(Color.parseColor("#111111"))
                    }
                    val metaTv = TextView(this).apply {
                        text = if (entry.portOpen) {
                            "✅ 端口 $targetPort 可达 (${entry.rttMs} ms)  ·  ${entry.source} (${entry.iface})  ·  点击选用并自动测连"
                        } else {
                            "⏳ 端口 $targetPort 未响应  ·  ${entry.source} (${entry.iface})  ·  仍可点击尝试"
                        }
                        textSize = 11f
                        setTextColor(
                            if (entry.portOpen) Color.parseColor("#2E7D32") else Color.parseColor("#607D8B")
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
            "热点设备公网 IPv6"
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

    /**
     * 弹窗点选目标 IPv6 后的联动动作：
     * 1. 记录目标所属网口并填入车机 IP
     * 2. 按所选网口与路由自动刷新手机本机 IPv6（尊重用户手动配置）
     * 3. 立刻自动执行一次连接测试
     */
    private fun onDeviceIpv6Selected(ip: String, iface: String) {
        viewModel.coordinator.updateSelectedTargetIface(ip, iface)
        etCarIp.setText(ip)
        savePrefs()
        if (!phoneIpManuallyEdited) {
            refreshLocalIp(silent = false, preferredIface = iface, forceAuto = true)
        }
        viewModel.coordinator.appendLog("[选择] 已填入目标 IPv6: $ip（网口: $iface），正在自动测试连接 ...")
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
            text = "无需安装 Shizuku，使用手机自带「开发者选项 → 无线调试」即可读取热点全部设备的公网 IPv6：\n" +
                "1) 首次使用：分屏打开「无线调试 → 使用配对码配对设备」，填入配对端口和 6 位配对码，点「配对」；\n" +
                "2) 日常使用：保持无线调试开启即可（若自动发现端口失败，可填无线调试主界面的连接端口）。"
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(guide)

        val etPairPort = EditText(this).apply {
            hint = "配对端口（首次配对填，如 37123）"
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
            .setTitle("内置本机无线调试（免装 Shizuku）")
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

                val targetPort = etCarPort.text.toString().trim().toIntOrNull()
                    ?: defaultPortFor(selectedMode())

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
            .setMessage(host + "\n\n此操作会更改调试设置，可能中断现有连接。仅在可信网络和驻车状态下操作。")
            .setNegativeButton("取消", null)
            .setPositiveButton(action) { _, _ -> startAdbControlAction(if (enable) "enable" else "disable") }
            .show()
    }

    private fun startAdbControlAction(action: String) {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 未指定目标车机地址，请先输入或点击「查找热点设备」选择设备。")
            return
        }
        val portText = if (rbTelnet.isChecked) etCarPort.text.toString().trim() else ""
        val telnetPort = portText.ifEmpty { CarAdbControlManager.DEFAULT_TELNET_PORT.toString() }.toIntOrNull()
        if (telnetPort == null || telnetPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 请在首页填写有效的 Telnet 端口（1–65535）。")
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
        val carPort = etCarPort.text.toString().trim().toIntOrNull() ?: defaultPortFor(mode)

        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 未指定目标车机地址，请先手动输入或点击「查找热点设备」选择设备。")
            return
        }
        if (carPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 车机端口无效（车机插件默认 18623，Telnet 默认 23，ADB 默认 5555）。")
            return
        }

        savePrefs()
        viewModel.startTestConnection(mode, carIp, carPort)
    }

    private fun startInstallPluginApk() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val state = viewModel.uiState.value
        val uri = state.selectedPluginApkUri
        val meta = state.selectedPluginApkMeta
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[插件部署] ❌ 请先在首页填写或扫描选择车机地址。")
            return
        }
        if (uri == null || meta == null) {
            viewModel.coordinator.appendLog("[插件部署] ❌ 请先点击「选择插件 APK」并通过 com.flymeauto.carhelper 包名校验。")
            return
        }
        val telnetPort = if (rbTelnet.isChecked) {
            etCarPort.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 23
        } else {
            23
        }
        val httpPort = etHttpPort.text.toString().trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: 8088
        val phoneIp = resolvePhoneIpForTelnet(carIp)
        savePrefs()
        viewModel.startInstallCarHelperPlugin(
            InstallConfig(
                mode = ConnectionMode.TELNET_HTTP,
                carIp = carIp,
                carPort = telnetPort,
                phoneIp = phoneIp,
                httpPort = httpPort,
                apkUri = uri,
                apkName = meta.displayName,
                apkSize = meta.sizeBytes,
                userId = "0",
                cleanupAfterInstall = true,
                preferredIface = state.selectedTargetIface,
                phoneIpManuallyEdited = phoneIpManuallyEdited
            )
        )
    }

    private fun startLaunchCarHelper() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[插件拉起] ❌ 请先在首页填写或扫描选择车机地址。")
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

    private fun startPairCarHelper() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val pluginPort = etHelperPort.text.toString().trim().toIntOrNull() ?: CarHelperStore.DEFAULT_PORT
        val code = etHelperPairCode.text.toString().trim()
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[插件配对] ❌ 请先在首页填写或扫描选择车机地址。")
            return
        }
        if (pluginPort !in 1..65535) {
            viewModel.coordinator.appendLog("[插件配对] ❌ 插件端口无效（默认 18623）。")
            return
        }
        if (code.length != 6 || !code.all { it.isDigit() }) {
            etHelperPairCode.error = "请输入车机屏幕 6 位数字配对码"
            return
        }
        savePrefs()
        viewModel.startPairCarHelper(carIp, pluginPort, code)
    }

    private fun startQueryCarHelperStatus() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val pluginPort = etHelperPort.text.toString().trim().toIntOrNull() ?: CarHelperStore.DEFAULT_PORT
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[插件状态] ❌ 请先在首页填写车机地址。")
            return
        }
        savePrefs()
        viewModel.startQueryCarHelperStatus(carIp, pluginPort)
    }

    private fun startEnsureCarHelperAdbShell() {
        if (viewModel.coordinator.isTaskRunning()) return
        val carIp = LocalApkHttpServer.normalizeHost(etCarIp.text.toString())
        val pluginPort = etHelperPort.text.toString().trim().toIntOrNull() ?: CarHelperStore.DEFAULT_PORT
        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[插件ADB] ❌ 请先在首页填写车机地址。")
            return
        }
        savePrefs()
        viewModel.startEnsureCarHelperAdbShell(carIp, pluginPort)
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
                    viewModel.coordinator.appendLog("[网络] 已自动选定手机 HTTP 回传地址: $autoIp（$reason）")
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
        val carPort = etCarPort.text.toString().trim().toIntOrNull() ?: defaultPortFor(mode)
        val httpPort = etHttpPort.text.toString().trim().toIntOrNull() ?: 8088
        val userId = etUserId.text.toString().trim()
        val state = viewModel.uiState.value
        val uri = state.selectedApkUri

        if (carIp.isEmpty()) {
            viewModel.coordinator.appendLog("[错误] 未指定目标车机地址，禁止发起连接。请先输入或点击「查找热点设备」选择。")
            return
        }
        if (carPort !in 1..65535) {
            viewModel.coordinator.appendLog("[错误] 车机端口无效（车机插件默认 18623，Telnet 默认 23，ADB 默认 5555）。")
            return
        }
        if (uri == null) {
            viewModel.coordinator.appendLog("[错误] 请先点击「选择本地 APK」选中安装包。")
            return
        }
        if (userId.isNotEmpty() && !userId.all { it.isDigit() }) {
            viewModel.coordinator.appendLog("[错误] --user 参数必须为纯数字（如 0 或 10），或者留空。")
            return
        }
        if (mode == ConnectionMode.TELNET_HTTP && (httpPort !in 1024..65535)) {
            viewModel.coordinator.appendLog("[错误] 本地 HTTP 端口建议在 1024~65535 之间（默认 8088）。")
            return
        }

        val finalPhoneIp = if (mode == ConnectionMode.TELNET_HTTP) {
            resolvePhoneIpForTelnet(carIp)
        } else {
            LocalApkHttpServer.normalizeHost(etPhoneIp.text.toString())
        }

        savePrefs()
        val config = InstallConfig(
            mode = mode,
            carIp = carIp,
            carPort = carPort,
            phoneIp = finalPhoneIp,
            httpPort = httpPort,
            apkUri = uri,
            apkName = state.selectedApkName,
            apkSize = state.selectedApkSize,
            userId = userId,
            cleanupAfterInstall = cbCleanup.isChecked,
            preferredIface = state.selectedTargetIface,
            phoneIpManuallyEdited = phoneIpManuallyEdited,
            helperToken = state.carHelperPairing?.token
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
            .putString("helper_port", etHelperPort.text.toString().trim())
            .putString("http_port", etHttpPort.text.toString().trim())
            .putString("user_id", etUserId.text.toString().trim())
            .putString("channel_mode", mode.name)
            .putBoolean("is_telnet", mode == ConnectionMode.TELNET_HTTP)
            .putBoolean("cleanup", cbCleanup.isChecked)
        if (phoneIpManuallyEdited) {
            editor.putString("manual_phone_ip", etPhoneIp.text.toString().trim())
        } else {
            editor.remove("manual_phone_ip")
        }
        editor.apply()
    }

    private fun restorePrefs() {
        val prefs = getSharedPreferences("flyme_installer_prefs", Context.MODE_PRIVATE)
        // 首次启动不预填硬编码 IPv6，保留用户主动保存过的地址
        val savedIp = prefs.getString("car_ip", "") ?: ""
        etCarIp.setText(savedIp)

        val savedHelperPort = prefs.getString("helper_port", CarHelperStore.DEFAULT_PORT.toString())
            ?.takeIf { it.isNotBlank() } ?: CarHelperStore.DEFAULT_PORT.toString()
        etHelperPort.setText(savedHelperPort)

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
                layoutCarHelperHint.visibility = View.VISIBLE
                etCarPort.setText(prefs.getString("car_port", savedHelperPort))
            }
            ConnectionMode.ADB -> {
                rbAdb.isChecked = true
                layoutTelnetHttp.visibility = View.GONE
                layoutCarHelperHint.visibility = View.GONE
                etCarPort.setText(prefs.getString("car_port", "5555"))
            }
            ConnectionMode.TELNET_HTTP -> {
                rbTelnet.isChecked = true
                layoutTelnetHttp.visibility = View.VISIBLE
                layoutCarHelperHint.visibility = View.GONE
                etCarPort.setText(prefs.getString("car_port", "23"))
            }
        }
        etHttpPort.setText(prefs.getString("http_port", "8088"))
        etUserId.setText(prefs.getString("user_id", ""))
        cbCleanup.isChecked = prefs.getBoolean("cleanup", true)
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
        // 仅取消页面 UI 观察协程，不销毁 ViewModel 中正在进行的任务
        uiScope.cancel()
    }
}
