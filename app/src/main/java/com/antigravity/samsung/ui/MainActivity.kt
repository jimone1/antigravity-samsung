package com.antigravity.samsung.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ActivityMainBinding
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.AppPreferences
import com.antigravity.samsung.runtime.ApprovalGate
import com.antigravity.samsung.runtime.AuthStatus
import com.antigravity.samsung.runtime.CrashGuard
import com.antigravity.samsung.runtime.ExecutionMode
import com.antigravity.samsung.runtime.HealthEvent
import com.antigravity.samsung.runtime.HealthMonitor
import com.antigravity.samsung.runtime.HealthSeverity
import com.antigravity.samsung.runtime.ModelListParser
import com.antigravity.samsung.runtime.PendingToolApproval
import com.antigravity.samsung.runtime.QuickPromptSpec
import com.antigravity.samsung.runtime.SessionRecord
import com.antigravity.samsung.runtime.SessionState
import com.antigravity.samsung.runtime.SessionStore
import com.antigravity.samsung.shizuku.ShizukuBridge
import com.antigravity.samsung.shizuku.ShizukuState
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ChatAdapter
    private lateinit var drawerAdapter: DrawerSessionAdapter
    private val searchQuery = MutableStateFlow("")
    private var forceScrollNextUpdate = false

    private val drawerBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service still works cleanly even if user declines */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        if (savedInstanceState == null) {
            requestNotificationPermissionIfNeeded()
        }
        scheduleHealthMark()
        setupChatList()
        setupDrawer()
        renderQuickPrompts(AgyRuntimeManager.pluginStore.quickPrompts.value)
        setupActions()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshState()
    }

    private fun scheduleHealthMark() {
        lifecycleScope.launch {
            delay(5_000L)
            CrashGuard.markHealthy(applicationContext)
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.navDrawerContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            view.setPadding(
                if (isRtl) 0 else insets.left,
                insets.top,
                if (isRtl) insets.right else 0,
                insets.bottom
            )
            windowInsets
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupChatList() {
        adapter = ChatAdapter()
        binding.rvChat.layoutManager = LinearLayoutManager(this)
        binding.rvChat.adapter = adapter
        binding.rvChat.itemAnimator = null
        binding.tvApprovalDetail.movementMethod = ScrollingMovementMethod()
    }

    private fun setupDrawer() {
        drawerAdapter = DrawerSessionAdapter(
            onOpen = { record ->
                confirmIfThinking("打开历史对话") {
                    AgyRuntimeManager.openConversation(record)
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                }
            },
            onDelete = { record ->
                confirmDeleteSession(record)
            }
        )
        binding.rvDrawerSessions.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerSessions.adapter = drawerAdapter
        binding.rvDrawerSessions.itemAnimator = null

        onBackPressedDispatcher.addCallback(this, drawerBackCallback)
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                drawerBackCallback.isEnabled = slideOffset > 0f
            }

            override fun onDrawerOpened(drawerView: View) {
                drawerBackCallback.isEnabled = true
            }

            override fun onDrawerClosed(drawerView: View) {
                drawerBackCallback.isEnabled = false
                binding.etSearchSessions.clearFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(drawerView.windowToken, 0)
            }
        })
        drawerBackCallback.isEnabled = binding.drawerLayout.isDrawerOpen(GravityCompat.START)

        binding.etSearchSessions.doAfterTextChanged { editable ->
            searchQuery.value = editable?.toString().orEmpty().trim()
        }
    }

    private fun renderQuickPrompts(customPrompts: List<QuickPromptSpec>) {
        binding.chipGroupQuickPrompts.removeAllViews()

        for (spec in customPrompts) {
            addQuickPromptChip(
                label = "★ ${spec.label}",
                prompt = spec.prompt,
                isCustom = true
            )
        }
        for ((label, prompt) in DEFAULT_QUICK_PROMPTS) {
            addQuickPromptChip(
                label = label,
                prompt = prompt,
                isCustom = false
            )
        }
    }

    private fun addQuickPromptChip(label: String, prompt: String, isCustom: Boolean) {
        val chip = Chip(this).apply {
            text = label
            isCheckable = false
            setChipBackgroundColorResource(R.color.bg_surface_elevated)
            setChipStrokeColorResource(if (isCustom) R.color.accent_mint else R.color.stroke_subtle)
            chipStrokeWidth = resources.displayMetrics.density
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setOnClickListener { sendPrompt(prompt) }
        }
        binding.chipGroupQuickPrompts.addView(chip)
    }

    private fun setupActions() {
        // Minimalist Top Bar
        binding.btnDrawerMenu.setOnClickListener {
            drawerBackCallback.isEnabled = true
            binding.drawerLayout.openDrawer(GravityCompat.START)
            AgyRuntimeManager.refreshConversationsFromCli()
        }
        binding.btnNewChat.setOnClickListener {
            confirmIfThinking("开启新对话") {
                AgyRuntimeManager.newConversation()
                Toast.makeText(this, "已开启新对话", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnUserAvatar.setOnClickListener { openSettings() }

        // Empty State Login Prompt
        binding.btnQuickLogin.setOnClickListener { openSettings() }

        // Per-Chat Composer Controls
        binding.chipModel.setOnClickListener { showModelPickerDialog() }
        binding.chipEffort.setOnClickListener { showEffortPickerDialog() }
        binding.chipMode.setOnClickListener { toggleExecutionMode() }

        // Left Drawer
        binding.btnDrawerNewChat.setOnClickListener {
            confirmIfThinking("开启新对话") {
                AgyRuntimeManager.newConversation()
                binding.drawerLayout.closeDrawer(GravityCompat.START)
                Toast.makeText(this, "已开启新对话", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnRefreshSessions.setOnClickListener {
            AgyRuntimeManager.refreshConversationsFromCli()
        }
        binding.btnDrawerPickProject.setOnClickListener { showProjectPickerDialog() }
        binding.btnDrawerMiniApps.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openMiniAppsPicker()
        }
        binding.btnDrawerRemoteHub.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openUrlInBrowser(AppPreferences.REMOTE_HUB_URL)
        }

        // Safe Mode Banner
        binding.btnSafeResetPlugins.setOnClickListener { confirmSafeResetPlugins() }
        binding.btnSafeRollback.setOnClickListener { confirmSafeRollback() }
        binding.btnSafeDismiss.setOnClickListener {
            AgyRuntimeManager.reloadPlugins(exitSafeMode = true)
            Toast.makeText(this, "已退出安全模式并重新加载扩展", Toast.LENGTH_SHORT).show()
        }

        // Composer Send / Stop
        binding.btnSendOrStop.setOnClickListener {
            if (AgyRuntimeManager.sessionState.value is SessionState.Thinking) {
                AgyRuntimeManager.stopSession()
            } else {
                submitComposer()
            }
        }
    }

    private fun confirmIfThinking(actionDesc: String, onProceed: () -> Unit) {
        if (AgyRuntimeManager.sessionState.value !is SessionState.Thinking) {
            onProceed()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("中断当前任务？")
            .setMessage("Antigravity 正在执行当前任务，$actionDesc 将停止当前会话。确认继续？")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认继续") { _, _ -> onProceed() }
            .show()
    }

    private fun showModelPickerDialog() {
        val options = AgyRuntimeManager.availableModels.value
        val activeId = AgyRuntimeManager.currentModel.value.trim()

        val items = options.map { opt ->
            val selected = opt.id.equals(activeId, ignoreCase = true)
            val effortHint = if (opt.id.isNotBlank() && opt.supportedEfforts.isNotEmpty()) {
                " (${opt.supportedEfforts.joinToString("/")})"
            } else {
                ""
            }
            val display = "${opt.label}$effortHint"
            if (selected) "✓ $display" else display
        }.toMutableList()
        items.add("+ 自定义模型 ID…")

        MaterialAlertDialogBuilder(this)
            .setTitle("选择本对话模型")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < options.size) {
                    val chosen = options[which]
                    AgyRuntimeManager.setConversationModel(chosen.id)
                    Toast.makeText(this, "本对话模型：${chosen.label}", Toast.LENGTH_SHORT).show()
                } else {
                    showCustomModelDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCustomModelDialog() {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (8 * density).toInt()

        val input = EditText(this).apply {
            hint = "输入模型 ID（如 gemini-4-neon，留空恢复默认）"
            isSingleLine = true
            setText(AgyRuntimeManager.currentModel.value)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        val container = FrameLayout(this).apply {
            setPadding(padH, padV, padH, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("自定义模型 ID")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("应用") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (!ModelListParser.isValidModelId(raw)) {
                    Toast.makeText(
                        this,
                        "模型 ID 无效（不能以 - 开头或包含控制字符）",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                AgyRuntimeManager.setConversationModel(raw)
                val label = ModelListParser.displayLabelForModel(
                    raw,
                    AgyRuntimeManager.availableModels.value
                )
                Toast.makeText(this, "本对话模型：$label", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showEffortPickerDialog() {
        val modelId = AgyRuntimeManager.currentModel.value
        val modelOptions = AgyRuntimeManager.availableModels.value
        val allowed = ModelListParser.allowedEffortsForModel(modelId, modelOptions)
        if (allowed.size <= 1) {
            Toast.makeText(this, "当前模型已内置固定推理深度，无需单独选择", Toast.LENGTH_SHORT).show()
            return
        }

        val activeEffort = ModelListParser.coerceEffortForModel(
            modelId,
            AgyRuntimeManager.currentEffort.value,
            modelOptions
        )

        val items = allowed.map { opt ->
            val selected = opt.id.equals(activeEffort, ignoreCase = true)
            if (selected) "✓ ${opt.label}" else opt.label
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("选择推理深度")
            .setItems(items) { _, which ->
                val chosen = allowed[which]
                AgyRuntimeManager.setConversationEffort(chosen.id)
                Toast.makeText(this, "推理深度：${chosen.label}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showProjectPickerDialog() {
        val savedProjects = AgyRuntimeManager.sessionStore.projects.value
        val active = AgyRuntimeManager.activeProject.value

        val items = mutableListOf<String>()
        items.add("+ 新建 Project…")
        items.add(if (active.isBlank()) "✓ 默认项目（不指定）" else "默认项目（不指定）")
        for (proj in savedProjects) {
            items.add(if (proj == active) "✓ $proj" else proj)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("切换或新建 Project")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showCreateProjectDialog()
                    1 -> {
                        if (active.isNotBlank()) {
                            confirmIfThinking("切换为默认项目") {
                                AgyRuntimeManager.selectProject("")
                                Toast.makeText(this, "已切换为默认项目", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    else -> {
                        val selected = savedProjects[which - 2]
                        if (selected != active) {
                            confirmIfThinking("切换项目至「$selected」") {
                                AgyRuntimeManager.selectProject(selected)
                                Toast.makeText(this, "已切换项目：$selected", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCreateProjectDialog() {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (8 * density).toInt()

        val input = EditText(this).apply {
            hint = "输入新项目名称（例如 samsung-agent）"
            isSingleLine = true
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        val container = FrameLayout(this).apply {
            setPadding(padH, padV, padH, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("新建 Project")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建并切换") { _, _ ->
                val name = input.text?.toString().orEmpty().trim()
                if (!SessionStore.isValidProjectName(name)) {
                    Toast.makeText(
                        this,
                        "项目名称无效（1–64 字符，不能以 - 开头，不允许包含 .. 或控制字符）",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                confirmIfThinking("创建并切换至项目「$name」") {
                    AgyRuntimeManager.selectProject(name, createNew = true)
                    Toast.makeText(this, "已创建并切换至项目：$name", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun confirmDeleteSession(record: SessionRecord) {
        val label = record.title.ifBlank { record.id.take(12) }
        MaterialAlertDialogBuilder(this)
            .setTitle("删除历史对话？")
            .setMessage("确认删除「$label」的本地记录与聊天缓存？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                AgyRuntimeManager.deleteConversation(record.id)
                Toast.makeText(this, "已删除对话记录", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun openUrlInBrowser(url: String) {
        runCatching {
            CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))
        }.onFailure {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }.onFailure { err ->
                Toast.makeText(this, "无法打开浏览器：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmSafeResetPlugins() {
        MaterialAlertDialogBuilder(this)
            .setTitle("重置所有自定义扩展？")
            .setMessage("将清空全部自定义工具、快捷指令和 Mini-App 面板，并退出安全模式。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认重置") { _, _ ->
                AgyRuntimeManager.resetAllPlugins()
                Toast.makeText(this, "已清空自定义扩展并恢复正常模式", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun confirmSafeRollback() {
        if (!AgyRuntimeManager.selfUpdater.hasRollbackApk()) {
            Toast.makeText(this, "未找到上一版本的本地回滚备份 APK", Toast.LENGTH_LONG).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("回滚到上一版本？")
            .setMessage("将校验本地备份 APK 的签名并通过 Shizuku 或系统安装器恢复上一版本。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始回滚") { _, _ ->
                AgyRuntimeManager.launchRollback()
                Toast.makeText(this, "已开始回滚校验与安装，请稍候…", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun openMiniAppsPicker() {
        val apps = AgyRuntimeManager.pluginStore.miniApps.value
        if (apps.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("尚无本地 Mini-App 面板")
                .setMessage(
                    "你可以直接在聊天中让 Antigravity 为你编写本地沙盒交互面板，例如：\n" +
                    "「帮我做一个实时电量与性能监控小面板」\n\n" +
                    "创建完成后会自动出现在此处，所有面板均运行在无外网沙盒中。"
                )
                .setNegativeButton("知道了", null)
                .setPositiveButton("填入示例") { _, _ ->
                    binding.etPrompt.setText("帮我做一个实时电量与性能监控小面板")
                    binding.etPrompt.setSelection(binding.etPrompt.text?.length ?: 0)
                }
                .show()
            return
        }

        val labels = apps.map { "${it.title} (${it.slug})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("本地 Mini-App 面板 (${apps.size})")
            .setItems(labels) { _, which ->
                MiniAppActivity.launch(this, apps[which].slug)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun toggleExecutionMode() {
        if (AgyRuntimeManager.executionMode.value == ExecutionMode.TURBO) {
            AgyRuntimeManager.setExecutionMode(ExecutionMode.REQUEST_REVIEW)
            Toast.makeText(
                this,
                "已切换为 Review 模式：高危工具调用将弹窗确认",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val shizukuReady = ShizukuBridge.state.value is ShizukuState.Ready
        if (shizukuReady) {
            MaterialAlertDialogBuilder(this)
                .setTitle("开启 Turbo Mode？")
                .setMessage("开启后工具将自动放行（重启 App 后自动恢复为 Review 模式）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认开启") { _, _ ->
                    AgyRuntimeManager.setExecutionMode(ExecutionMode.TURBO)
                    Toast.makeText(
                        this,
                        "⚡ Turbo Mode：本次运行期间工具调用将自动放行",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("开启 Turbo Mode？")
                .setMessage(
                    "开启后工具将自动放行（重启 App 自动恢复安全模式）。\n\n" +
                    "检测到 Shizuku ADB 尚未授权，如需执行高权限手机命令，可一并授权 Shizuku。"
                )
                .setNegativeButton("取消", null)
                .setNeutralButton("仅开启 Turbo") { _, _ ->
                    AgyRuntimeManager.setExecutionMode(ExecutionMode.TURBO)
                    Toast.makeText(
                        this,
                        "⚡ Turbo Mode：本次运行期间工具调用将自动放行",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setPositiveButton("开启并授权 Shizuku") { _, _ ->
                    AgyRuntimeManager.setExecutionMode(ExecutionMode.TURBO)
                    handleShizukuAuthorization()
                }
                .show()
        }
    }

    private fun handleShizukuAuthorization() {
        when (ShizukuBridge.state.value) {
            is ShizukuState.PermissionDenied -> {
                ShizukuBridge.requestPermission()
            }
            is ShizukuState.Ready -> {
                Toast.makeText(this, "Shizuku ADB 权限已连接！", Toast.LENGTH_SHORT).show()
            }
            is ShizukuState.NotRunning -> {
                Toast.makeText(this, "请先打开 Shizuku App 并通过无线调试启动服务", Toast.LENGTH_LONG).show()
                val launchIntent = packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
                if (launchIntent != null) {
                    startActivity(launchIntent)
                } else {
                    openSettings()
                }
            }
            is ShizukuState.NotInstalled -> {
                Toast.makeText(this, "未检测到 Shizuku，请在设置中查看安装与授权指引", Toast.LENGTH_LONG).show()
                openSettings()
            }
            else -> {
                if (!ShizukuBridge.requestPermission()) {
                    openSettings()
                }
            }
        }
    }

    private fun submitComposer() {
        val text = binding.etPrompt.text?.toString().orEmpty()
        if (text.isBlank()) return
        if (sendPrompt(text)) {
            binding.etPrompt.setText("")
        }
    }

    private fun sendPrompt(prompt: String): Boolean {
        if (AgyRuntimeManager.authStatus.value is AuthStatus.SignedOut) {
            Toast.makeText(this, "请先点击右上角头像完成 Google 登录或配置 API Key", Toast.LENGTH_LONG).show()
            openSettings()
            return false
        }
        forceScrollNextUpdate = true
        AgyRuntimeManager.sendUserMessage(prompt)
        return true
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun renderExecutionMode(mode: ExecutionMode) {
        when (mode) {
            ExecutionMode.REQUEST_REVIEW -> {
                binding.chipMode.text = "🛡 Review"
                binding.chipMode.setTextColor(ContextCompat.getColor(this, R.color.accent_mint))
            }
            ExecutionMode.TURBO -> {
                binding.chipMode.text = "⚡ Turbo"
                binding.chipMode.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            }
        }
    }

    private fun renderPendingApproval(req: PendingToolApproval?) {
        if (req == null) {
            binding.panelApproval.visibility = View.GONE
            binding.btnApprovalAllow.setOnClickListener(null)
            binding.btnApprovalDeny.setOnClickListener(null)
            return
        }
        binding.panelApproval.visibility = View.VISIBLE
        binding.tvApprovalTitle.text = "待确认 · ${req.toolName} (${req.summary})"
        val rawDetail = req.detail
        val normalizedNewlines = rawDetail
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val trimmedLeading = normalizedNewlines.trimStart()
        val hadLeadingBlank = trimmedLeading.length < normalizedNewlines.length
        val visibleDetail = trimmedLeading
            .replace("\n", " ↵ ")
            .ifEmpty { "(空白内容)" }
        val lengthHeader = if (hadLeadingBlank) {
            "[共 ${rawDetail.length} 字符 · 已折叠前导空白]"
        } else {
            "[共 ${rawDetail.length} 字符]"
        }
        binding.tvApprovalDetail.text = "$lengthHeader\n$visibleDetail"
        binding.tvApprovalDetail.scrollTo(0, 0)
        binding.btnApprovalAllow.setOnClickListener { ApprovalGate.respond(req.id, true) }
        binding.btnApprovalDeny.setOnClickListener { ApprovalGate.respond(req.id, false) }
    }

    private fun renderAuthStatus(auth: AuthStatus) {
        val density = resources.displayMetrics.density
        val strokeColorRes = when (auth) {
            is AuthStatus.SignedIn -> R.color.accent_mint
            is AuthStatus.SignedOut -> R.color.accent_amber
            is AuthStatus.Checking -> R.color.stroke_subtle
        }
        binding.btnUserAvatar.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.bg_surface_elevated))
            setStroke(
                (1.5f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(this@MainActivity, strokeColorRes)
            )
        }
        binding.btnQuickLogin.visibility =
            if (auth is AuthStatus.SignedOut) View.VISIBLE else View.GONE
    }

    private fun renderHealthBanner(ev: HealthEvent?) {
        if (ev == null) {
            binding.bannerHealthAlert.visibility = View.GONE
            binding.btnHealthAskAgy.setOnClickListener(null)
            binding.btnHealthUpload.setOnClickListener(null)
            binding.btnHealthDismiss.setOnClickListener(null)
            return
        }

        binding.bannerHealthAlert.visibility = View.VISIBLE
        val cleanDetail = ev.detail.replace('\n', ' ').trim().take(120)
        binding.tvHealthAlertMsg.text = "[${ev.severity}] ${ev.title}：$cleanDetail"
        binding.tvHealthAlertMsg.setTextColor(
            ContextCompat.getColor(
                this,
                if (ev.severity == HealthSeverity.CRITICAL) R.color.accent_red else R.color.accent_amber
            )
        )

        binding.btnHealthAskAgy.setOnClickListener {
            confirmIfThinking("发起本机健康诊断") {
                val diagPrompt =
                    "调用 read_app_diagnostics 分析刚刚触发的健康告警（${ev.code}: ${ev.title}），给出原因和排查建议。"
                if (sendPrompt(diagPrompt)) {
                    HealthMonitor.dismissBanner(ev.id)
                }
            }
        }

        binding.btnHealthUpload.setOnClickListener {
            if (AgyRuntimeManager.telemetryReporter.isSending.value) return@setOnClickListener
            val prefs = AgyRuntimeManager.prefs
            if (prefs.githubPat.isBlank()) {
                Toast.makeText(
                    this,
                    "请先在设置中配置 GitHub Token，再上报脱敏诊断至私有仓库",
                    Toast.LENGTH_LONG
                ).show()
                openSettings()
                return@setOnClickListener
            }
            val targetRepo = prefs.telemetryRepo
            MaterialAlertDialogBuilder(this)
                .setTitle("上报脱敏诊断报告？")
                .setMessage("将严格脱敏后的诊断报告上报到私有仓库 $targetRepo？\n系统会先校验该仓库确为 Private 才允许上传。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认上报") { _, _ ->
                    AgyRuntimeManager.launchSendDiagnostics(ev.title, ev)
                    HealthMonitor.dismissBanner(ev.id)
                    Toast.makeText(this, "已开始脱敏上报至 $targetRepo…", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        binding.btnHealthDismiss.setOnClickListener {
            HealthMonitor.dismissBanner(ev.id)
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AgyRuntimeManager.messages.collect { list ->
                        val wasNearBottom = !binding.rvChat.canScrollVertically(1)
                        val shouldScroll = list.isNotEmpty() &&
                            (forceScrollNextUpdate || wasNearBottom || adapter.itemCount == 0)
                        forceScrollNextUpdate = false

                        binding.emptyStateContainer.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        binding.rvChat.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
                        adapter.submitList(list) {
                            if (shouldScroll && list.isNotEmpty()) {
                                binding.rvChat.scrollToPosition(list.size - 1)
                            }
                        }
                    }
                }

                launch {
                    AgyRuntimeManager.sessionState.collect { st ->
                        val isBusy = st is SessionState.Thinking
                        binding.btnSendOrStop.text = if (isBusy) "停止" else "发送"
                        binding.btnSendOrStop.setBackgroundColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (isBusy) R.color.accent_red else R.color.accent_blue
                            )
                        )
                    }
                }

                launch {
                    AgyRuntimeManager.userAvatarLabel.collect { label ->
                        binding.btnUserAvatar.text = label.ifBlank { "A" }
                    }
                }

                launch {
                    AgyRuntimeManager.authStatus.collect { auth ->
                        renderAuthStatus(auth)
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.currentModel,
                        AgyRuntimeManager.availableModels
                    ) { modelId, options ->
                        ModelListParser.displayLabelForModel(modelId, options)
                    }.collect { label ->
                        binding.chipModel.text = "✦ $label ▾"
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.currentModel,
                        AgyRuntimeManager.currentEffort,
                        AgyRuntimeManager.availableModels
                    ) { modelId, effort, options ->
                        Triple(modelId, effort, options)
                    }.collect { (modelId, effort, options) ->
                        if (ModelListParser.hasEmbeddedEffortSuffix(modelId)) {
                            binding.chipEffort.text = "推理: 内置"
                            binding.chipEffort.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.text_muted)
                            )
                        } else {
                            val effective = ModelListParser.coerceEffortForModel(
                                modelId,
                                effort,
                                options
                            )
                            binding.chipEffort.text =
                                "推理: ${ModelListParser.displayLabelForEffort(effective)} ▾"
                            binding.chipEffort.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
                            )
                        }
                    }
                }

                launch {
                    AgyRuntimeManager.executionMode.collect { mode ->
                        renderExecutionMode(mode)
                    }
                }

                launch {
                    AgyRuntimeManager.activeProject.collect { project ->
                        if (project.isNotBlank()) {
                            binding.tvActiveProjectChip.visibility = View.VISIBLE
                            binding.tvActiveProjectChip.text = "📁 $project"
                        } else {
                            binding.tvActiveProjectChip.visibility = View.GONE
                        }
                        binding.tvDrawerActiveProject.text =
                            "项目：${project.ifBlank { "默认项目" }}"
                    }
                }

                launch {
                    AgyRuntimeManager.isSyncingSessions.collect { syncing ->
                        binding.btnRefreshSessions.isEnabled = !syncing
                        binding.btnRefreshSessions.text = if (syncing) "同步中" else "同步"
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.sessionStore.sessions,
                        AgyRuntimeManager.conversationId,
                        searchQuery
                    ) { sessions, activeId, query ->
                        Triple(sessions, activeId, query)
                    }.collect { (sessions, activeId, query) ->
                        val filtered = if (query.isBlank()) {
                            sessions
                        } else {
                            sessions.filter { rec ->
                                rec.title.contains(query, ignoreCase = true) ||
                                    rec.project.contains(query, ignoreCase = true) ||
                                    rec.id.contains(query, ignoreCase = true)
                            }
                        }
                        drawerAdapter.activeSessionId = activeId
                        drawerAdapter.submitList(filtered)
                        if (filtered.isEmpty()) {
                            binding.tvDrawerEmpty.visibility = View.VISIBLE
                            binding.tvDrawerEmpty.text = if (query.isNotBlank()) {
                                "未找到匹配「$query」的对话"
                            } else {
                                "暂无本机对话\n开始聊天后自动保存，或点击下方打开云端 Remote Hub"
                            }
                        } else {
                            binding.tvDrawerEmpty.visibility = View.GONE
                        }
                    }
                }

                launch {
                    ApprovalGate.pendingApproval.collect { req ->
                        renderPendingApproval(req)
                    }
                }

                launch {
                    CrashGuard.isSafeMode.collect { safeMode ->
                        binding.bannerSafeMode.visibility = if (safeMode) View.VISIBLE else View.GONE
                    }
                }

                launch {
                    HealthMonitor.activeBanner.collect { ev ->
                        renderHealthBanner(ev)
                    }
                }

                launch {
                    AgyRuntimeManager.telemetryReporter.isSending.collect { sending ->
                        binding.btnHealthUpload.isEnabled = !sending
                    }
                }

                launch {
                    AgyRuntimeManager.selfUpdater.isBusy.collect { busy ->
                        binding.btnSafeRollback.isEnabled = !busy
                    }
                }

                launch {
                    AgyRuntimeManager.selfUpdater.manualInstallEvents.collect { apkFile ->
                        ApkInstallHelper.launchManualInstall(this@MainActivity, apkFile)
                    }
                }

                launch {
                    AgyRuntimeManager.pluginStore.quickPrompts.collect { customPrompts ->
                        renderQuickPrompts(customPrompts)
                    }
                }

                launch {
                    AgyRuntimeManager.pluginStore.miniApps.collect { apps ->
                        binding.btnDrawerMiniApps.text = "🧩 扩展面板 (${apps.size})"
                    }
                }

                launch {
                    AgyRuntimeManager.pluginStore.openMiniAppEvents.collect { slug ->
                        MiniAppActivity.launch(this@MainActivity, slug)
                    }
                }
            }
        }
    }

    companion object {
        private val DEFAULT_QUICK_PROMPTS = listOf(
            "检查手机状态" to "调用 device_info 和 shizuku_status，汇报这台三星手机的 CPU、内存、电量和 Shizuku ADB 权限状态。",
            "验证 uid=2000 权限" to "用 shizuku_shell 运行 `id && uname -a && getprop ro.product.model`，确认 Antigravity 已获得 ADB 高权限。",
            "查看占用最高的进程" to "用 shizuku_shell 执行 `top -b -n 1 | head -n 25`，总结当前三星手机 CPU 和内存占用最高的进程。",
            "抓取当前屏幕 UI" to "调用 screen_inspect (mode=ui_tree) 分析当前屏幕上的界面元素。",
            "列出已安装第三方 App" to "调用 manage_apps (action=list, third_party_only=true) 统计我手机上安装了多少第三方应用并列出前 20 个。"
        )
    }
}
