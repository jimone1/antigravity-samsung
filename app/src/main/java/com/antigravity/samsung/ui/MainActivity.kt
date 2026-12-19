package com.antigravity.samsung.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ActivityMainBinding
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.ApprovalGate
import com.antigravity.samsung.runtime.AuthStatus
import com.antigravity.samsung.runtime.ExecutionMode
import com.antigravity.samsung.runtime.PendingToolApproval
import com.antigravity.samsung.runtime.SessionState
import com.antigravity.samsung.shizuku.ShizukuBridge
import com.antigravity.samsung.shizuku.ShizukuState
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ChatAdapter
    private var forceScrollNextUpdate = false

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
        setupChatList()
        setupQuickPrompts()
        setupActions()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshState()
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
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

    private fun setupQuickPrompts() {
        val prompts = listOf(
            "检查手机状态" to "调用 device_info 和 shizuku_status，汇报这台三星手机的 CPU、内存、电量和 Shizuku ADB 权限状态。",
            "验证 uid=2000 权限" to "用 shizuku_shell 运行 `id && uname -a && getprop ro.product.model`，确认 Antigravity 已获得 ADB 高权限。",
            "查看占用最高的进程" to "用 shizuku_shell 执行 `top -b -n 1 | head -n 25`，总结当前三星手机 CPU 和内存占用最高的进程。",
            "抓取当前屏幕 UI" to "调用 screen_inspect (mode=ui_tree) 分析当前屏幕上的界面元素。",
            "列出已安装第三方 App" to "调用 manage_apps (action=list, third_party_only=true) 统计我手机上安装了多少第三方应用并列出前 20 个。"
        )

        binding.chipGroupQuickPrompts.removeAllViews()
        for ((label, prompt) in prompts) {
            val chip = Chip(this).apply {
                text = label
                isCheckable = false
                setChipBackgroundColorResource(R.color.bg_surface_elevated)
                setChipStrokeColorResource(R.color.stroke_subtle)
                chipStrokeWidth = resources.displayMetrics.density
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setOnClickListener { sendPrompt(prompt) }
            }
            binding.chipGroupQuickPrompts.addView(chip)
        }
    }

    private fun setupActions() {
        binding.btnSettings.setOnClickListener { openSettings() }
        binding.btnQuickLogin.setOnClickListener { openSettings() }
        binding.pillAuth.setOnClickListener { openSettings() }
        binding.pillMcp.setOnClickListener { openSettings() }

        binding.pillMode.setOnClickListener { toggleExecutionMode() }
        binding.pillShizuku.setOnClickListener { handleShizukuTap() }
        binding.btnQuickAuthorizeShizuku.setOnClickListener { handleShizukuTap() }

        binding.btnNewChat.setOnClickListener {
            AgyRuntimeManager.newConversation()
            Toast.makeText(this, "已开启新对话", Toast.LENGTH_SHORT).show()
        }

        binding.btnSendOrStop.setOnClickListener {
            if (AgyRuntimeManager.sessionState.value is SessionState.Thinking) {
                AgyRuntimeManager.stopSession()
            } else {
                submitComposer()
            }
        }
    }

    private fun toggleExecutionMode() {
        if (AgyRuntimeManager.executionMode.value == ExecutionMode.TURBO) {
            AgyRuntimeManager.setExecutionMode(ExecutionMode.REQUEST_REVIEW)
            Toast.makeText(
                this,
                "Request Review 模式：高危/Shizuku 工具调用将请求确认",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("切换到 Turbo Mode？")
            .setMessage("开启 Turbo Mode 后，Shizuku 高权限命令和本地写入将自动放行；重启 App 后会自动恢复为 Request Review。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认开启") { _, _ ->
                AgyRuntimeManager.setExecutionMode(ExecutionMode.TURBO)
                Toast.makeText(
                    this,
                    "Turbo Mode 模式：本次运行期间工具调用将自动放行",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    private fun submitComposer() {
        val text = binding.etPrompt.text?.toString().orEmpty()
        if (text.isBlank()) return
        if (sendPrompt(text)) {
            binding.etPrompt.setText("")
        }
    }

    private fun handleShizukuTap() {
        when (ShizukuBridge.state.value) {
            is ShizukuState.PermissionDenied -> {
                ShizukuBridge.requestPermission()
            }
            is ShizukuState.Ready -> {
                Toast.makeText(this, "Shizuku ADB 权限已连接！", Toast.LENGTH_SHORT).show()
            }
            is ShizukuState.NotInstalled -> {
                Toast.makeText(this, "请先安装 Shizuku 并通过无线调试启动", Toast.LENGTH_LONG).show()
                openSettings()
            }
            is ShizukuState.NotRunning -> {
                Toast.makeText(this, "请先打开 Shizuku App 并通过无线调试启动服务", Toast.LENGTH_LONG).show()
                openSettings()
            }
            else -> openSettings()
        }
    }

    private fun sendPrompt(prompt: String): Boolean {
        if (AgyRuntimeManager.authStatus.value is AuthStatus.SignedOut) {
            Toast.makeText(this, "请先在「权限 / 登录」中完成 Google 登录或配置 Gemini API Key", Toast.LENGTH_LONG).show()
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
                binding.pillMode.text = "🛡 Request Review"
                binding.pillMode.setTextColor(ContextCompat.getColor(this, R.color.accent_mint))
            }
            ExecutionMode.TURBO -> {
                binding.pillMode.text = "⚡ Turbo Mode"
                binding.pillMode.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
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
        when (auth) {
            is AuthStatus.Checking -> {
                binding.pillAuth.text = "认证检测中…"
                binding.pillAuth.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
            is AuthStatus.SignedIn -> {
                binding.pillAuth.text = "✓ ${auth.detail.take(18)}"
                binding.pillAuth.setTextColor(ContextCompat.getColor(this, R.color.accent_mint))
                binding.btnQuickLogin.visibility = View.GONE
            }
            is AuthStatus.SignedOut -> {
                binding.pillAuth.text = "未登录 (点此配置)"
                binding.pillAuth.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                binding.btnQuickLogin.visibility = View.VISIBLE
            }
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
                        binding.pillSession.text = "● ${st.label()}"
                        val colorRes = when (st) {
                            is SessionState.Ready -> R.color.accent_mint
                            is SessionState.Thinking -> R.color.accent_amber
                            is SessionState.Error -> R.color.accent_red
                            is SessionState.Idle -> R.color.text_secondary
                        }
                        binding.pillSession.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))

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
                    AgyRuntimeManager.executionMode.collect { mode ->
                        renderExecutionMode(mode)
                    }
                }

                launch {
                    ApprovalGate.pendingApproval.collect { req ->
                        renderPendingApproval(req)
                    }
                }

                launch {
                    ShizukuBridge.state.collect { sh ->
                        binding.pillShizuku.text = sh.shortLabel()
                        val colorRes = when (sh) {
                            is ShizukuState.Ready -> R.color.accent_mint
                            is ShizukuState.Connecting, is ShizukuState.PermissionDenied -> R.color.accent_amber
                            else -> R.color.accent_red
                        }
                        binding.pillShizuku.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
                        binding.btnQuickAuthorizeShizuku.visibility =
                            if (sh is ShizukuState.Ready) View.GONE else View.VISIBLE
                    }
                }

                launch {
                    AgyRuntimeManager.authStatus.collect { auth ->
                        renderAuthStatus(auth)
                    }
                }

                launch {
                    AgyRuntimeManager.mcpPort.collect { port ->
                        binding.pillMcp.text = if (port > 0) "MCP :$port" else "MCP 启动中…"
                    }
                }

                launch {
                    AgyRuntimeManager.agyVersion.collect { ver ->
                        binding.tvSubtitle.text = "原生 ARM64 ($ver) • Shizuku MCP"
                    }
                }
            }
        }
    }
}
