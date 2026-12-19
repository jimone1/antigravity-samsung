package com.antigravity.samsung.mcp

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.antigravity.samsung.runtime.ApprovalGate
import com.antigravity.samsung.runtime.ExecutionMode
import com.antigravity.samsung.runtime.ShellExecutionResult
import com.antigravity.samsung.runtime.ShellRunner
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
    private val onLog: (String) -> Unit
) : McpToolExecutor {

    override fun listTools(): List<McpToolSpec> = listOf(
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
        )
    )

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
            appendLine(
                "Prefer `samsung-device` MCP tools (especially `shizuku_shell` and `device_info`) " +
                    "whenever the user asks to inspect or control their Samsung phone."
            )
        }.trimEnd()
    }

    override suspend fun callTool(name: String, arguments: JSONObject): McpToolResult {
        return when (name) {
            "shizuku_shell" -> handleShizukuShell(arguments)
            "shizuku_status" -> handleShizukuStatus()
            "device_info" -> handleDeviceInfo()
            "local_shell" -> handleLocalShell(arguments)
            "manage_apps" -> handleManageApps(arguments)
            "screen_inspect" -> handleScreenInspect(arguments)
            "read_logcat" -> handleReadLogcat(arguments)
            "workspace_files" -> handleWorkspaceFiles(arguments)
            else -> McpToolResult("Unknown tool: $name", isError = true)
        }
    }

    private suspend fun requireApproval(
        toolName: String,
        summary: String,
        detail: String
    ): McpToolResult? {
        val approved = ApprovalGate.requestApprovalIfNeeded(
            mode = executionModeProvider(),
            toolName = toolName,
            summary = summary,
            detail = detail
        )
        return if (approved) {
            null
        } else {
            onLog("Denied by user in Request Review mode: $toolName ($summary)")
            McpToolResult(DENIED_MESSAGE, isError = true)
        }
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

        // Hard-block protected app configuration and credential storage even in Turbo mode.
        if (isHardBlockedPath(target)) {
            onLog("Blocked workspace_files ($action) on protected path: ${target.absolutePath}")
            return McpToolResult("Access denied: protected application config path.", isError = true)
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
        if (isNull(key)) fallback else optString(key, fallback)

    private fun isHardBlockedPath(canonicalTarget: File): Boolean {
        val blocked = listOf(
            File(context.filesDir, "home/.gemini"),
            File(context.dataDir, "shared_prefs"),
            File(context.filesDir, "cacert.pem")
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

    companion object {
        private const val DENIED_MESSAGE = "Denied by user in Request Review mode."
        private const val MAX_FILE_READ_BYTES = 128 * 1024
        private const val MAX_SHIZUKU_READ_BYTES = 80 * 1024
        private val VALID_SCREEN_INSPECT_MODES = setOf("ui_tree", "screenshot", "both")
    }
}
