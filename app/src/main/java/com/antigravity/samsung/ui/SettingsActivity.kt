package com.antigravity.samsung.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ActivitySettingsBinding
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.AppPreferences
import com.antigravity.samsung.runtime.AuthMode
import com.antigravity.samsung.runtime.AuthStatus
import com.antigravity.samsung.runtime.DiagnosticLog
import com.antigravity.samsung.runtime.ExecutionMode
import com.antigravity.samsung.runtime.HealthMonitor
import com.antigravity.samsung.runtime.OAuthLoginState
import com.antigravity.samsung.runtime.ReleaseInfo
import com.antigravity.samsung.shizuku.ShizukuBridge
import com.antigravity.samsung.shizuku.ShizukuState
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var currentOAuthUrl: String? = null
    private var isCheckingRelease: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        populateInitialFields()
        setupListeners()
        observeStates()
        if (savedInstanceState == null) {
            AgyRuntimeManager.refreshRemoteControlStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshState()
        updatePermissionButtons()
    }

    override fun onDestroy() {
        if (isFinishing) {
            AgyRuntimeManager.cancelOAuthLogin()
        }
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun populateInitialFields() {
        val prefs = AgyRuntimeManager.prefs
        if (prefs.authMode == AuthMode.GEMINI_API_KEY) {
            binding.rbApiKey.isChecked = true
            binding.panelOAuth.visibility = View.GONE
            binding.panelApiKey.visibility = View.VISIBLE
        } else {
            binding.rbOAuth.isChecked = true
            binding.panelOAuth.visibility = View.VISIBLE
            binding.panelApiKey.visibility = View.GONE
        }

        binding.etGeminiApiKey.setText(prefs.geminiApiKey)
        binding.etGeminiBaseUrl.setText(prefs.geminiBaseUrl)
        binding.etWorkspacePath.setText(prefs.workspacePath)

        binding.rgExecutionMode.check(
            if (AgyRuntimeManager.executionMode.value == ExecutionMode.TURBO) {
                R.id.rbTurboMode
            } else {
                R.id.rbRequestReview
            }
        )

        binding.etGithubRepo.setText(prefs.githubRepo)
        binding.etGithubPat.setText(prefs.githubPat)
        binding.etTelemetryRepo.setText(prefs.telemetryRepo)
        binding.switchAutoTelemetry.isChecked = prefs.autoReportDiagnostics
        updatePermissionButtons()
    }

    private fun updatePermissionButtons() {
        val hasAllFiles = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true
        binding.btnStoragePerm.text = if (hasAllFiles) "✓ 已有所有文件权限" else "授予所有文件权限"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        binding.btnBatteryExempt.text = if (ignoring) "✓ 已取消电池限制" else "取消三星电池限制"
    }

    private fun updateSelfUpdateButtons() {
        val enabled = !isCheckingRelease && !AgyRuntimeManager.selfUpdater.isBusy.value
        binding.btnCheckUpdate.isEnabled = enabled
        binding.btnInstallUpdate.isEnabled = enabled
        binding.btnRollbackApk.isEnabled = enabled
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.rgAuthMode.setOnCheckedChangeListener { _, checkedId ->
            val isApi = checkedId == R.id.rbApiKey
            binding.panelOAuth.visibility = if (isApi) View.GONE else View.VISIBLE
            binding.panelApiKey.visibility = if (isApi) View.VISIBLE else View.GONE
            val mode = if (isApi) AuthMode.GEMINI_API_KEY else AuthMode.OAUTH
            AgyRuntimeManager.switchAuthMode(mode)
        }

        binding.btnStartOAuth.setOnClickListener {
            AgyRuntimeManager.startOAuthLogin()
        }

        binding.btnOpenOAuthUrl.setOnClickListener {
            val url = currentOAuthUrl ?: return@setOnClickListener
            openUrlInBrowser(url)
        }

        binding.btnSubmitOAuthCode.setOnClickListener {
            val code = binding.etOAuthCode.text?.toString().orEmpty().trim()
            if (code.isEmpty()) {
                Toast.makeText(this, "请先粘贴 Google 授权码", Toast.LENGTH_SHORT).show()
            } else {
                AgyRuntimeManager.submitOAuthCode(code)
            }
        }

        binding.btnCancelOAuth.setOnClickListener {
            AgyRuntimeManager.cancelOAuthLogin()
        }

        binding.btnLogout.setOnClickListener {
            lifecycleScope.launch {
                val msg = AgyRuntimeManager.logout()
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnSaveApiKey.setOnClickListener {
            val apiKey = binding.etGeminiApiKey.text?.toString().orEmpty().trim()
            val baseUrl = binding.etGeminiBaseUrl.text?.toString().orEmpty().trim()
            if (!AppPreferences.isValidBaseUrl(baseUrl)) {
                Toast.makeText(
                    this,
                    "自定义 Base URL 仅支持 https://（禁止明文 http://）",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            AgyRuntimeManager.saveApiKeyConfig(apiKey, baseUrl)
            Toast.makeText(this, "已保存 Gemini API Key 配置", Toast.LENGTH_SHORT).show()
        }

        binding.btnAuthorizeShizuku.setOnClickListener { handleShizukuTap() }

        binding.btnTestShizuku.setOnClickListener {
            binding.tvShizukuTestOutput.visibility = View.VISIBLE
            binding.tvShizukuTestOutput.text = "正在通过 Shizuku 执行 `id && uname -a`…"
            lifecycleScope.launch {
                val res = ShizukuBridge.exec("id && uname -a && getprop ro.product.model", null, 15)
                if (isFinishing || isDestroyed) return@launch
                val summary = buildString {
                    appendLine("exit=${res.exitCode} uid=${res.uid} (${res.durationMs}ms)")
                    if (res.stdout.isNotBlank()) appendLine(res.stdout.trim())
                    if (res.stderr.isNotBlank()) appendLine("stderr: ${res.stderr.trim()}")
                }
                binding.tvShizukuTestOutput.text = summary.trim()
            }
        }

        binding.btnStoragePerm.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30) {
                runCatching {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                Toast.makeText(this, "当前 Android 版本已默认支持外部存储访问", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnBatteryExempt.setOnClickListener {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.rgExecutionMode.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rbTurboMode) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("启用 Turbo Mode？")
                    .setMessage("Turbo Mode 仅在本次 App 运行期间生效（Shizuku 高权限命令和本地写入将自动放行），重启 App 后会自动恢复为 Request Review。点击下方「保存配置」后生效。")
                    .setPositiveButton("确定选择", null)
                    .setNegativeButton("取消") { _, _ ->
                        binding.rgExecutionMode.check(R.id.rbRequestReview)
                    }
                    .setOnCancelListener {
                        binding.rgExecutionMode.check(R.id.rbRequestReview)
                    }
                    .show()
            }
        }

        binding.btnSaveRuntimeConfig.setOnClickListener {
            val workspace = binding.etWorkspacePath.text?.toString().orEmpty()
            val mode = if (binding.rgExecutionMode.checkedRadioButtonId == R.id.rbTurboMode) {
                ExecutionMode.TURBO
            } else {
                ExecutionMode.REQUEST_REVIEW
            }
            AgyRuntimeManager.applySettingsAndRestart(workspace, mode)
            updateBinarySummary(AgyRuntimeManager.agyVersion.value, AgyRuntimeManager.mcpPort.value)
            val saveMsg = if (mode == ExecutionMode.TURBO) {
                "工作目录已保存（Turbo Mode 仅本次运行生效，重启后自动恢复 Request Review）"
            } else {
                "工作目录配置已保存，下次发送消息将按新目录启动 agy"
            }
            Toast.makeText(this, saveMsg, Toast.LENGTH_SHORT).show()
        }

        // Card 4: Remote Hub & Bidirectional Remote Control
        binding.btnOpenRemoteHub.setOnClickListener {
            openUrlInBrowser(AppPreferences.REMOTE_HUB_URL)
        }

        binding.btnRefreshRemoteControl.setOnClickListener {
            if (AgyRuntimeManager.isRemoteControlBusy.value) return@setOnClickListener
            AgyRuntimeManager.refreshRemoteControlStatus()
        }

        binding.btnToggleRemoteControl.setOnClickListener {
            if (AgyRuntimeManager.isRemoteControlBusy.value) return@setOnClickListener
            if (AgyRuntimeManager.isRemoteControlRunning.value) {
                AgyRuntimeManager.stopRemoteControl()
                Toast.makeText(this, "正在停止本机 Remote Control…", Toast.LENGTH_SHORT).show()
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle("开启本机 Remote Control？")
                    .setMessage("开启后，登录同一 Google 账号的电脑/网页端将可以远程控制这台三星手机上的 Antigravity。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认开启") { _, _ ->
                        AgyRuntimeManager.startRemoteControl()
                        Toast.makeText(this, "正在开启本机 Remote Control…", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
        }

        // Card 5: Self-Upgrade & Dynamic Plugins
        binding.btnResetPlugins.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("清空全部自定义扩展？")
                .setMessage("将删除所有自定义工具、快捷指令和本地 Mini-App 面板，且无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清空") { _, _ ->
                    AgyRuntimeManager.resetAllPlugins()
                    Toast.makeText(this, "已清空全部自定义扩展", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        binding.btnSaveSelfUpdateConfig.setOnClickListener {
            val repo = binding.etGithubRepo.text?.toString().orEmpty().trim()
            val pat = binding.etGithubPat.text?.toString().orEmpty().trim()
            if (AgyRuntimeManager.saveSelfUpdateConfig(repo, pat)) {
                Toast.makeText(this, "已保存 GitHub 仓库与 Token 配置", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    "仓库格式无效，请使用 owner/repo（例如 ${AppPreferences.DEFAULT_GITHUB_REPO}）",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkLatestReleaseUi()
        }

        binding.btnInstallUpdate.setOnClickListener {
            startInstallUpdateFlow()
        }

        binding.btnRollbackApk.setOnClickListener {
            startRollbackFlow()
        }

        // Card 6: Diagnostics & Live Logs
        binding.btnSaveTelemetryConfig.setOnClickListener {
            val repo = binding.etTelemetryRepo.text?.toString().orEmpty().trim()
            val autoReport = binding.switchAutoTelemetry.isChecked
            if (AgyRuntimeManager.saveTelemetryConfig(repo, autoReport)) {
                val msg = if (autoReport && AgyRuntimeManager.prefs.githubPat.isBlank()) {
                    "已保存诊断配置（提醒：请在上方卡片 5 同时保存 GitHub Token，自动上报才会生效）"
                } else {
                    "已保存私有诊断上报配置"
                }
                Toast.makeText(
                    this,
                    msg,
                    if (autoReport && AgyRuntimeManager.prefs.githubPat.isBlank()) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "诊断仓库格式无效，请使用 owner/repo（例如 ${AppPreferences.DEFAULT_TELEMETRY_REPO}）",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnSendDiagnosticsNow.setOnClickListener {
            if (AgyRuntimeManager.telemetryReporter.isSending.value) return@setOnClickListener
            if (AgyRuntimeManager.prefs.githubPat.isBlank()) {
                Toast.makeText(
                    this,
                    "请先在上方卡片 5 配置 GitHub Token（需对目标私有仓具有 Issues 写入权限）",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            val targetRepo = AgyRuntimeManager.prefs.telemetryRepo
            MaterialAlertDialogBuilder(this)
                .setTitle("立即上报脱敏诊断？")
                .setMessage("将脱敏后的健康快照与最近日志发送到私有仓库 $targetRepo？系统会先校验该仓库确为 Private 才上传。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认上报") { _, _ ->
                    AgyRuntimeManager.launchSendDiagnostics("手动上报实时诊断")
                    Toast.makeText(this, "已开始脱敏上报至 $targetRepo…", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        binding.btnProbeBinary.setOnClickListener {
            if (!binding.btnProbeBinary.isEnabled) return@setOnClickListener
            lifecycleScope.launch {
                binding.btnProbeBinary.isEnabled = false
                binding.btnProbeBinary.text = "自检中…"
                val summary = try {
                    AgyRuntimeManager.runOnDeviceSmokeTest()
                } finally {
                    if (!isDestroyed) {
                        binding.btnProbeBinary.isEnabled = true
                        binding.btnProbeBinary.text = "端到端自检"
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                MaterialAlertDialogBuilder(this@SettingsActivity)
                    .setTitle("本机端到端自检结果")
                    .setMessage(summary)
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("复制结果") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Antigravity Smoke Test", summary)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                        cm.setPrimaryClip(clip)
                        Toast.makeText(this@SettingsActivity, "已复制自检结果", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
        }

        binding.btnCopyLogs.setOnClickListener {
            val lines = DiagnosticLog.lines.value
            val logs = lines.joinToString("\n")
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Antigravity Diagnostics", logs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            Toast.makeText(this, "已复制 ${lines.size} 行诊断日志", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            DiagnosticLog.clear()
        }
    }

    private fun checkLatestReleaseUi() {
        if (isCheckingRelease || AgyRuntimeManager.selfUpdater.isBusy.value) return
        lifecycleScope.launch {
            isCheckingRelease = true
            updateSelfUpdateButtons()
            try {
                val res = AgyRuntimeManager.selfUpdater.checkLatestRelease()
                if (isFinishing || isDestroyed) return@launch
                res.onSuccess { info ->
                    Toast.makeText(this@SettingsActivity, "检测到版本 ${info.tag}", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this@SettingsActivity,
                        "检查更新失败：${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isCheckingRelease = false
                if (!isDestroyed) {
                    updateSelfUpdateButtons()
                }
            }
        }
    }

    private fun startInstallUpdateFlow() {
        if (isCheckingRelease || AgyRuntimeManager.selfUpdater.isBusy.value) return
        lifecycleScope.launch {
            isCheckingRelease = true
            updateSelfUpdateButtons()
            val release: ReleaseInfo? = try {
                AgyRuntimeManager.selfUpdater.latestRelease.value
                    ?: AgyRuntimeManager.selfUpdater.checkLatestRelease().getOrNull()
            } finally {
                isCheckingRelease = false
                if (!isDestroyed) {
                    updateSelfUpdateButtons()
                }
            }

            if (isFinishing || isDestroyed) return@launch

            if (release == null) {
                Toast.makeText(this@SettingsActivity, "未能获取最新版本信息，请先检查更新", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (release.apkDownloadUrl.isNullOrBlank()) {
                Toast.makeText(this@SettingsActivity, "版本 ${release.tag} 未包含可下载的 APK 文件", Toast.LENGTH_LONG).show()
                return@launch
            }

            val shaNote = release.expectedSha256
                ?: "缺失（安装器将拒绝无 SHA-256 校验值的包）"
            MaterialAlertDialogBuilder(this@SettingsActivity)
                .setTitle("确认下载并升级到 ${release.tag}？")
                .setMessage(
                    "版本：${release.tag} (${release.title})\n" +
                    "SHA-256：$shaNote\n\n" +
                    "安装前会自动校验 SHA-256、包名与签名证书，并备份当前版本。"
                )
                .setNegativeButton("取消", null)
                .setPositiveButton("下载并升级") { _, _ ->
                    AgyRuntimeManager.launchSelfUpgrade(release)
                    Toast.makeText(
                        this@SettingsActivity,
                        "已开始后台下载与校验，返回主界面不会中断",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
        }
    }

    private fun startRollbackFlow() {
        if (isCheckingRelease || AgyRuntimeManager.selfUpdater.isBusy.value) return
        if (!AgyRuntimeManager.selfUpdater.hasRollbackApk()) {
            Toast.makeText(this, "当前没有可回滚的上一版本 APK 备份", Toast.LENGTH_LONG).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("回滚到上一版本？")
            .setMessage("将校验本地备份 APK 的 SHA-256 与签名，并通过 Shizuku 或系统安装器尝试恢复上一版本。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始回滚") { _, _ ->
                AgyRuntimeManager.launchRollback()
                Toast.makeText(this, "已开始回滚校验与安装，请稍候…", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun handleShizukuTap() {
        when (ShizukuBridge.state.value) {
            is ShizukuState.NotInstalled -> {
                Toast.makeText(
                    this,
                    "未检测到 Shizuku，请在 Google Play / GitHub 安装并开启无线调试",
                    Toast.LENGTH_LONG
                ).show()
            }
            is ShizukuState.NotRunning -> {
                Toast.makeText(
                    this,
                    "请先打开 Shizuku App 并通过「无线调试」启动服务",
                    Toast.LENGTH_LONG
                ).show()
                val launchIntent = packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
                if (launchIntent != null) startActivity(launchIntent)
            }
            is ShizukuState.Ready -> {
                Toast.makeText(this, "Shizuku ADB 权限已连接！", Toast.LENGTH_SHORT).show()
            }
            else -> {
                ShizukuBridge.requestPermission()
            }
        }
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

    private fun renderAuthStatus(st: AuthStatus) {
        when (st) {
            is AuthStatus.Checking -> {
                binding.tvAuthStatus.text = "当前状态：检测中…"
                binding.tvAuthStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
            is AuthStatus.SignedIn -> {
                binding.tvAuthStatus.text = "当前状态：✓ ${st.detail}"
                binding.tvAuthStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_mint))
            }
            is AuthStatus.SignedOut -> {
                binding.tvAuthStatus.text = "当前状态：未登录（${st.detail}）"
                binding.tvAuthStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
        }
    }

    private fun renderOAuthState(st: OAuthLoginState) {
        when (st) {
            is OAuthLoginState.Idle -> {
                currentOAuthUrl = null
                binding.tvOAuthStatus.visibility = View.GONE
                binding.btnOpenOAuthUrl.visibility = View.GONE
                binding.panelOAuthCode.visibility = View.GONE
                binding.btnCancelOAuth.visibility = View.GONE
            }
            is OAuthLoginState.Launching -> {
                currentOAuthUrl = null
                binding.tvOAuthStatus.visibility = View.VISIBLE
                binding.tvOAuthStatus.text = "正在启动 `agy login --no-browser` 生成授权链接…"
                binding.btnOpenOAuthUrl.visibility = View.GONE
                binding.panelOAuthCode.visibility = View.GONE
                binding.btnCancelOAuth.visibility = View.VISIBLE
            }
            is OAuthLoginState.WaitingForCode -> {
                currentOAuthUrl = st.authUrl
                binding.tvOAuthStatus.visibility = View.VISIBLE
                binding.tvOAuthStatus.text = "步骤 1：点击下方按钮在浏览器完成 Google 登录\n步骤 2：复制页面上的授权码粘贴到下方并提交\n\nURL: ${st.authUrl}"
                binding.btnOpenOAuthUrl.visibility = View.VISIBLE
                binding.panelOAuthCode.visibility = View.VISIBLE
                binding.btnCancelOAuth.visibility = View.VISIBLE
            }
            is OAuthLoginState.Verifying -> {
                binding.tvOAuthStatus.visibility = View.VISIBLE
                binding.tvOAuthStatus.text = "正在向 Google 校验授权码…"
                binding.btnOpenOAuthUrl.visibility = View.GONE
                binding.panelOAuthCode.visibility = View.GONE
                binding.btnCancelOAuth.visibility = View.VISIBLE
            }
            is OAuthLoginState.Success -> {
                currentOAuthUrl = null
                binding.etOAuthCode.setText("")
                binding.tvOAuthStatus.visibility = View.VISIBLE
                binding.tvOAuthStatus.text = "✓ ${st.message}"
                binding.btnOpenOAuthUrl.visibility = View.GONE
                binding.panelOAuthCode.visibility = View.GONE
                binding.btnCancelOAuth.visibility = View.GONE
            }
            is OAuthLoginState.Failed -> {
                currentOAuthUrl = null
                binding.tvOAuthStatus.visibility = View.VISIBLE
                binding.tvOAuthStatus.text = "✗ ${st.message}"
                binding.btnOpenOAuthUrl.visibility = View.GONE
                binding.panelOAuthCode.visibility = View.GONE
                binding.btnCancelOAuth.visibility = View.GONE
            }
        }
    }

    private fun renderShizukuDetail(sh: ShizukuState) {
        binding.tvShizukuDetail.text = when (sh) {
            is ShizukuState.Ready ->
                "✓ 已连接 Shizuku（uid=${sh.uid}, v${sh.shizukuVersion}），Antigravity 可直接调用 ADB 级 shell！"
            is ShizukuState.PermissionDenied ->
                "Shizuku 已运行，请点击下方「授权 Shizuku」授予本 App ADB 权限。"
            is ShizukuState.NotRunning ->
                "检测到已安装 Shizuku，但服务未运行。请先在 Shizuku 中开启「通过无线调试启动」。"
            is ShizukuState.NotInstalled ->
                "未检测到 Shizuku App。安装 Shizuku 后即可免 Root 给 Antigravity 提供 ADB shell 权限。"
            is ShizukuState.Connecting ->
                "正在绑定 Shizuku UserService…"
            is ShizukuState.Error ->
                "Shizuku 异常：${sh.message}"
        }
    }

    private fun updateBinarySummary(ver: String, port: Int) {
        val bin = AgyRuntimeManager.agyBinaryFile()
        val mcpLine = if (port > 0) "http://127.0.0.1:$port/mcp" else "启动中…"
        binding.tvBinarySummary.text =
            "Binary: ${bin.absolutePath} (exists=${bin.exists()}, version=$ver)\n" +
            "MCP: $mcpLine\n" +
            "Workspace: ${AgyRuntimeManager.workspaceDir().absolutePath}"
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AgyRuntimeManager.authStatus.collect { st ->
                        renderAuthStatus(st)
                    }
                }

                launch {
                    AgyRuntimeManager.oauthState.collect { st ->
                        renderOAuthState(st)
                    }
                }

                launch {
                    ShizukuBridge.state.collect { sh ->
                        renderShizukuDetail(sh)
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.isRemoteControlRunning,
                        AgyRuntimeManager.remoteControlStatus
                    ) { running, status ->
                        running to status
                    }.collect { (running, status) ->
                        val header = if (running) "● 运行中" else "○ 未运行"
                        binding.tvRemoteControlStatus.text = "$header\n$status".trim()
                        binding.btnToggleRemoteControl.text = if (running) {
                            "停止本机 Remote Control"
                        } else {
                            "开启本机 Remote Control"
                        }
                        val tintColor = ContextCompat.getColor(
                            this@SettingsActivity,
                            if (running) R.color.accent_red else R.color.accent_blue
                        )
                        binding.btnToggleRemoteControl.backgroundTintList =
                            ColorStateList.valueOf(tintColor)
                    }
                }

                launch {
                    AgyRuntimeManager.isRemoteControlBusy.collect { busy ->
                        binding.btnToggleRemoteControl.isEnabled = !busy
                        binding.btnRefreshRemoteControl.isEnabled = !busy
                    }
                }

                launch {
                    val store = AgyRuntimeManager.pluginStore
                    combine(
                        store.customTools,
                        store.quickPrompts,
                        store.miniApps
                    ) { _, _, _ ->
                        store.summaryText()
                    }.collect { summary ->
                        binding.tvPluginSummary.text = summary
                    }
                }

                launch {
                    AgyRuntimeManager.selfUpdater.isBusy.collect {
                        updateSelfUpdateButtons()
                    }
                }

                launch {
                    AgyRuntimeManager.selfUpdater.manualInstallEvents.collect { apkFile ->
                        ApkInstallHelper.launchManualInstall(this@SettingsActivity, apkFile)
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.selfUpdater.statusText,
                        AgyRuntimeManager.selfUpdater.latestRelease
                    ) { status, release ->
                        status to release
                    }.collect { (status, release) ->
                        val text = buildString {
                            if (status.isNotBlank()) appendLine(status)
                            if (release != null) {
                                appendLine("版本：${release.tag} (${release.title})")
                                if (release.publishedAt.isNotBlank()) {
                                    appendLine("发布时间：${release.publishedAt}")
                                }
                                appendLine("SHA-256：${release.expectedSha256 ?: "(未声明，无法安全升级)"}")
                                appendLine("APK 链接：${if (release.apkDownloadUrl.isNullOrBlank()) "未找到 APK" else "就绪"}")
                                val notes = release.body.trim().take(240)
                                if (notes.isNotEmpty()) {
                                    appendLine()
                                    append(notes)
                                }
                            }
                        }.trim()
                        if (text.isEmpty()) {
                            binding.tvUpdateStatus.visibility = View.GONE
                        } else {
                            binding.tvUpdateStatus.visibility = View.VISIBLE
                            binding.tvUpdateStatus.text = text
                        }
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.agyVersion,
                        AgyRuntimeManager.mcpPort
                    ) { ver, port -> ver to port }.collect { (ver, port) ->
                        updateBinarySummary(ver, port)
                    }
                }

                launch {
                    HealthMonitor.events.collect {
                        binding.tvHealthSummary.text = HealthMonitor.summaryText()
                    }
                }

                launch {
                    combine(
                        AgyRuntimeManager.telemetryReporter.isSending,
                        AgyRuntimeManager.telemetryReporter.lastStatus
                    ) { sending, status ->
                        sending to status
                    }.collect { (sending, status) ->
                        binding.btnSendDiagnosticsNow.isEnabled = !sending
                        binding.btnSendDiagnosticsNow.text = if (sending) "上报中…" else "立即上报脱敏诊断"
                        if (status.isBlank()) {
                            binding.tvTelemetryStatus.visibility = View.GONE
                        } else {
                            binding.tvTelemetryStatus.visibility = View.VISIBLE
                            binding.tvTelemetryStatus.text = status
                        }
                    }
                }

                launch {
                    DiagnosticLog.lines.collect { lines ->
                        binding.tvDiagnosticsLog.text =
                            if (lines.isEmpty()) "(暂无日志)" else lines.takeLast(80).joinToString("\n")
                    }
                }
            }
        }
    }
}
