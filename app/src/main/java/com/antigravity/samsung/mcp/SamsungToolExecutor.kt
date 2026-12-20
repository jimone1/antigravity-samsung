package com.antigravity.samsung.mcp

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.antigravity.samsung.BuildConfig
import com.antigravity.samsung.runtime.ApprovalGate
import com.antigravity.samsung.runtime.CustomToolArg
import com.antigravity.samsung.runtime.CustomToolSpec
import com.antigravity.samsung.runtime.ExecutionMode
import com.antigravity.samsung.runtime.LogRedactor
import com.antigravity.samsung.runtime.PluginStore
import com.antigravity.samsung.runtime.QuickPromptSpec
import com.antigravity.samsung.runtime.SelfUpdater
import com.antigravity.samsung.runtime.ShellExecutionResult
import com.antigravity.samsung.runtime.ShellRunner
import com.antigravity.samsung.runtime.TelemetryReporter
import com.antigravity.samsung.runtime.UpdateResult
import com.antigravity.samsung.shizuku.ShizukuBridge
import com.antigravity.samsung.shizuku.ShizukuState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.UUID

class SamsungToolExecutor(
    private val context: Context,
    private val workspaceProvider: () -> File,
    private val executionModeProvider: () -> ExecutionMode,
    private val pluginStore: PluginStore,
    private val selfUpdater: SelfUpdater,
    private val telemetryReporter: TelemetryReporter,
    private val snapshotProvider: () -> String,
    private val onLog: (String) -> Unit
) : McpToolExecutor {

    private fun builtInTools(): List<McpToolSpec> = listOf(
        McpToolSpec(
            name = "shizuku_shell",
            description = "Run a high-privilege ADB shell command (uid=2000) directly on this Samsung phone via Shizuku. Use for pm, am, dumpsys, settings, cmd, input, screencap, uiautomator, logcat, ps, top, /proc inspection, etc.",
            inputSchema = schema(
                props = mapOf(
                    "command" to prop("string", "Shell command passed to /system/bin/sh -c"),
                    "cwd" to prop("string", "Optional working directory path"),
                    "timeout_seconds" to prop("integer", "Timeout in seconds (1-180, default 30)")
                ),
                required = listOf("command")
            ),
            eager = true
        ),
        McpToolSpec(
            name = "shizuku_status",
            description = "Check whether Shizuku ADB-privilege shell (uid=2000) is installed, running, authorized, and connected.",
            inputSchema = schema(emptyMap(), emptyList()),
            eager = true
        ),
        McpToolSpec(
            name = "device_info",
            description = "Inspect this Samsung device hardware and OS state: model, Android version, CPU cores/ABI, RAM, battery level/temperature, storage space, and workspace directory.",
            inputSchema = schema(emptyMap(), emptyList()),
            eager = true
        ),
        McpToolSpec(
            name = "local_shell",
            description = "Run a standard app-sandbox shell command (/system/bin/sh -c) on this Samsung phone CPU without requiring Shizuku.",
            inputSchema = schema(
                props = mapOf(
                    "command" to prop("string", "Shell command to run in the app sandbox"),
                    "cwd" to prop("string", "Optional working directory (defaults to workspace)"),
                    "timeout_seconds" to prop("integer", "Timeout in seconds (1-120, default 30)")
                ),
                required = listOf("command")
            )
        ),
        McpToolSpec(
            name = "manage_apps",
            description = "List installed apps, launch an app, force-stop an app, inspect package info, or install an APK via Shizuku ADB shell.",
            inputSchema = schema(
                props = mapOf(
                    "action" to prop(
                        "string",
                        "One of: list, launch, force_stop, install_apk, info",
                        enumValues = listOf("list", "launch", "force_stop", "install_apk", "info")
                    ),
                    "package_name" to prop("string", "Android package name (for launch, force_stop, info)"),
                    "filter" to prop("string", "Optional substring filter for action=list"),
                    "third_party_only" to prop("boolean", "When action=list, return only user-installed apps (default true)"),
                    "apk_path" to prop("string", "Absolute path to APK file on device (for action=install_apk)")
                ),
                required = listOf("action")
            ),
            eager = true
        ),
        McpToolSpec(
            name = "screen_inspect",
            description = "Inspect what is currently displayed on the Samsung phone screen using Shizuku (uiautomator UI hierarchy XML and/or PNG screenshot saved to private app cache).",
            inputSchema = schema(
                props = mapOf(
                    "mode" to prop(
                        "string",
                        "One of: ui_tree, screenshot, both (default ui_tree)",
                        enumValues = listOf("ui_tree", "screenshot", "both")
                    )
                ),
                required = emptyList()
            )
        ),
        McpToolSpec(
            name = "read_logcat",
            description = "Read recent Android system/app logcat entries via Shizuku.",
            inputSchema = schema(
                props = mapOf(
                    "lines" to prop("integer", "Number of recent lines to return (10-500, default 100)"),
                    "tag" to prop("string", "Optional tag filter, e.g. ActivityManager or MyApp"),
                    "grep" to prop("string", "Optional case-insensitive text filter")
                ),
                required = emptyList()
            )
        ),
        McpToolSpec(
            name = "workspace_files",
            description = "List, read, or write files inside the configured workspace directory (or approved /sdcard paths).",
            inputSchema = schema(
                props = mapOf(
                    "action" to prop(
                        "string",
                        "One of: list, read, write",
                        enumValues = listOf("list", "read", "write")
                    ),
                    "path" to prop("string", "Relative path inside workspace or absolute path"),
                    "content" to prop("string", "UTF-8 text content when action=write")
                ),
                required = listOf("action")
            )
        ),
        McpToolSpec(
            name = "manage_plugins",
            description = "Hot-reload Layer 1 extensions inside the app: list/upsert/delete custom shell tools (exposed as custom_<name>), update quick prompt chips, or create/delete/open local sandboxed HTML Mini-App panels.",
            inputSchema = schema(
                props = mapOf(
                    "action" to prop(
                        "string",
                        "One of: list, upsert_tool, delete_tool, set_quick_prompts, write_miniapp, delete_miniapp, open_miniapp",
                        enumValues = listOf(
                            "list",
                            "upsert_tool",
                            "delete_tool",
                            "set_quick_prompts",
                            "write_miniapp",
                            "delete_miniapp",
                            "open_miniapp"
                        )
                    ),
                    "name" to prop("string", "Custom tool name without 'custom_' prefix (^[a-z][a-z0-9_]{1,40}$)"),
                    "description" to prop("string", "Custom tool description (for upsert_tool)"),
                    "runner" to prop("string", "Execution runner for upsert_tool: local or shizuku", enumValues = listOf("local", "shizuku")),
                    "command_template" to prop("string", "Shell command template with unquoted {{argName}} placeholders (auto shell-quoted)"),
                    "args" to arrayProp(
                        description = "Optional array of {name, description, required} argument definitions for upsert_tool",
                        items = schema(
                            props = mapOf(
                                "name" to prop("string", "Argument identifier (^[a-zA-Z][a-zA-Z0-9_]{0,31}$)"),
                                "description" to prop("string", "Human-readable description of the argument"),
                                "required" to prop("boolean", "Whether this argument is required (default true)")
                            ),
                            required = listOf("name")
                        )
                    ),
                    "timeout_seconds" to prop("integer", "Timeout in seconds (1-180, default 30) for upsert_tool"),
                    "prompts" to arrayProp(
                        description = "Array of {label, prompt} objects for set_quick_prompts (max 12)",
                        items = schema(
                            props = mapOf(
                                "label" to prop("string", "Short chip label (1-48 chars)"),
                                "prompt" to prop("string", "Prompt text sent when chip is tapped (1-2000 chars)")
                            ),
                            required = listOf("label", "prompt")
                        )
                    ),
                    "slug" to prop("string", "Mini-App slug (^[a-z0-9][a-z0-9_-]{0,31}$)"),
                    "title" to prop("string", "Mini-App display title (for write_miniapp)"),
                    "html" to prop("string", "Self-contained HTML content (max 512KB, for write_miniapp)"),
                    "open" to prop("boolean", "When action=write_miniapp, immediately open the panel in UI (default false)")
                ),
                required = listOf("action")
            ),
            eager = true
        ),
        McpToolSpec(
            name = "self_upgrade_check",
            description = "Check the configured GitHub repository for the latest Antigravity Samsung APK release, SHA-256 checksum, and rollback availability.",
            inputSchema = schema(emptyMap(), emptyList())
        ),
        McpToolSpec(
            name = "self_upgrade_install",
            description = "Download, verify SHA-256 + APK signing certificate, back up rollback APK, and install the latest release (or roll back to the previous good APK) via Shizuku. ALWAYS requires explicit human approval.",
            inputSchema = schema(
                props = mapOf(
                    "use_rollback" to prop("boolean", "If true, roll back to the backed-up previous good APK instead of installing the latest release (default false)")
                ),
                required = emptyList()
            )
        ),
        McpToolSpec(
            name = "self_improve_dispatch",
            description = "Trigger the GitHub Actions self-upgrade.yml cloud build & release workflow on the configured repo (requires GitHub PAT in Settings). ALWAYS requires explicit human approval.",
            inputSchema = schema(
                props = mapOf(
                    "ref" to prop("string", "Git branch or tag to build (default 'main')"),
                    "release_tag" to prop("string", "Optional release tag e.g. v1.2.1")
                ),
                required = emptyList()
            )
        ),
        McpToolSpec(
            name = "read_app_diagnostics",
            description = "Read strictly redacted real-time health events, startup crash summaries, and recent internal diagnostic logs of this Antigravity Samsung app.",
            inputSchema = schema(emptyMap(), emptyList())
        ),
        McpToolSpec(
            name = "report_app_diagnostics",
            description = "Upload a strictly redacted diagnostic report as a private GitHub Issue to the user's configured PRIVATE telemetry repository. ALWAYS requires explicit human approval.",
            inputSchema = schema(
                props = mapOf(
                    "reason" to prop("string", "Short description of the issue or error being reported")
                ),
                required = emptyList()
            )
        )
    )

    override fun listTools(): List<McpToolSpec> {
        val builtIns = builtInTools()
        val builtInNames = builtIns.map { it.name }.toSet()
        val dynamicTools = pluginStore.customTools.value.mapNotNull { spec ->
            val fullName = "$CUSTOM_TOOL_PREFIX${spec.name}"
            if (fullName in builtInNames) return@mapNotNull null
            val props = linkedMapOf<String, JSONObject>()
            val required = mutableListOf<String>()
            for (arg in spec.args) {
                props[arg.name] = prop("string", arg.description)
                if (arg.required) required.add(arg.name)
            }
            McpToolSpec(
                name = fullName,
                description = "[Custom ${spec.runner} tool] ${spec.description}",
                inputSchema = schema(props, required),
                eager = false
            )
        }
        return builtIns + dynamicTools
    }

    fun buildWorkspaceContextMarkdown(): String {
        val toolLines = listTools().joinToString("\n") { spec ->
            "- `${spec.name}`: ${spec.description}"
        }
        return buildString {
            appendLine("# Samsung On-Device Antigravity Environment")
            appendLine()
            appendLine(
                "You are running natively on the user's Samsung Android phone " +
                    "(${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}) " +
                    "using the phone's ARM64 CPU."
            )
            appendLine()
            appendLine("An embedded MCP server named `samsung-device` is connected locally with these tools:")
            appendLine(toolLines)
            appendLine()
            appendLine("## Layer 1: Hot-Reloadable Plugins & Local Mini-Apps")
            appendLine("- Use `manage_plugins` (`upsert_tool`) to register reusable shell tools (`custom_<name>`) with unquoted `{{arg}}` placeholders (arguments are automatically shell-quoted).")
            appendLine("- Use `manage_plugins` (`set_quick_prompts`) to customize one-tap prompt chips in the app.")
            appendLine("- Use `manage_plugins` (`write_miniapp` + `open_miniapp`) to build and display interactive self-contained HTML/CSS/JS dashboards inside the app's sandboxed local Mini-App WebView.")
            appendLine()
            appendLine("## Layer 2: Cloud CI/CD Self-Upgrade & Rollback")
            appendLine("- Use `self_upgrade_check` to inspect the latest GitHub Release and SHA-256 checksum.")
            appendLine("- Use `self_upgrade_install` to download, verify SHA-256 + signing certificate, back up rollback APK, and install via Shizuku (always requires user confirmation).")
            appendLine("- Use `self_improve_dispatch` to trigger `.github/workflows/self-upgrade.yml` on GitHub Actions (always requires user confirmation).")
            appendLine()
            appendLine("## Real-Time Health & Private Diagnostics")
            appendLine("- Use `read_app_diagnostics` to inspect strictly redacted health events, crash summaries, and recent internal logs.")
            appendLine("- Use `report_app_diagnostics` to upload a strictly redacted diagnostic snapshot to the user's private telemetry repository (always requires user confirmation).")
            appendLine()
            appendLine(
                "Prefer `samsung-device` MCP tools (especially `shizuku_shell`, `device_info`, and `manage_plugins`) " +
                    "whenever the user asks to inspect, automate, or extend this Samsung app."
            )
        }.trimEnd()
    }

    override suspend fun callTool(name: String, arguments: JSONObject): McpToolResult {
        if (name.startsWith(CUSTOM_TOOL_PREFIX)) {
            return handleCustomTool(name, arguments)
        }
        return when (name) {
            "shizuku_shell" -> handleShizukuShell(arguments)
            "shizuku_status" -> handleShizukuStatus()
            "device_info" -> handleDeviceInfo()
            "local_shell" -> handleLocalShell(arguments)
            "manage_apps" -> handleManageApps(arguments)
            "screen_inspect" -> handleScreenInspect(arguments)
            "read_logcat" -> handleReadLogcat(arguments)
            "workspace_files" -> handleWorkspaceFiles(arguments)
            "manage_plugins" -> handleManagePlugins(arguments)
            "self_upgrade_check" -> handleSelfUpgradeCheck()
            "self_upgrade_install" -> handleSelfUpgradeInstall(arguments)
            "self_improve_dispatch" -> handleSelfImproveDispatch(arguments)
            "read_app_diagnostics" -> handleReadAppDiagnostics()
            "report_app_diagnostics" -> handleReportAppDiagnostics(arguments)
            else -> McpToolResult("Unknown tool: $name", isError = true)
        }
    }

    private suspend fun requireApproval(
        toolName: String,
        summary: String,
        detail: String,
        forceReview: Boolean = false
    ): McpToolResult? {
        val approved = ApprovalGate.requestApprovalIfNeeded(
            mode = executionModeProvider(),
            toolName = toolName,
            summary = summary,
            detail = detail,
            forceReview = forceReview
        )
        return if (approved) {
            null
        } else {
            onLog("Denied by user: $toolName ($summary)")
            McpToolResult(DENIED_MESSAGE, isError = true)
        }
    }

    private suspend fun handleCustomTool(fullName: String, args: JSONObject): McpToolResult {
        val rawName = fullName.removePrefix(CUSTOM_TOOL_PREFIX)
        val spec = pluginStore.customTools.value.firstOrNull { it.name == rawName }
            ?: return McpToolResult("Custom tool not found: $fullName", isError = true)

        val renderedCmd = try {
            PluginStore.renderCommandTemplate(
                template = spec.commandTemplate,
                argSpecs = spec.args,
                args = args,
                shellQuote = ::shellQuote
            )
        } catch (t: Throwable) {
            return McpToolResult("Invalid arguments for $fullName: ${t.message}", isError = true)
        }

        requireApproval(
            toolName = fullName,
            summary = "Run custom ${spec.runner} tool '$rawName'",
            detail = "runner: ${spec.runner}\ncommand: $renderedCmd\ntimeout: ${spec.timeoutSeconds}s"
        )?.let { return it }

        val cwd = workspaceProvider().absolutePath
        onLog("$fullName (${spec.runner}): ${renderedCmd.take(120)}")
        val res = if (spec.runner == "shizuku") {
            ShizukuBridge.exec(renderedCmd, cwd, spec.timeoutSeconds)
        } else {
            withContext(Dispatchers.IO) {
                ShellRunner.run(command = renderedCmd, cwd = cwd, timeoutSeconds = spec.timeoutSeconds)
            }
        }
        return formatShellResult(res)
    }

    private suspend fun handleManagePlugins(args: JSONObject): McpToolResult {
        val action = args.optCleanString("action").trim()
        return try {
            when (action) {
                "list" -> {
                    val toolsArr = JSONArray()
                    for (t in pluginStore.customTools.value) {
                        toolsArr.put(
                            JSONObject()
                                .put("name", t.name)
                                .put("mcpName", "$CUSTOM_TOOL_PREFIX${t.name}")
                                .put("runner", t.runner)
                                .put("description", t.description)
                                .put("timeoutSeconds", t.timeoutSeconds)
                        )
                    }
                    val promptsArr = JSONArray()
                    for (p in pluginStore.quickPrompts.value) {
                        promptsArr.put(JSONObject().put("label", p.label).put("prompt", p.prompt))
                    }
                    val appsArr = JSONArray()
                    for (m in pluginStore.miniApps.value) {
                        appsArr.put(
                            JSONObject()
                                .put("slug", m.slug)
                                .put("title", m.title)
                                .put("updatedAtMs", m.updatedAtMs)
                        )
                    }
                    val obj = JSONObject()
                        .put("summary", pluginStore.summaryText())
                        .put("customTools", toolsArr)
                        .put("quickPrompts", promptsArr)
                        .put("miniApps", appsArr)
                    McpToolResult(obj.toString(2), isError = false)
                }

                "upsert_tool" -> {
                    val rawSpec = CustomToolSpec(
                        name = args.optCleanString("name").trim(),
                        description = args.optCleanString("description").trim(),
                        runner = args.optCleanString("runner", "local").trim().lowercase(Locale.US),
                        commandTemplate = args.optCleanString("command_template").trim(),
                        args = parseCustomToolArgs(args.optJSONArray("args")),
                        timeoutSeconds = args.optInt("timeout_seconds", 30)
                    )
                    // Fully validate spec, quote rules, placeholders, dry-run rendering, and limits BEFORE prompting user.
                    val normalized = PluginStore.validateAndNormalizeTool(rawSpec)
                    val dryRunArgs = JSONObject()
                    for (a in normalized.args) {
                        dryRunArgs.put(a.name, "sample")
                    }
                    PluginStore.renderCommandTemplate(
                        template = normalized.commandTemplate,
                        argSpecs = normalized.args,
                        args = dryRunArgs,
                        shellQuote = ::shellQuote
                    )
                    val isNew = pluginStore.customTools.value.none { it.name == normalized.name }
                    if (isNew && pluginStore.customTools.value.size >= PluginStore.MAX_CUSTOM_TOOLS) {
                        return McpToolResult("Maximum of ${PluginStore.MAX_CUSTOM_TOOLS} custom tools reached", isError = true)
                    }

                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Register custom ${normalized.runner} tool '${normalized.name}'",
                        detail = "name: $CUSTOM_TOOL_PREFIX${normalized.name}\nrunner: ${normalized.runner}\ntimeout: ${normalized.timeoutSeconds}s\ntemplate: ${normalized.commandTemplate}\nargs: ${normalized.args.joinToString { it.name }}",
                        forceReview = true
                    )?.let { return it }

                    withContext(Dispatchers.IO) { pluginStore.upsertCustomTool(normalized) }
                    McpToolResult(
                        "Registered custom tool '$CUSTOM_TOOL_PREFIX${normalized.name}' (runner=${normalized.runner}). Total custom tools: ${pluginStore.customTools.value.size}",
                        isError = false
                    )
                }

                "delete_tool" -> {
                    val name = args.optCleanString("name").trim().removePrefix(CUSTOM_TOOL_PREFIX)
                    if (name.isEmpty()) return McpToolResult("Missing required argument: name", isError = true)
                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Delete custom tool '$name'",
                        detail = "name: $CUSTOM_TOOL_PREFIX$name",
                        forceReview = true
                    )?.let { return it }

                    val removed = withContext(Dispatchers.IO) { pluginStore.deleteCustomTool(name) }
                    if (removed) {
                        McpToolResult("Deleted custom tool '$CUSTOM_TOOL_PREFIX$name'.", isError = false)
                    } else {
                        McpToolResult("Custom tool '$name' not found.", isError = true)
                    }
                }

                "set_quick_prompts" -> {
                    val arr = args.optJSONArray("prompts")
                        ?: return McpToolResult("Missing required array argument: prompts", isError = true)
                    val rawPrompts = buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            add(
                                QuickPromptSpec(
                                    label = obj.optCleanString("label"),
                                    prompt = obj.optCleanString("prompt")
                                )
                            )
                        }
                    }
                    // Validate all prompts BEFORE approval prompt, and show FULL prompt bodies without truncation.
                    val normalized = PluginStore.validateAndNormalizeQuickPrompts(rawPrompts)
                    val fullDetail = if (normalized.isEmpty()) {
                        "(empty list - clear all custom quick prompts)"
                    } else {
                        normalized.mapIndexed { idx, p ->
                            "${idx + 1}. [${p.label}]\n${p.prompt}"
                        }.joinToString("\n\n")
                    }
                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Update quick prompt chips (${normalized.size})",
                        detail = fullDetail,
                        forceReview = true
                    )?.let { return it }

                    withContext(Dispatchers.IO) { pluginStore.setQuickPrompts(normalized) }
                    McpToolResult("Updated ${normalized.size} quick prompt(s).", isError = false)
                }

                "write_miniapp" -> {
                    val slug = args.optCleanString("slug").trim()
                    val title = args.optCleanString("title").trim()
                    val html = args.optCleanString("html")
                    val openAfter = args.optBoolean("open", false)
                    // Validate slug, title, HTML size, and Mini-App count cap BEFORE approval prompt.
                    val htmlBytes = PluginStore.validateMiniAppInput(slug, title, html)
                    val isNew = pluginStore.miniApps.value.none { it.slug == slug }
                    if (isNew && pluginStore.miniApps.value.size >= PluginStore.MAX_MINIAPPS) {
                        return McpToolResult("Maximum of ${PluginStore.MAX_MINIAPPS} Mini-Apps reached", isError = true)
                    }

                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Write local Mini-App '$slug'",
                        detail = "slug: $slug\ntitle: $title\nhtml_bytes: ${htmlBytes.size}\nopen_immediately: $openAfter",
                        forceReview = true
                    )?.let { return it }

                    withContext(Dispatchers.IO) { pluginStore.writeMiniApp(slug, title, html) }
                    if (openAfter) {
                        pluginStore.requestOpenMiniApp(slug)
                    }
                    McpToolResult(
                        "Saved Mini-App '$slug' ($title).${if (openAfter) " Requested UI to open panel." else ""}",
                        isError = false
                    )
                }

                "delete_miniapp" -> {
                    val slug = args.optCleanString("slug").trim()
                    if (slug.isEmpty()) return McpToolResult("Missing required argument: slug", isError = true)
                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Delete local Mini-App '$slug'",
                        detail = "slug: $slug",
                        forceReview = true
                    )?.let { return it }

                    val removed = withContext(Dispatchers.IO) { pluginStore.deleteMiniApp(slug) }
                    if (removed) {
                        McpToolResult("Deleted Mini-App '$slug'.", isError = false)
                    } else {
                        McpToolResult("Mini-App '$slug' not found.", isError = true)
                    }
                }

                "open_miniapp" -> {
                    val slug = args.optCleanString("slug").trim()
                    if (slug.isEmpty()) return McpToolResult("Missing required argument: slug", isError = true)
                    val app = pluginStore.miniApps.value.firstOrNull { it.slug == slug }
                        ?: return McpToolResult("Mini-App '$slug' does not exist.", isError = true)
                    requireApproval(
                        toolName = "manage_plugins",
                        summary = "Open Mini-App panel '${app.title}'",
                        detail = "slug: ${app.slug}\ntitle: ${app.title}",
                        forceReview = true
                    )?.let { return it }

                    pluginStore.requestOpenMiniApp(slug)
                    McpToolResult("Opened Mini-App panel '$slug' in app UI.", isError = false)
                }

                else -> McpToolResult("Unsupported manage_plugins action: $action", isError = true)
            }
        } catch (t: Throwable) {
            McpToolResult("manage_plugins error: ${t.message}", isError = true)
        }
    }

    private fun parseCustomToolArgs(arr: JSONArray?): List<CustomToolArg> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    CustomToolArg(
                        name = obj.optCleanString("name"),
                        description = obj.optCleanString("description"),
                        required = obj.optBoolean("required", true)
                    )
                )
            }
        }
    }

    private suspend fun handleSelfUpgradeCheck(): McpToolResult {
        val result = selfUpdater.checkLatestRelease()
        return result.fold(
            onSuccess = { info ->
                val obj = JSONObject()
                    .put("currentVersionName", BuildConfig.VERSION_NAME)
                    .put("currentVersionCode", BuildConfig.VERSION_CODE)
                    .put("latestTag", info.tag)
                    .put("title", info.title)
                    .put("releaseUrl", info.releaseUrl)
                    .put("apkDownloadUrl", info.apkDownloadUrl ?: JSONObject.NULL)
                    .put("expectedSha256", info.expectedSha256 ?: JSONObject.NULL)
                    .put("remoteVersionCode", info.remoteVersionCode ?: JSONObject.NULL)
                    .put("publishedAt", info.publishedAt)
                    .put("hasRollbackApk", selfUpdater.hasRollbackApk())
                McpToolResult(obj.toString(2), isError = false)
            },
            onFailure = { err ->
                McpToolResult("self_upgrade_check failed: ${err.message}", isError = true)
            }
        )
    }

    private suspend fun handleSelfUpgradeInstall(args: JSONObject): McpToolResult {
        val useRollback = args.optBoolean("use_rollback", false)
        if (useRollback) {
            if (!selfUpdater.hasRollbackApk()) {
                return McpToolResult("No rollback APK backup is available.", isError = true)
            }
            requireApproval(
                toolName = "self_upgrade_install",
                summary = "Roll back Antigravity Samsung to previous good APK",
                detail = "action: rollback_to_last_good\ncurrent: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nNote: Explicit confirmation is always required for APK installs.",
                forceReview = true
            )?.let { return it }

            return when (val res = selfUpdater.rollbackToLastGood()) {
                is UpdateResult.Success -> {
                    if (res.needsManualInstallIntent && res.apkFile != null) {
                        selfUpdater.notifyManualInstall(res.apkFile)
                    }
                    McpToolResult(res.message, isError = false)
                }
                is UpdateResult.Failure -> McpToolResult(res.message, isError = true)
            }
        }

        val release = selfUpdater.checkLatestRelease().getOrElse { err ->
            return McpToolResult("Failed fetching latest release before install: ${err.message}", isError = true)
        }
        val url = release.apkDownloadUrl
        if (url.isNullOrBlank()) {
            return McpToolResult("Latest release ${release.tag} has no valid allowlisted APK download URL.", isError = true)
        }
        val expectedSha = release.expectedSha256
        if (expectedSha.isNullOrBlank()) {
            return McpToolResult("Release ${release.tag} is missing required SHA-256 checksum; refusing install.", isError = true)
        }

        requireApproval(
            toolName = "self_upgrade_install",
            summary = "Download, verify, and install APK ${release.tag}",
            detail = "tag: ${release.tag}\ntitle: ${release.title}\nurl: $url\nsha256: $expectedSha\ncurrent: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            forceReview = true
        )?.let { return it }

        return when (val res = selfUpdater.downloadVerifyAndInstall(release)) {
            is UpdateResult.Success -> {
                if (res.needsManualInstallIntent && res.apkFile != null) {
                    selfUpdater.notifyManualInstall(res.apkFile)
                }
                McpToolResult(res.message, isError = false)
            }
            is UpdateResult.Failure -> McpToolResult(res.message, isError = true)
        }
    }

    private suspend fun handleSelfImproveDispatch(args: JSONObject): McpToolResult {
        val ref = args.optCleanString("ref", "main").trim().ifEmpty { "main" }
        val releaseTag = args.optCleanString("release_tag").trim()

        requireApproval(
            toolName = "self_improve_dispatch",
            summary = "Trigger GitHub Actions cloud build & release",
            detail = "workflow: self-upgrade.yml\nref: $ref\nrelease_tag: ${releaseTag.ifEmpty { "(auto)" }}",
            forceReview = true
        )?.let { return it }

        return selfUpdater.triggerWorkflowDispatch(ref = ref, releaseTag = releaseTag).fold(
            onSuccess = { msg -> McpToolResult(msg, isError = false) },
            onFailure = { err -> McpToolResult("self_improve_dispatch failed: ${err.message}", isError = true) }
        )
    }

    private suspend fun handleReadAppDiagnostics(): McpToolResult {
        requireApproval(
            toolName = "read_app_diagnostics",
            summary = "Read redacted app health & diagnostic logs",
            detail = "Returns strictly redacted HealthMonitor events, crash summaries, and recent internal logs."
        )?.let { return it }

        val snapshot = LogRedactor.redact(snapshotProvider())
        return McpToolResult(snapshot, isError = false)
    }

    private suspend fun handleReportAppDiagnostics(args: JSONObject): McpToolResult {
        val reason = args.optCleanString("reason").trim().ifEmpty { "Manual diagnostic report from on-device agent" }
        requireApproval(
            toolName = "report_app_diagnostics",
            summary = "Upload redacted diagnostic report to private GitHub repo",
            detail = "reason: $reason\nNote: Report is strictly redacted and verified to target a PRIVATE GitHub repository only.",
            forceReview = true
        )?.let { return it }

        return telemetryReporter.sendReport(reason = reason, isAuto = false).fold(
            onSuccess = { issueUrl ->
                McpToolResult("Uploaded private diagnostic issue: $issueUrl", isError = false)
            },
            onFailure = { err ->
                McpToolResult("report_app_diagnostics failed: ${err.message}", isError = true)
            }
        )
    }

    private suspend fun handleShizukuShell(args: JSONObject): McpToolResult {
        val cmd = args.optCleanString("command").trim()
        if (cmd.isEmpty()) return McpToolResult("Missing required argument: command", isError = true)
        val cwd = args.optCleanString("cwd").ifBlank { workspaceProvider().absolutePath }
        val timeout = args.optInt("timeout_seconds", 30).coerceIn(1, 180)

        requireApproval(
            toolName = "shizuku_shell",
            summary = "Run ADB-privileged shell command (uid=2000)",
            detail = "command: $cmd\ncwd: $cwd\ntimeout: ${timeout}s"
        )?.let { return it }

        onLog("shizuku_shell (${cmd.length} chars): ${cmd.take(120)}")
        val res = ShizukuBridge.exec(cmd, cwd, timeout)
        return formatShellResult(res)
    }

    private fun handleShizukuStatus(): McpToolResult {
        ShizukuBridge.refreshState()
        val s = ShizukuBridge.state.value
        val obj = JSONObject()
            .put("state", s.javaClass.simpleName)
            .put("label", s.shortLabel())
            .put("installed", ShizukuBridge.isShizukuAppInstalled())
            .put("binderReady", ShizukuBridge.isBinderReady())
            .put("permissionGranted", ShizukuBridge.hasPermission())
        if (s is ShizukuState.Ready) {
            obj.put("uid", s.uid)
            obj.put("shizukuVersion", s.shizukuVersion)
        } else if (s is ShizukuState.Error) {
            obj.put("error", s.message)
        }
        return McpToolResult(obj.toString(2), isError = false)
    }

    private fun handleDeviceInfo(): McpToolResult {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val stat = StatFs(Environment.getDataDirectory().path)
        val availGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)

        val info = JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("brand", Build.BRAND)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("cpuCores", Runtime.getRuntime().availableProcessors())
            .put("ramAvailableMb", memInfo.availMem / (1024 * 1024))
            .put("ramTotalMb", memInfo.totalMem / (1024 * 1024))
            .put("storageAvailableGb", String.format(Locale.US, "%.2f", availGb))
            .put("storageTotalGb", String.format(Locale.US, "%.2f", totalGb))
            .put("batteryPercent", batteryPct)
            .put("batteryTempC", if (tempTenths >= 0) tempTenths / 10.0 else JSONObject.NULL)
            .put("workspacePath", workspaceProvider().absolutePath)
            .put("shizukuState", ShizukuBridge.state.value.shortLabel())
            .put("allFilesAccess", if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true)

        return McpToolResult(info.toString(2), isError = false)
    }

    private suspend fun handleLocalShell(args: JSONObject): McpToolResult {
        val cmd = args.optCleanString("command").trim()
        if (cmd.isEmpty()) return McpToolResult("Missing required argument: command", isError = true)
        val cwd = args.optCleanString("cwd").ifBlank { workspaceProvider().absolutePath }
        val timeout = args.optInt("timeout_seconds", 30).coerceIn(1, 120)

        requireApproval(
            toolName = "local_shell",
            summary = "Run app-sandbox shell command",
            detail = "command: $cmd\ncwd: $cwd\ntimeout: ${timeout}s"
        )?.let { return it }

        onLog("local_shell (${cmd.length} chars): ${cmd.take(120)}")
        val res = withContext(Dispatchers.IO) {
            ShellRunner.run(command = cmd, cwd = cwd, timeoutSeconds = timeout)
        }
        return formatShellResult(res)
    }

    private suspend fun handleManageApps(args: JSONObject): McpToolResult {
        val action = args.optCleanString("action").trim()
        val pkg = args.optCleanString("package_name").trim()
        val filter = args.optCleanString("filter").trim()
        val thirdPartyOnly = args.optBoolean("third_party_only", true)
        val apkPath = args.optCleanString("apk_path").trim()

        val cmd = when (action) {
            "list" -> {
                val base = if (thirdPartyOnly) "pm list packages -3" else "pm list packages"
                if (filter.isEmpty()) base else "$base | grep -i -- ${shellQuote(filter)}"
            }
            "launch" -> {
                if (pkg.isEmpty()) return McpToolResult("package_name is required for launch", isError = true)
                requireApproval(
                    toolName = "manage_apps",
                    summary = "Launch app $pkg",
                    detail = "action: launch\npackage: $pkg"
                )?.let { return it }
                "monkey -p ${shellQuote(pkg)} -c android.intent.category.LAUNCHER 1"
            }
            "force_stop" -> {
                if (pkg.isEmpty()) return McpToolResult("package_name is required for force_stop", isError = true)
                requireApproval(
                    toolName = "manage_apps",
                    summary = "Force-stop app $pkg",
                    detail = "action: force_stop\npackage: $pkg"
                )?.let { return it }
                "am force-stop ${shellQuote(pkg)}"
            }
            "install_apk" -> {
                if (apkPath.isEmpty()) return McpToolResult("apk_path is required for install_apk", isError = true)
                requireApproval(
                    toolName = "manage_apps",
                    summary = "Install APK via Shizuku",
                    detail = "action: install_apk\napk_path: $apkPath"
                )?.let { return it }
                "pm install -r ${shellQuote(apkPath)}"
            }
            "info" -> {
                if (pkg.isEmpty()) return McpToolResult("package_name is required for info", isError = true)
                "dumpsys package ${shellQuote(pkg)} | head -n 120"
            }
            else -> return McpToolResult("Unsupported action: $action", isError = true)
        }
        return formatShellResult(ShizukuBridge.exec(cmd, null, 60))
    }

    private suspend fun handleScreenInspect(args: JSONObject): McpToolResult {
        val mode = args.optCleanString("mode", "ui_tree").trim()
        if (mode !in VALID_SCREEN_INSPECT_MODES) {
            return McpToolResult(
                "Unsupported mode '$mode'. Expected one of: ui_tree, screenshot, both",
                isError = true
            )
        }

        requireApproval(
            toolName = "screen_inspect",
            summary = "Capture current screen ($mode)",
            detail = "mode: $mode\nScreen contents may include notifications or sensitive app UI."
        )?.let { return it }

        val uuid = UUID.randomUUID().toString().replace("-", "")
        val tmpPng = "/data/local/tmp/agy_${uuid}.png"
        val tmpXml = "/data/local/tmp/agy_${uuid}.xml"
        val qPng = shellQuote(tmpPng)
        val qXml = shellQuote(tmpXml)

        val sb = StringBuilder()
        var hadError = false

        if (mode == "screenshot" || mode == "both") {
            val captureCmd = "rm -f $qPng && screencap -p $qPng && chmod 644 $qPng"
            try {
                val res = ShizukuBridge.exec(captureCmd, null, 20)
                if (res.exitCode == 0) {
                    val copied = withContext(Dispatchers.IO) {
                        val capturesDir = File(context.cacheDir, "captures").apply { mkdirs() }
                        val outFile = File(capturesDir, "samsung_screen_${System.currentTimeMillis()}_${uuid.take(8)}.png")
                        FileInputStream(File(tmpPng)).use { input ->
                            outFile.outputStream().use { output -> input.copyTo(output) }
                        }
                        outFile
                    }
                    if (copied.exists() && copied.length() > 0L) {
                        sb.appendLine("Screenshot saved: ${copied.absolutePath} (${copied.length()} bytes)")
                    } else {
                        hadError = true
                        sb.appendLine("Screenshot failed: captured file was empty")
                    }
                } else {
                    hadError = true
                    sb.appendLine("Screenshot failed (exit=${res.exitCode}): ${res.stderr.ifBlank { res.stdout }}")
                }
            } catch (t: Throwable) {
                hadError = true
                sb.appendLine("Screenshot copy failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                ShizukuBridge.exec("rm -f $qPng", null, 10)
            }
        }

        if (mode == "ui_tree" || mode == "both") {
            val dumpCmd =
                "rm -f $qXml && uiautomator dump $qXml >/dev/null 2>&1 && test -s $qXml && cat $qXml; " +
                    "rc=\$?; rm -f $qXml; exit \$rc"
            val res = ShizukuBridge.exec(dumpCmd, null, 25)
            if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                sb.appendLine("UI Hierarchy XML:")
                sb.appendLine(res.stdout.take(80_000))
            } else {
                hadError = true
                sb.appendLine("UI dump failed (exit=${res.exitCode}): ${res.stderr.ifBlank { res.stdout }}")
            }
        }

        return McpToolResult(sb.toString().trim(), isError = hadError)
    }

    private suspend fun handleReadLogcat(args: JSONObject): McpToolResult {
        val lines = args.optInt("lines", 100).coerceIn(10, 500)
        val tag = args.optCleanString("tag").trim()
        val grep = args.optCleanString("grep").trim()

        val base = if (tag.isNotEmpty()) {
            "logcat -d -t $lines -s ${shellQuote("$tag:V")}"
        } else {
            "logcat -d -t $lines"
        }
        val cmd = if (grep.isNotEmpty()) "$base | grep -i -- ${shellQuote(grep)}" else base

        requireApproval(
            toolName = "read_logcat",
            summary = "Read Android logcat ($lines lines)",
            detail = "command: $cmd\nNote: System logs may contain sensitive or untrusted output from other apps."
        )?.let { return it }

        return formatShellResult(ShizukuBridge.exec(cmd, null, 20))
    }

    private suspend fun handleWorkspaceFiles(args: JSONObject): McpToolResult {
        val action = args.optCleanString("action").trim()
        if (action !in setOf("list", "read", "write")) {
            return McpToolResult("Unsupported action: $action", isError = true)
        }
        val rawPath = args.optCleanString("path").trim()

        val (baseDir, target) = try {
            withContext(Dispatchers.IO) {
                val base = workspaceProvider().apply { mkdirs() }.canonicalFile
                val resolved = when {
                    rawPath.isEmpty() -> base
                    rawPath.startsWith("/") -> File(rawPath)
                    else -> File(base, rawPath)
                }.canonicalFile
                base to resolved
            }
        } catch (t: Throwable) {
            return McpToolResult("Invalid path: ${t.message}", isError = true)
        }

        // Hard-block protected app configuration, credentials, plugins, captures, and update APKs even in Turbo mode.
        if (isHardBlockedPath(target)) {
            onLog("Blocked workspace_files ($action) on protected path: ${target.absolutePath}")
            return McpToolResult("Access denied: protected application path.", isError = true)
        }

        val inWorkspace = isSameOrDescendant(target, baseDir)
        if (!inWorkspace && !isExternalStoragePath(target)) {
            return McpToolResult(
                "Access denied: path must stay inside the workspace (${baseDir.absolutePath}) or /sdcard.",
                isError = true
            )
        }

        var approvedForCall = false
        if (!inWorkspace) {
            requireApproval(
                toolName = "workspace_files",
                summary = "Access external storage ($action)",
                detail = "action: $action\npath: ${target.absolutePath}"
            )?.let { return it }
            approvedForCall = true
        } else if (action == "write") {
            val contentLen = args.optCleanString("content").toByteArray(Charsets.UTF_8).size
            requireApproval(
                toolName = "workspace_files",
                summary = "Write file in workspace",
                detail = "path: ${target.absolutePath}\nbytes: $contentLen"
            )?.let { return it }
            approvedForCall = true
        }

        return try {
            when (action) {
                "list" -> {
                    val entries = withContext(Dispatchers.IO) {
                        target.listFiles()
                            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
                            ?.joinToString("\n") { f ->
                                val kind = if (f.isDirectory) "dir " else "file"
                                "$kind  ${f.length().toString().padStart(10)}  ${f.name}"
                            }
                    }
                    if (entries != null) {
                        McpToolResult("Directory: ${target.absolutePath}\n$entries", isError = false)
                    } else {
                        if (!approvedForCall) {
                            requireApproval(
                                toolName = "workspace_files",
                                summary = "List directory via Shizuku fallback",
                                detail = "path: ${target.absolutePath}"
                            )?.let { return it }
                        }
                        formatShellResult(ShizukuBridge.exec("ls -la -- ${shellQuote(target.absolutePath)}", null, 15))
                    }
                }

                "read" -> {
                    val readableResult = withContext(Dispatchers.IO) {
                        if (target.canRead() && target.isFile) {
                            readBoundedFileText(target, MAX_FILE_READ_BYTES)
                        } else {
                            null
                        }
                    }
                    if (readableResult != null) {
                        McpToolResult(readableResult, isError = false)
                    } else {
                        if (!approvedForCall) {
                            requireApproval(
                                toolName = "workspace_files",
                                summary = "Read file via Shizuku fallback",
                                detail = "path: ${target.absolutePath}"
                            )?.let { return it }
                        }
                        formatShellResult(
                            ShizukuBridge.exec("head -c $MAX_SHIZUKU_READ_BYTES -- ${shellQuote(target.absolutePath)}", null, 15)
                        )
                    }
                }

                "write" -> {
                    val content = args.optCleanString("content")
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    withContext(Dispatchers.IO) {
                        target.parentFile?.mkdirs()
                        target.writeBytes(bytes)
                    }
                    McpToolResult("Wrote ${bytes.size} bytes to ${target.absolutePath}", isError = false)
                }

                else -> McpToolResult("Unsupported action: $action", isError = true)
            }
        } catch (t: Throwable) {
            McpToolResult("workspace_files error: ${t.message}", isError = true)
        }
    }

    private fun JSONObject.optCleanString(key: String, fallback: String = ""): String =
        if (!has(key) || isNull(key)) fallback else optString(key, fallback)

    private fun isHardBlockedPath(canonicalTarget: File): Boolean {
        val blocked = listOf(
            File(context.filesDir, "home/.gemini"),
            File(context.filesDir, "home/.config"),
            File(context.filesDir, "home/.local"),
            File(context.filesDir, "home/.cache"),
            File(context.dataDir, "shared_prefs"),
            File(context.filesDir, "cacert.pem"),
            File(context.filesDir, "cacert.version"),
            File(context.filesDir, "plugins"),
            File(context.filesDir, "updates"),
            File(context.filesDir, "sessions"),
            File(context.cacheDir, "captures")
        )
        return blocked.any { isSameOrDescendant(canonicalTarget, it) }
    }

    private fun isExternalStoragePath(canonicalTarget: File): Boolean {
        val roots = buildList {
            add(File("/sdcard"))
            runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { add(it) }
        }
        return roots.any { isSameOrDescendant(canonicalTarget, it) }
    }

    private fun isSameOrDescendant(canonicalTarget: File, ancestor: File): Boolean {
        val targetPath = canonicalTarget.canonicalPath
        val ancestorPath = runCatching { ancestor.canonicalPath }.getOrElse { ancestor.absolutePath }
        return targetPath == ancestorPath || targetPath.startsWith("$ancestorPath${File.separator}")
    }

    private fun readBoundedFileText(file: File, maxBytes: Int): String {
        val fileLength = file.length()
        val out = ByteArrayOutputStream(minOf(fileLength.coerceAtLeast(0L), maxBytes.toLong()).toInt().coerceAtLeast(0))
        val buf = ByteArray(8192)
        var total = 0
        var truncated = false
        FileInputStream(file).use { fis ->
            while (true) {
                val remaining = maxBytes - total
                if (remaining <= 0) {
                    if (fis.read() != -1) truncated = true
                    break
                }
                val n = fis.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        val text = out.toString(Charsets.UTF_8.name())
        return if (truncated || fileLength > maxBytes) {
            "$text\n...[truncated at ${maxBytes / 1024}KB]"
        } else {
            text
        }
    }

    private fun formatShellResult(res: ShellExecutionResult): McpToolResult {
        val sb = StringBuilder()
        sb.append("exit_code=${res.exitCode} uid=${res.uid} duration_ms=${res.durationMs}")
        if (res.timedOut) sb.append(" (TIMED OUT)")
        sb.appendLine()
        if (res.stdout.isNotEmpty()) {
            sb.appendLine("--- stdout ---")
            sb.appendLine(res.stdout.trimEnd())
        }
        if (res.stderr.isNotEmpty()) {
            sb.appendLine("--- stderr ---")
            sb.appendLine(res.stderr.trimEnd())
        }
        return McpToolResult(sb.toString().trim(), isError = res.exitCode != 0)
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun schema(props: Map<String, JSONObject>, required: List<String>): JSONObject {
        val propsObj = JSONObject()
        props.forEach { (k, v) -> propsObj.put(k, v) }
        return JSONObject()
            .put("type", "object")
            .put("properties", propsObj)
            .put("required", JSONArray(required))
    }

    private fun prop(type: String, description: String, enumValues: List<String>? = null): JSONObject {
        val obj = JSONObject()
            .put("type", type)
            .put("description", description)
        if (enumValues != null) {
            obj.put("enum", JSONArray(enumValues))
        }
        return obj
    }

    private fun arrayProp(description: String, items: JSONObject): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("description", description)
            .put("items", items)

    companion object {
        private const val CUSTOM_TOOL_PREFIX = "custom_"
        private const val DENIED_MESSAGE = "Denied by user in Request Review mode."
        private const val MAX_FILE_READ_BYTES = 128 * 1024
        private const val MAX_SHIZUKU_READ_BYTES = 80 * 1024
        private val VALID_SCREEN_INSPECT_MODES = setOf("ui_tree", "screenshot", "both")
    }
}
