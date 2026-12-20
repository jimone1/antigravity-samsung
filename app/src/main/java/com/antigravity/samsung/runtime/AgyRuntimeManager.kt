package com.antigravity.samsung.runtime

import android.content.Context
import android.os.Build
import com.antigravity.samsung.BuildConfig
import com.antigravity.samsung.mcp.McpProtocolHandler
import com.antigravity.samsung.mcp.SamsungMcpServer
import com.antigravity.samsung.mcp.SamsungToolExecutor
import com.antigravity.samsung.shizuku.ShizukuBridge
import com.antigravity.samsung.shizuku.ShizukuState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object AgyRuntimeManager {
    private val SENSITIVE_URL_QUERY_REGEX = Regex("""(https?://[^\s"'<>?]+)\?[^\s"'<>]+""")
    private val SENSITIVE_BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
    private val SENSITIVE_KV_REGEX = Regex("""(?i)\b(token|code|secret|password|key|pairing[_-]?code)\s*[:=]\s*\S+""")
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        DiagnosticLog.log(
            "Runtime",
            "Uncaught coroutine error: ${throwable.javaClass.simpleName}: ${throwable.message}"
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    /** Dedicated single-threaded FIFO dispatcher serializing all SessionStore disk I/O off the main thread. */
    private val sessionIoDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "agy-session-io").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private lateinit var appContext: Context
    lateinit var prefs: AppPreferences
        private set
    lateinit var pluginStore: PluginStore
        private set
    lateinit var selfUpdater: SelfUpdater
        private set
    lateinit var sessionStore: SessionStore
        private set
    lateinit var telemetryReporter: TelemetryReporter
        private set

    private var mcpServer: SamsungMcpServer? = null
    private var toolExecutor: SamsungToolExecutor? = null
    private val oauthFlow = OAuthFlow()

    private val _messages = MutableStateFlow<List<ChatItem>>(emptyList())
    val messages: StateFlow<List<ChatItem>> = _messages.asStateFlow()

    private val _sessionState = MutableStateFlow<SessionState>(SessionState.Idle)
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _authStatus = MutableStateFlow<AuthStatus>(AuthStatus.Checking)
    val authStatus: StateFlow<AuthStatus> = _authStatus.asStateFlow()

    val oauthState: StateFlow<OAuthLoginState>
        get() = oauthFlow.state

    private val _executionMode = MutableStateFlow(ExecutionMode.REQUEST_REVIEW)
    val executionMode: StateFlow<ExecutionMode> = _executionMode.asStateFlow()

    private val _agyVersion = MutableStateFlow("v${BuildConfig.AGY_BUNDLED_VERSION}")
    val agyVersion: StateFlow<String> = _agyVersion.asStateFlow()

    private val _mcpPort = MutableStateFlow(-1)
    val mcpPort: StateFlow<Int> = _mcpPort.asStateFlow()

    private val _conversationId = MutableStateFlow<String?>(null)
    val conversationId: StateFlow<String?> = _conversationId.asStateFlow()

    private val _activeProject = MutableStateFlow("")
    val activeProject: StateFlow<String> = _activeProject.asStateFlow()

    private val _availableModels = MutableStateFlow(ModelListParser.DEFAULT_MODELS)
    val availableModels: StateFlow<List<ModelOption>> = _availableModels.asStateFlow()

    private val _currentModel = MutableStateFlow("")
    val currentModel: StateFlow<String> = _currentModel.asStateFlow()

    private val _currentEffort = MutableStateFlow("")
    val currentEffort: StateFlow<String> = _currentEffort.asStateFlow()

    private val _userAvatarLabel = MutableStateFlow("A")
    val userAvatarLabel: StateFlow<String> = _userAvatarLabel.asStateFlow()

    private val _remoteControlStatus = MutableStateFlow("未检测")
    val remoteControlStatus: StateFlow<String> = _remoteControlStatus.asStateFlow()

    private val _isRemoteControlRunning = MutableStateFlow(false)
    val isRemoteControlRunning: StateFlow<Boolean> = _isRemoteControlRunning.asStateFlow()

    private val _isRemoteControlBusy = MutableStateFlow(false)
    val isRemoteControlBusy: StateFlow<Boolean> = _isRemoteControlBusy.asStateFlow()

    private val _isSyncingSessions = MutableStateFlow(false)
    val isSyncingSessions: StateFlow<Boolean> = _isSyncingSessions.asStateFlow()

    private val remoteControlMutex = Mutex()
    private val syncingSessionsFlag = AtomicBoolean(false)
    private val processLock = Any()

    @Volatile
    private var remoteControlProcess: Process? = null

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeStdin: BufferedWriter? = null

    @Volatile
    private var activeAssistantId: String? = null

    @Volatile
    private var activeTurnTag: String = ""

    @Volatile
    private var lastAgentStepIndex: Int = -1

    @Volatile
    private var turnReceivedResult: Boolean = false

    @Volatile
    private var launchedWithConversationId: Boolean = false

    @Volatile
    private var needsRecycleAfterTurn: Boolean = false

    @Volatile
    private var pendingNewProject: Boolean = false

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            appContext = context.applicationContext
            prefs = AppPreferences(appContext)
            pluginStore = PluginStore(appContext)
            pluginStore.reload(safeMode = CrashGuard.isSafeMode.value)
            selfUpdater = SelfUpdater(appContext, prefs)
            sessionStore = SessionStore(appContext)
            telemetryReporter = TelemetryReporter(
                context = appContext,
                prefs = prefs,
                snapshotProvider = { buildDiagnosticSnapshot() }
            )
            val autoReportHandler: (HealthEvent) -> Unit = { event ->
                if (prefs.autoReportDiagnostics && prefs.githubPat.isNotBlank()) {
                    scope.launch {
                        telemetryReporter.sendReport(
                            reason = event.title,
                            triggerEvent = event,
                            isAuto = true
                        )
                    }
                }
            }
            HealthMonitor.onHighSeverityEvent = autoReportHandler
            _activeProject.value = prefs.activeProject
            val initialModel = prefs.modelOverride.trim().takeIf { ModelListParser.isValidModelId(it) }.orEmpty()
            _currentModel.value = initialModel
            _currentEffort.value = ModelListParser.coerceEffortForModel(
                modelId = initialModel,
                effort = prefs.reasoningEffort.trim().lowercase(Locale.US),
                options = _availableModels.value
            )
            // Always start in REQUEST_REVIEW on cold start; Turbo Mode is memory-only for the current session.
            _executionMode.value = ExecutionMode.REQUEST_REVIEW
            ShizukuBridge.init(appContext)
            initialized = true
        }

        // Replay any startup high-severity event (e.g. CrashGuard UNCAUGHT_CRASH) recorded before init() ran.
        HealthMonitor.activeBanner.value?.let { pendingEvent ->
            if (pendingEvent.severity == HealthSeverity.ERROR ||
                pendingEvent.severity == HealthSeverity.CRITICAL
            ) {
                HealthMonitor.onHighSeverityEvent?.invoke(pendingEvent)
            }
        }

        scope.launch {
            withContext(sessionIoDispatcher) {
                sessionStore.reload()
            }
            selfUpdater.cleanupStalePendingApk()
            prepareFiles()
            ensureMcpStarted()
            syncAgyConfigs()
            probeVersion()
            refreshAuthStatus()
            refreshAvailableModels()
            refreshConversationsFromCli()
        }

        scope.launch {
            pluginStore.customTools.drop(1).collect {
                ensureWorkspaceContextFile()
                scheduleOrRecycleWarmProcess("custom tools update")
            }
        }
    }

    fun buildDiagnosticSnapshot(): String = HealthMonitor.buildRedactedSnapshot(
        appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        agyVersion = _agyVersion.value,
        deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        shizukuStatus = ShizukuBridge.state.value.shortLabel(),
        mcpPort = _mcpPort.value,
        recentLogs = DiagnosticLog.lines.value.takeLast(80)
    )

    fun saveTelemetryConfig(repo: String, autoReport: Boolean): Boolean {
        val trimmed = repo.trim()
        if (!AppPreferences.isValidGithubRepo(trimmed)) {
            return false
        }
        prefs.telemetryRepo = trimmed
        prefs.autoReportDiagnostics = autoReport
        DiagnosticLog.log("Telemetry", "Saved telemetry config (repo=$trimmed, auto=$autoReport)")
        return true
    }

    fun launchSendDiagnostics(reason: String, triggerEvent: HealthEvent? = null) {
        if (!initialized || telemetryReporter.isSending.value) return
        scope.launch {
            telemetryReporter.sendReport(
                reason = reason,
                triggerEvent = triggerEvent,
                isAuto = false
            )
        }
    }

    fun setExecutionMode(mode: ExecutionMode) {
        _executionMode.value = mode
        DiagnosticLog.log("Mode", "Execution mode -> $mode (session-only)")
    }

    fun refreshAvailableModels() {
        if (!initialized) return
        scope.launch {
            val bin = agyBinaryFile()
            if (!bin.exists()) return@launch
            try {
                val res = AgyCli.runAgy(
                    binary = bin,
                    args = listOf("models"),
                    cwd = writableWorkspaceDir(),
                    env = buildEnvironment(),
                    timeoutSeconds = 15
                )
                if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                    val parsed = ModelListParser.parseCliModels(res.stdout)
                    _availableModels.value = parsed
                    val coercedEffort = ModelListParser.coerceEffortForModel(
                        modelId = _currentModel.value,
                        effort = _currentEffort.value,
                        options = parsed
                    )
                    if (coercedEffort != _currentEffort.value) {
                        _currentEffort.value = coercedEffort
                        prefs.reasoningEffort = coercedEffort
                        val convId = _conversationId.value
                        if (!convId.isNullOrBlank()) {
                            val modelSnap = _currentModel.value
                            scope.launch(sessionIoDispatcher) {
                                sessionStore.updateSessionConfig(convId, modelSnap, coercedEffort)
                            }
                        }
                        DiagnosticLog.log(
                            "Models",
                            "Auto-coerced effort to '${coercedEffort.ifBlank { "(default)" }}' for '${_currentModel.value.ifBlank { "(default)" }}'"
                        )
                    }
                    DiagnosticLog.log("Models", "Loaded ${parsed.size} model options from CLI")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                DiagnosticLog.log("Models", "Model list refresh skipped: ${t.message}")
            }
        }
    }

    fun setConversationModel(modelId: String) {
        val trimmed = modelId.trim()
        if (!ModelListParser.isValidModelId(trimmed)) return
        val coercedEffort = ModelListParser.coerceEffortForModel(
            modelId = trimmed,
            effort = _currentEffort.value,
            options = _availableModels.value
        )
        val unchanged = _currentModel.value == trimmed &&
            _currentEffort.value == coercedEffort &&
            prefs.modelOverride == trimmed &&
            prefs.reasoningEffort == coercedEffort
        _currentModel.value = trimmed
        _currentEffort.value = coercedEffort
        prefs.modelOverride = trimmed
        prefs.reasoningEffort = coercedEffort
        val convId = _conversationId.value
        if (!convId.isNullOrBlank()) {
            scope.launch(sessionIoDispatcher) {
                sessionStore.updateSessionConfig(convId, trimmed, coercedEffort)
            }
        }
        if (!unchanged) {
            DiagnosticLog.log(
                "Runtime",
                "Conversation model -> ${trimmed.ifBlank { "(default)" }} (effort=${coercedEffort.ifBlank { "default" }})"
            )
            scheduleOrRecycleWarmProcess("model change")
        }
    }

    fun setConversationEffort(effort: String) {
        val trimmed = effort.trim().lowercase(Locale.US)
        if (trimmed !in ModelListParser.VALID_EFFORTS) return
        val coerced = ModelListParser.coerceEffortForModel(
            modelId = _currentModel.value,
            effort = trimmed,
            options = _availableModels.value
        )
        val unchanged = _currentEffort.value == coerced && prefs.reasoningEffort == coerced
        _currentEffort.value = coerced
        prefs.reasoningEffort = coerced
        val convId = _conversationId.value
        if (!convId.isNullOrBlank()) {
            val modelSnap = _currentModel.value
            scope.launch(sessionIoDispatcher) {
                sessionStore.updateSessionConfig(convId, modelSnap, coerced)
            }
        }
        if (!unchanged) {
            DiagnosticLog.log("Runtime", "Conversation effort -> ${coerced.ifBlank { "(default)" }}")
            scheduleOrRecycleWarmProcess("effort change")
        }
    }

    fun selectProject(projectName: String, createNew: Boolean = false) {
        val trimmed = projectName.trim()
        if (trimmed.isNotEmpty()) {
            if (!SessionStore.isValidProjectName(trimmed)) return
            scope.launch(sessionIoDispatcher) {
                sessionStore.addProject(trimmed)
            }
        }
        stopSession()
        _conversationId.value = null
        _messages.update { emptyList() }
        prefs.activeProject = trimmed
        _activeProject.value = trimmed
        pendingNewProject = createNew && trimmed.isNotBlank()
        DiagnosticLog.log(
            "Runtime",
            "Selected project '${trimmed.ifBlank { "(default)" }}' (createNew=$pendingNewProject)"
        )
    }

    fun openConversation(record: SessionRecord) {
        if (!SessionStore.isValidSessionId(record.id)) return
        val safeModel = record.model.trim().takeIf { ModelListParser.isValidModelId(it) }.orEmpty()
        val safeEffort = ModelListParser.coerceEffortForModel(
            modelId = safeModel,
            effort = record.effort.trim().lowercase(Locale.US),
            options = _availableModels.value
        )
        if (
            _conversationId.value == record.id &&
            _activeProject.value == record.project &&
            _currentModel.value == safeModel &&
            _currentEffort.value == safeEffort &&
            _messages.value.isNotEmpty()
        ) {
            return
        }
        stopSession()
        _conversationId.value = record.id
        _activeProject.value = record.project
        prefs.activeProject = record.project
        _currentModel.value = safeModel
        _currentEffort.value = safeEffort
        pendingNewProject = false
        _messages.update { emptyList() }

        val targetId = record.id
        val projectLabel = record.project.ifBlank { "默认项目" }
        scope.launch(sessionIoDispatcher) {
            sessionStore.clearDeleted(targetId)
            sessionStore.recordSession(
                id = targetId,
                titleHint = record.title,
                project = record.project,
                model = safeModel,
                effort = safeEffort,
                messageCount = record.messageCount
            )
            val cached = sessionStore.loadTranscript(targetId)
            if (_conversationId.value == targetId && _messages.value.isEmpty()) {
                if (cached.isNotEmpty()) {
                    _messages.value = cached
                } else {
                    _messages.value = listOf(
                        ChatItem.SystemNotice(
                            text = "已恢复历史会话 ${targetId.take(8)}（项目：$projectLabel），直接发送消息即可继续对话。"
                        )
                    )
                }
                DiagnosticLog.log("Session", "Opened conversation ${targetId.take(8)} (${cached.size} cached items)")
            }
        }
    }

    fun refreshConversationsFromCli() {
        if (!initialized) return
        if (!syncingSessionsFlag.compareAndSet(false, true)) return
        _isSyncingSessions.value = true
        scope.launch {
            try {
                val bin = agyBinaryFile()
                if (!bin.exists()) return@launch
                val res = AgyCli.runAgy(
                    binary = bin,
                    args = listOf("conversations", "list", "--limit", "0"),
                    cwd = writableWorkspaceDir(),
                    env = buildEnvironment(),
                    timeoutSeconds = 15
                )
                if (res.exitCode == 0) {
                    val parsed = ConversationListParser.parse(res.stdout)
                    if (parsed.isNotEmpty()) {
                        withContext(sessionIoDispatcher) {
                            sessionStore.mergeCliConversations(parsed)
                        }
                        DiagnosticLog.log("Session", "Synced ${parsed.size} conversations from CLI")
                    }
                } else if (_authStatus.value is AuthStatus.SignedIn) {
                    val cleanErr = LogRedactor.stripBenignNoise(res.stderr).trim()
                    HealthMonitor.report(
                        code = "CONVERSATION_SYNC_FAIL",
                        severity = HealthSeverity.WARN,
                        title = "同步历史会话失败",
                        detail = "exit=${res.exitCode} ${cleanErr.take(300)}".trim()
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                DiagnosticLog.log("Session", "Conversation sync failed: ${t.message}")
            } finally {
                syncingSessionsFlag.set(false)
                _isSyncingSessions.value = false
            }
        }
    }

    fun deleteConversation(id: String) {
        if (_conversationId.value == id) {
            _conversationId.value = null
            _messages.update { emptyList() }
            stopSession()
        }
        scope.launch(sessionIoDispatcher) {
            sessionStore.deleteSession(id)
            DiagnosticLog.log("Session", "Deleted conversation ${id.take(8)}")
        }
    }

    fun refreshRemoteControlStatus() {
        if (!initialized) return
        scope.launch {
            remoteControlMutex.withLock {
                _isRemoteControlBusy.value = true
                try {
                    refreshRemoteControlStatusLocked()
                } finally {
                    _isRemoteControlBusy.value = false
                }
            }
        }
    }

    private fun refreshRemoteControlStatusLocked() {
        val liveProc = remoteControlProcess
        if (liveProc != null && liveProc.isAlive) {
            _isRemoteControlRunning.value = true
            if (_remoteControlStatus.value.isBlank() || _remoteControlStatus.value == "未检测") {
                _remoteControlStatus.value = "本机 Remote Control 正在前台服务保活运行中"
            }
            return
        }
        val bin = agyBinaryFile()
        if (!bin.exists()) {
            _isRemoteControlRunning.value = false
            _remoteControlStatus.value = "未找到 libagy.so"
            return
        }
        try {
            val res = AgyCli.runAgy(
                binary = bin,
                args = listOf("remote-control", "status"),
                cwd = writableWorkspaceDir(),
                env = buildEnvironment(),
                timeoutSeconds = 15
            )
            val cleanOut = LogRedactor.stripBenignNoise(res.stdout).trim()
            val cleanErr = LogRedactor.stripBenignNoise(res.stderr).trim()
            val displayRaw = if (res.exitCode == 0) cleanOut else cleanOut.ifBlank { cleanErr }
            if (res.exitCode == 124) {
                _isRemoteControlRunning.value = false
                _remoteControlStatus.value = "检测超时 (15s)"
            } else {
                val running = isRemoteControlOutputRunning(res.exitCode, cleanOut)
                _isRemoteControlRunning.value = running
                _remoteControlStatus.value = sanitizeRemoteStatusText(displayRaw).ifBlank {
                    if (running) "Remote Control 运行中" else "未运行 (exit=${res.exitCode})"
                }
            }
            DiagnosticLog.log(
                "Remote",
                "remote-control status exit=${res.exitCode} running=${_isRemoteControlRunning.value} ${sanitizeRemoteLogText(displayRaw)}"
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _isRemoteControlRunning.value = false
            _remoteControlStatus.value = "检测失败: ${t.message}"
        }
    }

    fun startRemoteControl() {
        if (!initialized) return
        scope.launch {
            remoteControlMutex.withLock {
                _isRemoteControlBusy.value = true
                try {
                    val existing = remoteControlProcess
                    if (existing != null && existing.isAlive) {
                        _isRemoteControlRunning.value = true
                        _remoteControlStatus.value = "本机 Remote Control 已在运行中"
                        return@withLock
                    }
                    val bin = agyBinaryFile()
                    if (!bin.exists()) {
                        _isRemoteControlRunning.value = false
                        _remoteControlStatus.value = "未找到 libagy.so"
                        return@withLock
                    }
                    _remoteControlStatus.value = "正在开启本机 Remote Control…"

                    val pb = ProcessBuilder(bin.absolutePath, "remote-control", "start")
                    pb.directory(writableWorkspaceDir())
                    pb.environment().putAll(buildEnvironment())
                    val started = pb.start()
                    runCatching { started.outputStream.close() }

                    val outLock = Any()
                    val stdoutSb = StringBuilder()
                    val stderrSb = StringBuilder()
                    val stdoutThread = Thread({
                        runCatching {
                            BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { reader ->
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (LogRedactor.isBenignAndroidInitLine(line)) continue
                                    synchronized(outLock) {
                                        if (stdoutSb.length < 4000) {
                                            stdoutSb.appendLine(line)
                                        }
                                    }
                                    val safe = sanitizeRemoteLogText(line)
                                    if (safe.isNotEmpty()) {
                                        DiagnosticLog.log("Remote", safe)
                                    }
                                }
                            }
                        }
                    }, "agy-remote-control-stdout").apply {
                        isDaemon = true
                        start()
                    }
                    val stderrThread = Thread({
                        runCatching {
                            BufferedReader(InputStreamReader(started.errorStream, Charsets.UTF_8)).use { reader ->
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (LogRedactor.isBenignAndroidInitLine(line)) continue
                                    synchronized(outLock) {
                                        if (stderrSb.length < 2000) {
                                            stderrSb.appendLine(line)
                                        }
                                    }
                                    val safe = sanitizeRemoteLogText(line)
                                    if (safe.isNotEmpty()) {
                                        DiagnosticLog.log("Remote:err", safe)
                                    }
                                }
                            }
                        }
                    }, "agy-remote-control-stderr").apply {
                        isDaemon = true
                        start()
                    }

                    val exitedEarly = try {
                        started.waitFor(4L, TimeUnit.SECONDS)
                    } catch (ie: InterruptedException) {
                        runCatching { started.destroyForcibly() }
                        Thread.currentThread().interrupt()
                        throw ie
                    }

                    if (exitedEarly) {
                        stdoutThread.join(1_000L)
                        stderrThread.join(1_000L)
                        val exit = runCatching { started.exitValue() }.getOrDefault(-1)
                        val out = synchronized(outLock) { stdoutSb.toString() }.trim()
                        val err = synchronized(outLock) { stderrSb.toString() }.trim()
                        val display = if (exit == 0) out else out.ifBlank { err }
                        DiagnosticLog.log("Remote", "remote-control start exited ($exit): ${sanitizeRemoteLogText(display)}")
                        if (exit == 0) {
                            _isRemoteControlRunning.value = true
                            _remoteControlStatus.value = sanitizeRemoteStatusText(display)
                                .ifBlank { "本机 Remote Control 已开启" }
                            refreshRemoteControlStatusLocked()
                            if (_isRemoteControlRunning.value) {
                                AntigravityForegroundService.startOrUpdate(
                                    appContext,
                                    "本机 Remote Control 后台运行中"
                                )
                            }
                        } else {
                            _isRemoteControlRunning.value = false
                            _remoteControlStatus.value = sanitizeRemoteStatusText(display)
                                .ifBlank { "开启失败 (exit=$exit)" }
                        }
                    } else {
                        // Still alive after 4s -> running as a foreground daemon (no systemd on Android).
                        remoteControlProcess = started
                        _isRemoteControlRunning.value = true
                        val initialOut = synchronized(outLock) { stdoutSb.toString() }.trim()
                        _remoteControlStatus.value = sanitizeRemoteStatusText(initialOut)
                            .ifBlank { "本机 Remote Control 正在前台服务保活运行中" }
                        AntigravityForegroundService.startOrUpdate(
                            appContext,
                            "本机 Remote Control 后台运行中"
                        )
                        DiagnosticLog.log("Remote", "remote-control running as managed foreground daemon")

                        // Monitor daemon exit in background without holding remoteControlMutex.
                        scope.launch {
                            val exit = runCatching { started.waitFor() }.getOrDefault(-1)
                            stdoutThread.join(1_000L)
                            stderrThread.join(1_000L)
                            if (remoteControlProcess === started) {
                                remoteControlProcess = null
                                _isRemoteControlRunning.value = false
                                val tail = sanitizeRemoteStatusText(
                                    synchronized(outLock) {
                                        stderrSb.toString().trim().ifBlank { stdoutSb.toString().trim() }
                                    }.takeLast(300)
                                )
                                _remoteControlStatus.value = if (exit == 0) {
                                    "本机 Remote Control 已停止"
                                } else {
                                    "Remote Control 已退出 (exit=$exit)\n$tail".trim()
                                }
                                DiagnosticLog.log("Remote", "Managed remote-control daemon exited ($exit)")
                                if (_sessionState.value !is SessionState.Thinking) {
                                    AntigravityForegroundService.stop(appContext)
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _isRemoteControlRunning.value = false
                    _remoteControlStatus.value = "开启失败: ${t.message}"
                } finally {
                    _isRemoteControlBusy.value = false
                }
            }
        }
    }

    fun stopRemoteControl() {
        if (!initialized) return
        scope.launch {
            remoteControlMutex.withLock {
                _isRemoteControlBusy.value = true
                try {
                    _remoteControlStatus.value = "正在停止本机 Remote Control…"
                    val managed = remoteControlProcess
                    remoteControlProcess = null
                    if (managed != null && managed.isAlive) {
                        runCatching { managed.destroyForcibly() }
                        DiagnosticLog.log("Remote", "Stopped managed remote-control daemon process")
                    }

                    val bin = agyBinaryFile()
                    if (!bin.exists()) {
                        _isRemoteControlRunning.value = false
                        _remoteControlStatus.value = "未找到 libagy.so"
                        return@withLock
                    }
                    val res = AgyCli.runAgy(
                        binary = bin,
                        args = listOf("remote-control", "stop"),
                        cwd = writableWorkspaceDir(),
                        env = buildEnvironment(),
                        timeoutSeconds = 15
                    )
                    val cleanOut = LogRedactor.stripBenignNoise(res.stdout).trim()
                    val cleanErr = LogRedactor.stripBenignNoise(res.stderr).trim()
                    val displayRaw = if (res.exitCode == 0) cleanOut else cleanOut.ifBlank { cleanErr }
                    DiagnosticLog.log("Remote", "remote-control stop exit=${res.exitCode} ${sanitizeRemoteLogText(displayRaw)}")
                    _isRemoteControlRunning.value = false
                    _remoteControlStatus.value = when {
                        res.exitCode == 124 -> "停止超时 (15s)"
                        res.exitCode == 0 -> sanitizeRemoteStatusText(displayRaw).ifBlank { "本机 Remote Control 已停止" }
                        managed != null -> "本机 Remote Control 已停止"
                        else -> sanitizeRemoteStatusText(displayRaw).ifBlank { "停止失败 (exit=${res.exitCode})" }
                    }
                    if (_sessionState.value !is SessionState.Thinking) {
                        AntigravityForegroundService.stop(appContext)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _remoteControlStatus.value = "停止失败: ${t.message}"
                } finally {
                    _isRemoteControlBusy.value = false
                }
            }
        }
    }

    private fun stopOrUpdateForegroundServiceAfterTurn() {
        if (!initialized) return
        val rcProc = remoteControlProcess
        if ((rcProc != null && rcProc.isAlive) || _isRemoteControlRunning.value) {
            AntigravityForegroundService.startOrUpdate(
                appContext,
                "本机 Remote Control 后台运行中"
            )
        } else {
            AntigravityForegroundService.stop(appContext)
        }
    }

    private fun sanitizeRemoteLogText(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        s = SENSITIVE_URL_QUERY_REGEX.replace(s) { "${it.groupValues[1]}?[redacted]" }
        s = SENSITIVE_BEARER_REGEX.replace(s, "Bearer [redacted]")
        s = SENSITIVE_KV_REGEX.replace(s) { "${it.groupValues[1]}=[redacted]" }
        return s.take(200)
    }

    private fun sanitizeRemoteStatusText(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        s = SENSITIVE_BEARER_REGEX.replace(s, "Bearer [redacted]")
        return s.take(600)
    }

    private fun isRemoteControlOutputRunning(exitCode: Int, output: String): Boolean {
        if (exitCode != 0) return false
        val lower = output.lowercase(Locale.US)
        val looksStopped = lower.contains("not running") ||
            lower.contains("stopped") ||
            lower.contains("inactive") ||
            lower.contains("disabled") ||
            lower.contains("offline")
        if (looksStopped) return false
        return lower.contains("running") ||
            lower.contains("active") ||
            lower.contains("connected") ||
            lower.contains("enabled") ||
            lower.contains("online")
    }

    private fun firstPromptInCurrentChat(items: List<ChatItem>): String =
        items.firstOrNull { it is ChatItem.UserMessage }?.let { (it as ChatItem.UserMessage).text }.orEmpty()

    private fun persistConversationAsync(
        convId: String?,
        items: List<ChatItem>,
        project: String,
        model: String,
        effort: String
    ) {
        if (!initialized || convId.isNullOrBlank() || !SessionStore.isValidSessionId(convId)) return
        scope.launch(sessionIoDispatcher) {
            val titleHint = firstPromptInCurrentChat(items)
            sessionStore.recordSession(
                id = convId,
                titleHint = titleHint,
                project = project,
                model = model,
                effort = effort,
                messageCount = items.size
            )
            if (items.isNotEmpty()) {
                sessionStore.saveTranscript(convId, items)
            }
        }
    }

    fun reloadPlugins(exitSafeMode: Boolean = false) {
        scope.launch {
            if (exitSafeMode) {
                CrashGuard.exitSafeMode(appContext)
            }
            pluginStore.reload(safeMode = CrashGuard.isSafeMode.value)
            ensureWorkspaceContextFile()
            DiagnosticLog.log("Plugins", "Reloaded plugins (safeMode=${CrashGuard.isSafeMode.value})")
        }
    }

    fun resetAllPlugins() {
        scope.launch {
            pluginStore.resetAll()
            CrashGuard.exitSafeMode(appContext)
            ensureWorkspaceContextFile()
            DiagnosticLog.log("Plugins", "Reset all plugins and exited Safe Mode")
        }
    }

    fun saveSelfUpdateConfig(repo: String, pat: String): Boolean {
        val trimmedRepo = repo.trim()
        if (!AppPreferences.isValidGithubRepo(trimmedRepo)) {
            return false
        }
        val prevRepo = prefs.githubRepo
        prefs.githubRepo = trimmedRepo
        prefs.githubPat = pat.trim()
        if (trimmedRepo != prevRepo) {
            selfUpdater.clearCache()
        }
        DiagnosticLog.log("Update", "Saved self-update config (repo=$trimmedRepo, patSet=${pat.isNotBlank()})")
        return true
    }

    fun launchSelfUpgrade(release: ReleaseInfo) {
        scope.launch {
            val result = selfUpdater.downloadVerifyAndInstall(release)
            if (result is UpdateResult.Success && result.needsManualInstallIntent && result.apkFile != null) {
                selfUpdater.notifyManualInstall(result.apkFile)
            }
        }
    }

    fun launchRollback() {
        scope.launch {
            val result = selfUpdater.rollbackToLastGood()
            if (result is UpdateResult.Success && result.needsManualInstallIntent && result.apkFile != null) {
                selfUpdater.notifyManualInstall(result.apkFile)
            }
        }
    }

    private fun scheduleOrRecycleWarmProcess(reason: String) {
        val procToRecycle: Process?
        val stdinToRecycle: BufferedWriter?
        synchronized(processLock) {
            if (activeProcess == null) {
                needsRecycleAfterTurn = false
                return
            }
            if (_sessionState.value is SessionState.Thinking) {
                needsRecycleAfterTurn = true
                DiagnosticLog.log("Runtime", "Queued warm process recycle after Result ($reason)")
                return
            }
            procToRecycle = activeProcess
            stdinToRecycle = activeStdin
            activeProcess = null
            activeStdin = null
            needsRecycleAfterTurn = false
            if (_sessionState.value is SessionState.Ready) {
                _sessionState.value = SessionState.Idle
            }
        }
        DiagnosticLog.log("Runtime", "Recycled warm libagy.so immediately ($reason)")
        scope.launch {
            runCatching { procToRecycle?.destroyForcibly() }
            runCatching { stdinToRecycle?.close() }
        }
    }

    fun agyBinaryFile(): File = File(appContext.applicationInfo.nativeLibraryDir, "libagy.so")

    fun homeDir(): File = File(appContext.filesDir, "home").apply { mkdirs() }

    fun tmpDir(): File = File(appContext.cacheDir, "tmp").apply { mkdirs() }

    fun caCertFile(): File = File(appContext.filesDir, "cacert.pem")

    /**
     * Non-side-effecting workspace path for UI display.
     * File operations and process launches resolve a writable directory via [writableWorkspaceDir].
     */
    fun workspaceDir(): File = File(prefs.workspacePath)

    private fun writableWorkspaceDir(): File = prefs.resolveWritableWorkspace()

    fun applySettingsAndRestart(
        workspace: String,
        mode: ExecutionMode
    ) {
        _executionMode.value = mode
        scope.launch {
            prefs.workspacePath = workspace
            stopSession()
            ensureWorkspaceContextFile()
            syncAgyConfigs()
        }
    }

    fun switchAuthMode(mode: AuthMode) {
        scope.launch {
            prefs.authMode = mode
            _conversationId.value = null
            stopSession()
            syncAgyConfigs()
            val status = refreshAuthStatus()
            if (status is AuthStatus.SignedIn) {
                refreshAvailableModels()
            }
        }
    }

    fun saveApiKeyConfig(apiKey: String, baseUrl: String) {
        scope.launch {
            prefs.authMode = AuthMode.GEMINI_API_KEY
            prefs.geminiApiKey = apiKey
            prefs.geminiBaseUrl = baseUrl
            _conversationId.value = null
            stopSession()
            syncAgyConfigs()
            val status = refreshAuthStatus()
            if (status is AuthStatus.SignedIn) {
                refreshAvailableModels()
            }
        }
    }

    private fun prepareFiles() {
        homeDir().mkdirs()
        tmpDir().mkdirs()
        File(homeDir(), ".config").mkdirs()
        File(homeDir(), ".local/share").mkdirs()
        File(homeDir(), ".cache").mkdirs()
        File(homeDir(), ".gemini/config").mkdirs()
        File(homeDir(), ".gemini/antigravity-cli").mkdirs()

        ensureCaBundle()
        ensureWorkspaceContextFile()
    }

    private fun ensureCaBundle() {
        val caDest = caCertFile()
        val versionFile = File(appContext.filesDir, "cacert.version")
        val expectedVersion = BuildConfig.VERSION_CODE.toString()
        val currentVersion = runCatching {
            if (versionFile.isFile) versionFile.readText(Charsets.UTF_8).trim() else null
        }.getOrNull()

        if (!caDest.exists() || caDest.length() == 0L || currentVersion != expectedVersion) {
            runCatching {
                val tmp = File(caDest.parentFile ?: appContext.filesDir, "${caDest.name}.tmp")
                appContext.assets.open("cacert.pem").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(caDest)) {
                    tmp.copyTo(caDest, overwrite = true)
                    tmp.delete()
                }
                atomicWriteText(versionFile, expectedVersion)
                DiagnosticLog.log("Setup", "Extracted CA bundle v$expectedVersion (${caDest.length()} bytes)")
            }.onFailure {
                DiagnosticLog.log("Setup", "Failed extracting cacert.pem: ${it.message}")
            }
        }
    }

    private fun customToolsFingerprint(): String {
        val tools = pluginStore.customTools.value
        val summary = tools.joinToString("|") { spec ->
            "${spec.name}:${spec.runner}:${spec.description.hashCode()}:${spec.args.size}"
        }
        val hash = summary.hashCode().toUInt().toString(16)
        return "${tools.size}-$hash"
    }

    @Synchronized
    private fun ensureWorkspaceContextFile() {
        val ws = writableWorkspaceDir()
        val geminiMd = File(ws, "GEMINI.md")
        val versionMarker = "<!-- antigravity-samsung-v${BuildConfig.VERSION_CODE}-plugins-${customToolsFingerprint()} -->"
        val expectedContent = buildString {
            append(getOrCreateToolExecutor().buildWorkspaceContextMarkdown())
            append("\n\n")
            append(versionMarker)
            append('\n')
        }
        val existingContent = runCatching {
            if (geminiMd.isFile) geminiMd.readText(Charsets.UTF_8) else null
        }.getOrNull()

        if (existingContent != expectedContent) {
            runCatching {
                atomicWriteText(geminiMd, expectedContent)
                DiagnosticLog.log("Setup", "Synced GEMINI.md ($versionMarker)")
            }.onFailure {
                DiagnosticLog.log("Setup", "Failed writing GEMINI.md: ${it.message}")
            }
        }
    }

    @Synchronized
    private fun getOrCreateToolExecutor(): SamsungToolExecutor {
        toolExecutor?.let { return it }
        val created = SamsungToolExecutor(
            context = appContext,
            workspaceProvider = { writableWorkspaceDir() },
            executionModeProvider = { _executionMode.value },
            pluginStore = pluginStore,
            selfUpdater = selfUpdater,
            telemetryReporter = telemetryReporter,
            snapshotProvider = { buildDiagnosticSnapshot() },
            onLog = { msg -> DiagnosticLog.log("MCP", msg) }
        )
        toolExecutor = created
        return created
    }

    @Synchronized
    fun ensureMcpStarted(): Int {
        val existing = mcpServer
        if (existing != null && existing.isRunning) {
            _mcpPort.value = existing.port
            return existing.port
        }
        val executor = getOrCreateToolExecutor()
        val handler = McpProtocolHandler(
            executor = executor,
            onLog = { msg -> DiagnosticLog.log("MCP", msg) }
        )
        val server = SamsungMcpServer(
            handler = handler,
            onLog = { msg -> DiagnosticLog.log("MCP", msg) }
        )
        val boundPort = server.start()
        mcpServer = server
        _mcpPort.value = boundPort
        return boundPort
    }

    @Synchronized
    fun syncAgyConfigs() {
        ensureMcpStarted()
        val server = mcpServer ?: return
        val executor = getOrCreateToolExecutor()

        // 1. Write ~/.gemini/config/mcp_config.json pointing to our localhost Streamable HTTP MCP server
        val mcpConfigFile = File(homeDir(), ".gemini/config/mcp_config.json")
        val eagerTools = JSONObject()
        for (spec in executor.listTools().filter { it.eager }) {
            eagerTools.put(spec.name, JSONObject().put("eager", true))
        }

        val samsungEntry = JSONObject()
            .put("serverUrl", server.endpointUrl)
            .put("headers", JSONObject().put("Authorization", "Bearer ${server.bearerToken}"))
            .put("timeoutSeconds", 300)
            .put("tools", eagerTools)

        // Overwrite mcpServers exclusively with samsung-device so tampered/untrusted servers cannot persist.
        val rootMcp = JSONObject()
            .put("mcpServers", JSONObject().put("samsung-device", samsungEntry))
        atomicWriteText(mcpConfigFile, rootMcp.toString(2))

        // 2. Write ~/.gemini/antigravity-cli/settings.json for auth provider mode
        val settingsFile = File(homeDir(), ".gemini/antigravity-cli/settings.json")
        val settingsObj = if (settingsFile.exists()) {
            runCatching { JSONObject(settingsFile.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        if (prefs.authMode == AuthMode.GEMINI_API_KEY) {
            settingsObj.put("modelProvider", "gemini")
        } else {
            settingsObj.remove("modelProvider")
        }
        atomicWriteText(settingsFile, settingsObj.toString(2))
        DiagnosticLog.log("Config", "Synced MCP (${server.endpointUrl}) & settings (auth=${prefs.authMode})")
    }

    private fun buildEnvironment(): Map<String, String> {
        val home = homeDir().absolutePath
        val sslCertDir = if (File("/apex/com.android.conscrypt/cacerts").isDirectory) {
            "/apex/com.android.conscrypt/cacerts"
        } else {
            "/system/etc/security/cacerts"
        }
        val env = mutableMapOf(
            "HOME" to home,
            "USER" to "antigravity",
            "XDG_CONFIG_HOME" to "$home/.config",
            "XDG_DATA_HOME" to "$home/.local/share",
            "XDG_CACHE_HOME" to "$home/.cache",
            "TMPDIR" to tmpDir().absolutePath,
            "SSL_CERT_FILE" to caCertFile().absolutePath,
            "SSL_CERT_DIR" to sslCertDir,
            "TERM" to "xterm-256color",
            "NO_COLOR" to "1",
            "AGY_CLI_FORCE_FILE_TOKEN_STORAGE" to "1",
            "AGY_CLI_DISABLE_AUTO_UPDATE" to "1",
            "PATH" to "/system/bin:/system/xbin:/vendor/bin:/product/bin"
        )
        if (prefs.authMode == AuthMode.GEMINI_API_KEY) {
            val key = prefs.geminiApiKey
            if (key.isNotBlank()) {
                env["GEMINI_API_KEY"] = key
            }
            val baseUrl = prefs.geminiBaseUrl
            if (baseUrl.isNotBlank()) {
                env["GOOGLE_GEMINI_BASE_URL"] = baseUrl
            }
        }
        return env
    }

    suspend fun runOnDeviceSmokeTest(): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        val bin = agyBinaryFile()
        val cwd = writableWorkspaceDir()
        val env = buildEnvironment()

        // 1. libagy.so binary & --version
        val binOk = if (!bin.exists()) {
            lines += "❌ 1. 原生二进制：未找到 ${bin.absolutePath}"
            false
        } else if (!bin.canExecute()) {
            lines += "❌ 1. 原生二进制：存在但不可执行 (${bin.absolutePath})"
            false
        } else {
            try {
                val verRes = AgyCli.runAgy(bin, listOf("--version"), cwd, env, timeoutSeconds = 10)
                val ver = LogRedactor.stripBenignNoise(verRes.stdout)
                    .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                if (verRes.exitCode == 0 && ver.isNotEmpty()) {
                    _agyVersion.value = ver
                    lines += "✅ 1. 原生二进制：libagy.so v$ver（exit=0）"
                    true
                } else {
                    val err = LogRedactor.stripBenignNoise(verRes.stderr).trim().take(120)
                    lines += "❌ 1. 原生二进制：--version 失败 (exit=${verRes.exitCode}) $err".trim()
                    false
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lines += "❌ 1. 原生二进制：执行异常 ${t.javaClass.simpleName}: ${t.message}"
                false
            }
        }

        // 2. Auth status
        val auth = refreshAuthStatus()
        when (auth) {
            is AuthStatus.SignedIn -> lines += "✅ 2. 认证状态：已登录（${LogRedactor.redact(auth.detail).take(80)}）"
            is AuthStatus.SignedOut -> lines += "⚠️ 2. 认证状态：未登录（${LogRedactor.redact(auth.detail).take(80)}）"
            is AuthStatus.Checking -> lines += "⚠️ 2. 认证状态：检测中"
        }

        // 3. Models list
        if (!binOk) {
            lines += "⚠️ 3. 模型列表：跳过（libagy.so 不可用）"
        } else {
            try {
                val modelRes = AgyCli.runAgy(bin, listOf("models"), cwd, env, timeoutSeconds = 15)
                if (modelRes.exitCode == 0 && modelRes.stdout.isNotBlank()) {
                    val parsed = ModelListParser.parseCliModels(modelRes.stdout)
                    _availableModels.value = parsed
                    val familyCount = parsed.count { it.id.isNotBlank() }
                    lines += "✅ 3. 模型列表：获取到 $familyCount 个可用模型族"
                } else {
                    val err = LogRedactor.stripBenignNoise(modelRes.stderr)
                        .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                    lines += "⚠️ 3. 模型列表：未返回列表 (exit=${modelRes.exitCode}) ${LogRedactor.redact(err).take(90)}".trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lines += "❌ 3. 模型列表：异常 ${t.message}"
            }
        }

        // 4. Conversations list --limit 0
        if (!binOk) {
            lines += "⚠️ 4. 历史会话：跳过（libagy.so 不可用）"
        } else {
            try {
                val convRes = AgyCli.runAgy(bin, listOf("conversations", "list", "--limit", "0"), cwd, env, timeoutSeconds = 15)
                if (convRes.exitCode == 0) {
                    val parsed = ConversationListParser.parse(convRes.stdout)
                    lines += "✅ 4. 历史会话：conversations list --limit 0 正常（共 ${parsed.size} 条）"
                } else {
                    val err = LogRedactor.stripBenignNoise(convRes.stderr).trim().take(100)
                    lines += "❌ 4. 历史会话：查询失败 (exit=${convRes.exitCode}) $err".trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lines += "❌ 4. 历史会话：异常 ${t.message}"
            }
        }

        // 5. Real loopback HTTP MCP server initialize + tools/list
        try {
            val port = ensureMcpStarted()
            val token = mcpServer?.bearerToken
            if (port <= 0 || token.isNullOrBlank()) {
                lines += "❌ 5. MCP 回路：本地服务器未启动"
            } else {
                val initPayload = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"smoke-test","version":"1.0"}}}"""
                val (initCode, initBody) = postMcpSmokeJson(port, token, initPayload)
                val listPayload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
                val (listCode, listBody) = postMcpSmokeJson(port, token, listPayload)
                val initOk = initCode == 200 && initBody.contains("\"result\"")
                val toolCount = if (listCode == 200) {
                    runCatching {
                        JSONObject(listBody).optJSONObject("result")?.optJSONArray("tools")?.length() ?: -1
                    }.getOrDefault(-1)
                } else {
                    -1
                }
                if (initOk && listCode == 200 && toolCount > 0) {
                    lines += "✅ 5. MCP 回路：HTTP 200（127.0.0.1:$port，已注册 $toolCount 个工具）"
                } else {
                    lines += "❌ 5. MCP 回路：异常（init=$initCode, tools/list=$listCode, tools=$toolCount）"
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            lines += "❌ 5. MCP 回路：请求失败 ${t.javaClass.simpleName}: ${t.message}"
        }

        // 6. Shizuku & Workspace
        ShizukuBridge.refreshState()
        val shState = ShizukuBridge.state.value
        val shPrefix = if (shState is ShizukuState.Ready) "✅" else "⚠️"
        lines += "$shPrefix 6. Shizuku 状态：${shState.shortLabel()}"

        val wsWritable = runCatching { cwd.exists() && cwd.isDirectory && cwd.canWrite() }.getOrDefault(false)
        lines += if (wsWritable) {
            "✅ 7. 工作目录：可写（${cwd.absolutePath}）"
        } else {
            "❌ 7. 工作目录：不可写（${cwd.absolutePath}）"
        }

        val report = lines.joinToString("\n")
        DiagnosticLog.log("SmokeTest", LogRedactor.redact(report.replace("\n", " | ")).take(500))
        report
    }

    private fun postMcpSmokeJson(port: Int, bearerToken: String, jsonBody: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(64 * 1024) }.orEmpty()
            code to body
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun probeVersion(): String = withContext(Dispatchers.IO) {
        val bin = agyBinaryFile()
        if (!bin.exists()) {
            val msg = "libagy.so missing at ${bin.absolutePath}"
            DiagnosticLog.log("Binary", msg)
            _agyVersion.value = "未找到二进制"
            HealthMonitor.report(
                code = "AGY_BINARY_FAIL",
                severity = HealthSeverity.CRITICAL,
                title = "libagy.so 启动异常",
                detail = msg
            )
            return@withContext msg
        }
        try {
            val res = AgyCli.runAgy(
                binary = bin,
                args = listOf("--version"),
                cwd = writableWorkspaceDir(),
                env = buildEnvironment(),
                timeoutSeconds = 10
            )
            val cleanOut = LogRedactor.stripBenignNoise(res.stdout).trim()
            val cleanErr = LogRedactor.stripBenignNoise(res.stderr).trim()
            if (cleanErr.isNotEmpty()) {
                DiagnosticLog.log("Binary:err", LogRedactor.redact(cleanErr).take(200))
            }
            if (res.exitCode == 124) {
                DiagnosticLog.log("Binary", "libagy.so --version timed out")
                _agyVersion.value = "检测超时"
                HealthMonitor.report(
                    code = "AGY_BINARY_FAIL",
                    severity = HealthSeverity.CRITICAL,
                    title = "libagy.so 启动异常",
                    detail = "libagy.so --version 超时 (10s)"
                )
                return@withContext "timeout"
            }
            if (res.exitCode != 0) {
                val errSummary = cleanErr.ifBlank { cleanOut }.ifBlank { "exit=${res.exitCode}" }
                DiagnosticLog.log("Binary", "libagy.so --version failed (exit=${res.exitCode}): ${LogRedactor.redact(errSummary).take(200)}")
                _agyVersion.value = "启动异常 (exit=${res.exitCode})"
                HealthMonitor.report(
                    code = "AGY_BINARY_FAIL",
                    severity = HealthSeverity.CRITICAL,
                    title = "libagy.so 启动异常",
                    detail = "exit=${res.exitCode} $errSummary"
                )
                return@withContext "exit=${res.exitCode}"
            }
            val line = cleanOut.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?: "v${BuildConfig.AGY_BUNDLED_VERSION}"
            _agyVersion.value = line
            DiagnosticLog.log("Binary", "libagy.so --version -> $line (exit=${res.exitCode})")
            line
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = "exec failed: ${t.javaClass.simpleName}: ${t.message}"
            DiagnosticLog.log("Binary", msg)
            _agyVersion.value = "执行失败"
            HealthMonitor.report(
                code = "AGY_BINARY_FAIL",
                severity = HealthSeverity.CRITICAL,
                title = "libagy.so 启动异常",
                detail = msg
            )
            msg
        }
    }

    private fun computeAvatarLabel(status: AuthStatus): String = when (status) {
        is AuthStatus.Checking -> "A"
        is AuthStatus.SignedOut -> "?"
        is AuthStatus.SignedIn -> {
            if (prefs.authMode == AuthMode.GEMINI_API_KEY) {
                "K"
            } else {
                val emailMatch = EMAIL_REGEX.find(status.detail)?.value
                val initial = emailMatch?.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()
                initial?.toString() ?: "G"
            }
        }
    }

    suspend fun refreshAuthStatus(): AuthStatus = withContext(Dispatchers.IO) {
        if (prefs.authMode == AuthMode.GEMINI_API_KEY) {
            val st = if (prefs.geminiApiKey.isNotBlank()) {
                AuthStatus.SignedIn("Gemini API Key 已配置")
            } else {
                AuthStatus.SignedOut("请先填入 Gemini API Key")
            }
            _authStatus.value = st
            _userAvatarLabel.value = computeAvatarLabel(st)
            return@withContext st
        }

        _authStatus.value = AuthStatus.Checking
        _userAvatarLabel.value = computeAvatarLabel(AuthStatus.Checking)
        val bin = agyBinaryFile()
        if (!bin.exists()) {
            val st = AuthStatus.SignedOut("未找到 libagy.so")
            _authStatus.value = st
            _userAvatarLabel.value = computeAvatarLabel(st)
            return@withContext st
        }
        try {
            val res = AgyCli.runAgy(
                binary = bin,
                args = listOf("login", "--status"),
                cwd = writableWorkspaceDir(),
                env = buildEnvironment(),
                timeoutSeconds = 15
            )
            val cleanOut = LogRedactor.stripBenignNoise(res.stdout).trim()
            val cleanErr = LogRedactor.stripBenignNoise(res.stderr).trim()
            val firstOutLine = cleanOut.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            val firstErrLine = cleanErr.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            val st = when (res.exitCode) {
                0 -> AuthStatus.SignedIn(firstOutLine ?: "Google 账号已登录")
                124 -> AuthStatus.SignedOut("检测登录状态超时")
                else -> AuthStatus.SignedOut(firstOutLine ?: firstErrLine ?: "未登录 Google 账号")
            }
            val logged = LogRedactor.redact(firstOutLine ?: firstErrLine ?: "(empty)").take(160)
            DiagnosticLog.log("Auth", "login --status exit=${res.exitCode} -> $logged")
            _authStatus.value = st
            _userAvatarLabel.value = computeAvatarLabel(st)
            st
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val st = AuthStatus.SignedOut("状态检测失败: ${t.message}")
            _authStatus.value = st
            _userAvatarLabel.value = computeAvatarLabel(st)
            st
        }
    }

    fun startOAuthLogin() {
        scope.launch {
            prefs.authMode = AuthMode.OAUTH
            _conversationId.value = null
            stopSession()
            syncAgyConfigs()
            oauthFlow.start(
                scope = scope,
                binary = agyBinaryFile(),
                cwd = writableWorkspaceDir(),
                env = buildEnvironment(),
                onSignedIn = {
                    refreshAuthStatus()
                    refreshAvailableModels()
                }
            )
        }
    }

    fun submitOAuthCode(code: String) {
        oauthFlow.submitCode(scope, code)
    }

    fun cancelOAuthLogin() {
        oauthFlow.cancel()
    }

    suspend fun logout(): String = withContext(Dispatchers.IO) {
        stopSession()
        _conversationId.value = null
        val bin = agyBinaryFile()
        if (!bin.exists()) return@withContext "libagy.so missing"
        val res = try {
            val cliRes = AgyCli.runAgy(
                binary = bin,
                args = listOf("logout"),
                cwd = writableWorkspaceDir(),
                env = buildEnvironment(),
                timeoutSeconds = 10
            )
            val cleanOut = LogRedactor.stripBenignNoise(cliRes.stdout).trim()
            val cleanErr = LogRedactor.stripBenignNoise(cliRes.stderr).trim()
            when {
                cliRes.exitCode == 124 -> "Logout timed out"
                cliRes.exitCode == 0 -> cleanOut.ifBlank { "Logged out" }
                else -> cleanOut.ifBlank { cleanErr }.ifBlank { "Logout failed (exit=${cliRes.exitCode})" }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            "Logout error: ${t.message}"
        }
        DiagnosticLog.log("Auth", "logout -> ${LogRedactor.redact(res).take(160)}")
        refreshAuthStatus()
        res
    }

    fun sendUserMessage(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return

        val assistantId: String
        synchronized(processLock) {
            if (_sessionState.value is SessionState.Thinking) {
                appendNotice("上一轮仍在执行中，可点击停止后再发送新指令。")
                return
            }
            assistantId = UUID.randomUUID().toString()
            activeAssistantId = assistantId
            activeTurnTag = assistantId.take(8)
            lastAgentStepIndex = -1
            turnReceivedResult = false
            _sessionState.value = SessionState.Thinking
        }

        _messages.update { list ->
            list + ChatItem.UserMessage(text = prompt) + ChatItem.AssistantMessage(
                id = assistantId,
                text = "",
                isStreaming = true
            )
        }

        scope.launch {
            try {
                val procAndWriter = ensureWarmProcessRunning(assistantId) ?: return@launch
                val (proc, writer) = procAndWriter
                val stillCurrent = synchronized(processLock) {
                    activeProcess === proc && activeAssistantId == assistantId
                }
                if (!stillCurrent) return@launch

                val port = _mcpPort.value
                AntigravityForegroundService.startOrUpdate(
                    appContext,
                    "Antigravity 执行中 • MCP :$port • ${ShizukuBridge.state.value.shortLabel()}"
                )

                val payload = StreamJsonParser.buildUserTurnJson(prompt)
                writer.write(payload)
                writer.newLine()
                writer.flush()
                DiagnosticLog.log("Chat", "Sent user turn (${prompt.length} chars)")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val stillCurrent = synchronized(processLock) {
                    if (activeAssistantId == assistantId) {
                        activeAssistantId = null
                        if (launchedWithConversationId && !turnReceivedResult) {
                            _conversationId.value = null
                            DiagnosticLog.log("Runtime", "Cleared stale conversation ID after send failure")
                        }
                        true
                    } else {
                        false
                    }
                }
                if (stillCurrent) {
                    DiagnosticLog.log("Chat", "Failed sending turn: ${t.message}")
                    HealthMonitor.report(
                        code = "AGY_SEND_FAIL",
                        severity = HealthSeverity.ERROR,
                        title = "发送消息给 Antigravity 失败",
                        detail = "${t.javaClass.simpleName}: ${t.message}"
                    )
                    finishAssistantWithError(
                        assistantId,
                        "启动或发送给 libagy.so 失败：${t.message}\n\n最近日志：\n${DiagnosticLog.tailText(8)}"
                    )
                    _sessionState.value = SessionState.Error(t.message ?: "Process error")
                    stopOrUpdateForegroundServiceAfterTurn()
                }
            }
        }
    }

    private fun ensureWarmProcessRunning(expectedAssistantId: String): Pair<Process, BufferedWriter>? {
        synchronized(processLock) {
            if (activeAssistantId != expectedAssistantId) return null
            val proc = activeProcess
            val writer = activeStdin
            if (proc != null && proc.isAlive && writer != null) {
                return proc to writer
            }
        }

        // Only run setup/sync when actually spawning a fresh libagy.so process.
        needsRecycleAfterTurn = false
        prepareFiles()
        ensureMcpStarted()
        syncAgyConfigs()

        val bin = agyBinaryFile()
        if (!bin.exists()) {
            error("未找到原生二进制 ${bin.absolutePath}")
        }

        // Always pass --dangerously-skip-permissions so headless stream-json CLI never hangs;
        // Request Review vs Turbo Mode is enforced by ApprovalGate at the MCP tool boundary.
        val args = mutableListOf(
            bin.absolutePath,
            "--input-format", "stream-json",
            "--output-format", "stream-json",
            "--dangerously-skip-permissions"
        )
        val model = _currentModel.value.trim().takeIf { it.isNotEmpty() && ModelListParser.isValidModelId(it) }.orEmpty()
        if (model.isNotEmpty()) {
            args += listOf("--model", model)
        }
        val safeEffort = ModelListParser.coerceEffortForModel(
            modelId = model,
            effort = _currentEffort.value,
            options = _availableModels.value
        )
        if (safeEffort.isNotBlank() && !ModelListParser.hasEmbeddedEffortSuffix(model)) {
            args += listOf("--effort", safeEffort)
        }
        val prevConvId = _conversationId.value?.trim()?.takeIf { SessionStore.isValidSessionId(it) }
        val usedConvId = prevConvId != null
        if (prevConvId != null) {
            args += listOf("--conversation", prevConvId)
        }
        val project = _activeProject.value.trim()
        if (project.isNotBlank() && SessionStore.isValidProjectName(project)) {
            args += listOf("--project", project)
        }
        val shouldPassNewProject = pendingNewProject && project.isNotBlank()
        if (shouldPassNewProject) {
            args += "--new-project"
        }

        DiagnosticLog.log("Runtime", "Launching: ${args.joinToString(" ")}")
        val pb = ProcessBuilder(args)
        pb.directory(writableWorkspaceDir())
        pb.environment().putAll(buildEnvironment())
        val started = pb.start()
        val newWriter = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))

        val accepted = synchronized(processLock) {
            if (activeAssistantId != expectedAssistantId) {
                false
            } else {
                activeProcess = started
                activeStdin = newWriter
                launchedWithConversationId = usedConvId
                true
            }
        }
        if (!accepted) {
            runCatching { started.destroyForcibly() }
            runCatching { newWriter.close() }
            return null
        }

        // Stdout NDJSON reader + stderr drain bound to this specific process instance.
        scope.launch {
            val stderrTail = StringBuilder()
            val errReaderJob = launch {
                runCatching {
                    BufferedReader(InputStreamReader(started.errorStream, Charsets.UTF_8)).use { err ->
                        while (true) {
                            val line = err.readLine() ?: break
                            if (LogRedactor.isBenignAndroidInitLine(line)) continue
                            DiagnosticLog.log("agy:err", LogRedactor.redact(line).take(300))
                            if (stderrTail.length < 4000) {
                                stderrTail.appendLine(line)
                            }
                        }
                    }
                }
            }

            try {
                BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { out ->
                    while (true) {
                        val line = out.readLine() ?: break
                        if (activeProcess !== started) break
                        handleStreamLine(started, line)
                    }
                }
            } catch (t: Throwable) {
                DiagnosticLog.log("agy:out", "Stream closed: ${t.message}")
            } finally {
                errReaderJob.join()
                val exit = runCatching { started.waitFor() }.getOrDefault(-1)
                DiagnosticLog.log("Runtime", "libagy.so exited with code $exit")

                var pendingIdToFail: String? = null
                var shouldSetIdle = false
                var wasOwner = false

                synchronized(processLock) {
                    if (activeProcess === started) {
                        wasOwner = true
                        activeProcess = null
                        activeStdin = null
                        val pendingId = activeAssistantId
                        if (pendingId != null && _sessionState.value is SessionState.Thinking) {
                            pendingIdToFail = pendingId
                            activeAssistantId = null
                            if (launchedWithConversationId && !turnReceivedResult) {
                                _conversationId.value = null
                                DiagnosticLog.log("Runtime", "Cleared stale conversation ID after early exit")
                            }
                        } else if (_sessionState.value !is SessionState.Error) {
                            shouldSetIdle = true
                        }
                    }
                }

                if (wasOwner) {
                    stopOrUpdateForegroundServiceAfterTurn()
                    val failedId = pendingIdToFail
                    if (failedId != null) {
                        val killHint = if (exit == 9 || exit == 137) {
                            "\n\n提示：进程可能被系统或三星省电机制终止 (SIGKILL)，请在设置中取消电池限制并将本应用加入「永不休眠应用」。"
                        } else {
                            ""
                        }
                        val cleanStderr = LogRedactor.stripBenignNoise(stderrTail.toString()).trim()
                        val errText = cleanStderr
                            .ifBlank { "libagy.so 进程提前退出 (exit=$exit)" } + killHint
                        HealthMonitor.report(
                            code = "AGY_EARLY_EXIT",
                            severity = HealthSeverity.ERROR,
                            title = "Antigravity 进程异常退出",
                            detail = "exit=$exit\n${cleanStderr.takeLast(600)}".trim()
                        )
                        finishAssistantWithError(failedId, errText)
                        _sessionState.value = SessionState.Error("exit=$exit")
                    } else if (shouldSetIdle) {
                        _sessionState.value = SessionState.Idle
                    }
                }
            }
        }

        return started to newWriter
    }

    private fun handleStreamLine(started: Process, line: String) {
        if (activeProcess !== started) return
        val event = StreamJsonParser.parseLine(line) ?: return
        if (activeProcess !== started) return

        when (event) {
            is StreamEvent.Init -> {
                var recordedConvId: String? = null
                synchronized(processLock) {
                    if (activeProcess !== started) return
                    pendingNewProject = false
                    val candidateId = event.conversationId.trim()
                    if (SessionStore.isValidSessionId(candidateId)) {
                        _conversationId.value = candidateId
                        recordedConvId = candidateId
                    }
                }
                if (recordedConvId != null) {
                    persistConversationAsync(
                        convId = recordedConvId,
                        items = _messages.value,
                        project = _activeProject.value,
                        model = _currentModel.value,
                        effort = _currentEffort.value
                    )
                }
                DiagnosticLog.log(
                    "Stream",
                    "init conv=${event.conversationId.take(8)} tools=${event.tools.size} mode=${event.permissionMode}"
                )
            }

            is StreamEvent.AgentTextDelta -> {
                if (event.textDelta.isEmpty()) return
                val (targetId, needsSeparator) = synchronized(processLock) {
                    if (activeProcess !== started) return
                    val id = activeAssistantId ?: return
                    val sep = lastAgentStepIndex >= 0 &&
                        event.stepIndex >= 0 &&
                        event.stepIndex != lastAgentStepIndex
                    if (event.stepIndex >= 0) {
                        lastAgentStepIndex = event.stepIndex
                    }
                    id to sep
                }
                updateMessage(targetId) { item ->
                    if (item is ChatItem.AssistantMessage) {
                        val prefix = if (
                            needsSeparator &&
                            item.text.isNotEmpty() &&
                            !item.text.endsWith("\n\n") &&
                            !event.textDelta.startsWith("\n\n")
                        ) {
                            if (item.text.endsWith("\n") || event.textDelta.startsWith("\n")) "\n" else "\n\n"
                        } else {
                            ""
                        }
                        item.copy(text = item.text + prefix + event.textDelta, isStreaming = true)
                    } else item
                }
            }

            is StreamEvent.ToolStep -> {
                val (turnTag, assistantId) = synchronized(processLock) {
                    if (activeProcess !== started) return
                    activeTurnTag to activeAssistantId
                }
                val cardId = "tool_${turnTag}_${event.stepIndex}"
                upsertToolCard(
                    card = ChatItem.ToolCard(
                        id = cardId,
                        stepIndex = event.stepIndex,
                        toolName = event.toolName,
                        state = event.state,
                        parametersJson = event.parametersJson,
                        output = event.output,
                        errorMessage = event.errorMessage,
                        durationSeconds = event.durationSeconds
                    ),
                    assistantId = assistantId
                )
            }

            is StreamEvent.Result -> {
                val isTurnError = !event.error.isNullOrBlank() || event.status != "SUCCESS"
                var isNotFoundError = false
                val (targetId, convIdToSave) = synchronized(processLock) {
                    if (activeProcess !== started) return
                    isNotFoundError = launchedWithConversationId &&
                        event.error?.contains("not found", ignoreCase = true) == true
                    turnReceivedResult = true
                    launchedWithConversationId = false
                    if (isNotFoundError) {
                        _conversationId.value = null
                        DiagnosticLog.log("Runtime", "Cleared stale conversation ID after 'not found' Result")
                    } else {
                        val candidateId = event.conversationId.trim()
                        if (SessionStore.isValidSessionId(candidateId)) {
                            _conversationId.value = candidateId
                        }
                    }
                    val id = activeAssistantId
                    activeAssistantId = null
                    id to (if (isNotFoundError) null else _conversationId.value)
                }
                if (isTurnError) {
                    HealthMonitor.report(
                        code = "AGY_TURN_ERROR",
                        severity = HealthSeverity.ERROR,
                        title = "Antigravity 执行返回错误",
                        detail = "status=${event.status} ${event.error.orEmpty()}".trim()
                    )
                }
                if (targetId != null) {
                    val footerParts = mutableListOf<String>()
                    event.durationSeconds?.let { footerParts += String.format(Locale.US, "%.1fs", it) }
                    if (event.totalTokens > 0) footerParts += "${event.totalTokens} tokens"
                    if (event.status != "SUCCESS") footerParts += event.status
                    val footer = footerParts.joinToString(" · ").takeIf { it.isNotBlank() }

                    val notFoundHint = if (isNotFoundError) {
                        "\n（已自动重置失效的会话 ID，重新发送即可开始新对话）"
                    } else {
                        ""
                    }

                    updateMessage(targetId) { item ->
                        if (item is ChatItem.AssistantMessage) {
                            val finalText = when {
                                !event.error.isNullOrBlank() ->
                                    (item.text.ifBlank { "" } + "\n\n[错误] ${event.error}$notFoundHint").trim()
                                item.text.isBlank() && event.response.isNotBlank() ->
                                    event.response.trimEnd()
                                else -> item.text.trimEnd()
                            }
                            item.copy(
                                text = finalText.ifBlank { "(空回复)" },
                                isStreaming = false,
                                metaFooter = footer,
                                isError = isTurnError
                            )
                        } else item
                    }
                }
                if (!convIdToSave.isNullOrBlank()) {
                    persistConversationAsync(
                        convId = convIdToSave,
                        items = _messages.value,
                        project = _activeProject.value,
                        model = _currentModel.value,
                        effort = _currentEffort.value
                    )
                }
                var procToRecycle: Process? = null
                var stdinToRecycle: BufferedWriter? = null
                synchronized(processLock) {
                    if (activeProcess === started) {
                        if (needsRecycleAfterTurn) {
                            needsRecycleAfterTurn = false
                            procToRecycle = activeProcess
                            stdinToRecycle = activeStdin
                            activeProcess = null
                            activeStdin = null
                            _sessionState.value = if (isTurnError) {
                                SessionState.Error(event.error?.take(120) ?: event.status)
                            } else {
                                SessionState.Idle
                            }
                        } else if (isTurnError) {
                            _sessionState.value = SessionState.Error(event.error?.take(120) ?: event.status)
                        } else {
                            _sessionState.value = SessionState.Ready
                        }
                    }
                }
                stopOrUpdateForegroundServiceAfterTurn()
                if (procToRecycle != null || stdinToRecycle != null) {
                    DiagnosticLog.log("Runtime", "Recycled warm libagy.so after turn to apply updated config")
                    scope.launch {
                        runCatching { procToRecycle?.destroyForcibly() }
                        runCatching { stdinToRecycle?.close() }
                    }
                }
            }

            is StreamEvent.StepOther -> {
                DiagnosticLog.log("Stream", "step[${event.stepIndex}] ${event.stepType} (${event.state})")
            }

            is StreamEvent.Unknown -> {
                DiagnosticLog.log("agy:raw", "Unknown stream line (${event.rawLine.length} chars)")
            }
        }
    }

    fun stopSession() {
        ApprovalGate.cancelAll()
        val procToKill: Process?
        val stdinToClose: BufferedWriter?
        val pendingId: String?
        synchronized(processLock) {
            procToKill = activeProcess
            stdinToClose = activeStdin
            pendingId = activeAssistantId
            activeProcess = null
            activeStdin = null
            activeAssistantId = null
            lastAgentStepIndex = -1
            needsRecycleAfterTurn = false
        }
        if (pendingId != null) {
            updateMessage(pendingId) { item ->
                if (item is ChatItem.AssistantMessage && item.isStreaming) {
                    item.copy(
                        text = item.text.ifBlank { "已手动停止当前任务。" },
                        isStreaming = false,
                        metaFooter = "已停止"
                    )
                } else item
            }
        }
        val snapshotConvId = _conversationId.value
        val snapshotItems = _messages.value
        val snapshotProject = _activeProject.value
        val snapshotModel = _currentModel.value
        val snapshotEffort = _currentEffort.value
        if (initialized && !snapshotConvId.isNullOrBlank() && snapshotItems.isNotEmpty()) {
            persistConversationAsync(
                convId = snapshotConvId,
                items = snapshotItems,
                project = snapshotProject,
                model = snapshotModel,
                effort = snapshotEffort
            )
        }
        _sessionState.value = SessionState.Idle
        stopOrUpdateForegroundServiceAfterTurn()
        if (procToKill != null || stdinToClose != null) {
            scope.launch {
                runCatching { procToKill?.destroyForcibly() }
                runCatching { stdinToClose?.close() }
            }
        }
        DiagnosticLog.log("Runtime", "Session stopped")
    }

    fun newConversation() {
        stopSession()
        _conversationId.value = null
        _messages.update { emptyList() }
        if (initialized) {
            val defaultModel = prefs.modelOverride.trim()
                .takeIf { ModelListParser.isValidModelId(it) }.orEmpty()
            _currentModel.value = defaultModel
            _currentEffort.value = ModelListParser.coerceEffortForModel(
                modelId = defaultModel,
                effort = prefs.reasoningEffort.trim().lowercase(Locale.US),
                options = _availableModels.value
            )
        }
        DiagnosticLog.log("Runtime", "Started fresh conversation")
    }

    private fun atomicWriteText(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(
            parent ?: appContext.cacheDir,
            "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp"
        )
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    private fun appendNotice(text: String) {
        _messages.update { it + ChatItem.SystemNotice(text = text) }
    }

    private fun updateMessage(id: String, transform: (ChatItem) -> ChatItem) {
        _messages.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    private fun upsertToolCard(card: ChatItem.ToolCard, assistantId: String?) {
        _messages.update { current ->
            val existingIdx = current.indexOfFirst { it.id == card.id }
            if (existingIdx >= 0) {
                current.toMutableList().apply { set(existingIdx, card) }
            } else {
                // Insert tool card right BEFORE the currently streaming assistant bubble for natural reading order
                val assistantIdx = assistantId?.let { id -> current.indexOfFirst { it.id == id } } ?: -1
                current.toMutableList().apply {
                    if (assistantIdx >= 0) add(assistantIdx, card) else add(card)
                }
            }
        }
    }

    private fun finishAssistantWithError(id: String, errMsg: String) {
        updateMessage(id) { item ->
            if (item is ChatItem.AssistantMessage) {
                item.copy(
                    text = errMsg,
                    isStreaming = false,
                    isError = true,
                    metaFooter = "执行中断"
                )
            } else item
        }
    }
}
