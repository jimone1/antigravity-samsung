package com.antigravity.samsung.runtime

import android.content.Context
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

data class CustomToolArg(
    val name: String,
    val description: String,
    val required: Boolean = true
)

data class CustomToolSpec(
    val name: String,
    val description: String,
    val runner: String,
    val commandTemplate: String,
    val args: List<CustomToolArg> = emptyList(),
    val timeoutSeconds: Int = 30
)

data class QuickPromptSpec(
    val label: String,
    val prompt: String
)

data class MiniAppSpec(
    val slug: String,
    val title: String,
    val updatedAtMs: Long
)

/**
 * Private on-device store for hot-reloadable Layer 1 extensions:
 * custom shell tools, quick prompt chips, and sandboxed local HTML Mini-App panels.
 * Stored strictly under `context.filesDir/plugins` (never on shared storage).
 */
class PluginStore(context: Context) {
    private val lock = Any()
    private val pluginsRoot: File = File(context.applicationContext.filesDir, "plugins")
    private val toolsFile: File = File(pluginsRoot, "tools.json")
    private val promptsFile: File = File(pluginsRoot, "quick_prompts.json")
    private val miniAppsDir: File = File(pluginsRoot, "miniapps")

    private var inSafeMode: Boolean = false

    private val _customTools = MutableStateFlow<List<CustomToolSpec>>(emptyList())
    val customTools: StateFlow<List<CustomToolSpec>> = _customTools.asStateFlow()

    private val _quickPrompts = MutableStateFlow<List<QuickPromptSpec>>(emptyList())
    val quickPrompts: StateFlow<List<QuickPromptSpec>> = _quickPrompts.asStateFlow()

    private val _miniApps = MutableStateFlow<List<MiniAppSpec>>(emptyList())
    val miniApps: StateFlow<List<MiniAppSpec>> = _miniApps.asStateFlow()

    private val openMiniAppChannel = Channel<String>(Channel.BUFFERED)
    val openMiniAppEvents: Flow<String> = openMiniAppChannel.receiveAsFlow()

    fun reload(safeMode: Boolean = false) {
        synchronized(lock) {
            inSafeMode = safeMode
            if (safeMode) {
                _customTools.value = emptyList()
                _quickPrompts.value = emptyList()
                _miniApps.value = emptyList()
                return
            }
            _customTools.value = loadCustomToolsLocked()
            _quickPrompts.value = loadQuickPromptsLocked()
            _miniApps.value = loadMiniAppsLocked()
        }
    }

    fun upsertCustomTool(spec: CustomToolSpec) {
        val normalized = validateAndNormalizeTool(spec)
        synchronized(lock) {
            checkNotSafeModeLocked()
            val current = _customTools.value.toMutableList()
            val idx = current.indexOfFirst { it.name == normalized.name }
            if (idx >= 0) {
                current[idx] = normalized
            } else {
                if (current.size >= MAX_CUSTOM_TOOLS) {
                    throw IllegalStateException("Maximum of $MAX_CUSTOM_TOOLS custom tools reached")
                }
                current.add(normalized)
            }
            saveCustomToolsLocked(current)
            _customTools.value = current.toList()
        }
    }

    fun deleteCustomTool(name: String): Boolean {
        val trimmed = name.trim()
        synchronized(lock) {
            checkNotSafeModeLocked()
            val current = _customTools.value.toMutableList()
            val removed = current.removeAll { it.name == trimmed }
            if (removed) {
                saveCustomToolsLocked(current)
                _customTools.value = current.toList()
            }
            return removed
        }
    }

    fun setQuickPrompts(prompts: List<QuickPromptSpec>) {
        val normalized = validateAndNormalizeQuickPrompts(prompts)
        synchronized(lock) {
            checkNotSafeModeLocked()
            saveQuickPromptsLocked(normalized)
            _quickPrompts.value = normalized
        }
    }

    fun writeMiniApp(slug: String, title: String, htmlContent: String) {
        val cleanSlug = slug.trim()
        val cleanTitle = title.trim()
        val htmlBytes = validateMiniAppInput(cleanSlug, cleanTitle, htmlContent)

        synchronized(lock) {
            checkNotSafeModeLocked()
            val alreadyExists = _miniApps.value.any { it.slug == cleanSlug }
            if (!alreadyExists && _miniApps.value.size >= MAX_MINIAPPS) {
                throw IllegalStateException("Maximum of $MAX_MINIAPPS Mini-Apps reached")
            }

            miniAppsDir.mkdirs()
            val appDir = File(miniAppsDir, cleanSlug)
            appDir.mkdirs()
            val indexFile = resolveSafeMiniAppFile(miniAppsDir, cleanSlug, "index.html")
                ?: throw SecurityException("Unsafe mini-app index path")
            val metaFile = resolveSafeMiniAppFile(miniAppsDir, cleanSlug, "meta.json")
                ?: throw SecurityException("Unsafe mini-app meta path")

            val now = System.currentTimeMillis()
            val metaJson = JSONObject()
                .put("slug", cleanSlug)
                .put("title", cleanTitle)
                .put("updatedAtMs", now)
                .toString(2)

            atomicWriteBytes(indexFile, htmlBytes)
            atomicWriteBytes(metaFile, metaJson.toByteArray(Charsets.UTF_8))
            _miniApps.value = loadMiniAppsLocked()
        }
    }

    fun deleteMiniApp(slug: String): Boolean {
        val cleanSlug = slug.trim()
        if (!SLUG_REGEX.matches(cleanSlug)) return false
        synchronized(lock) {
            checkNotSafeModeLocked()
            val appDir = File(miniAppsDir, cleanSlug)
            val existed = appDir.exists()
            if (existed) {
                appDir.deleteRecursively()
                _miniApps.value = loadMiniAppsLocked()
            }
            return existed
        }
    }

    fun resolveMiniAppFile(slug: String, relativePath: String): File? =
        resolveSafeMiniAppFile(miniAppsDir, slug, relativePath)

    fun requestOpenMiniApp(slug: String) {
        val cleanSlug = slug.trim()
        if (SLUG_REGEX.matches(cleanSlug)) {
            openMiniAppChannel.trySend(cleanSlug)
        }
    }

    fun resetAll() {
        synchronized(lock) {
            runCatching { toolsFile.delete() }
            runCatching { promptsFile.delete() }
            runCatching { miniAppsDir.deleteRecursively() }
            _customTools.value = emptyList()
            _quickPrompts.value = emptyList()
            _miniApps.value = emptyList()
        }
    }

    fun summaryText(): String =
        "自定义工具: ${_customTools.value.size} • 快捷指令: ${_quickPrompts.value.size} • Mini-App 面板: ${_miniApps.value.size}"

    private fun checkNotSafeModeLocked() {
        if (inSafeMode) {
            throw IllegalStateException("安全模式下禁止修改插件，请先退出安全模式")
        }
    }

    private fun loadCustomToolsLocked(): List<CustomToolSpec> {
        if (!toolsFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(toolsFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val argsArr = obj.optJSONArray("args")
                    val argsList = buildList {
                        if (argsArr != null) {
                            for (j in 0 until argsArr.length()) {
                                val a = argsArr.optJSONObject(j) ?: continue
                                add(
                                    CustomToolArg(
                                        name = a.optCleanString("name"),
                                        description = a.optCleanString("description"),
                                        required = a.optBoolean("required", true)
                                    )
                                )
                            }
                        }
                    }
                    val spec = CustomToolSpec(
                        name = obj.optCleanString("name"),
                        description = obj.optCleanString("description"),
                        runner = obj.optCleanString("runner", "local"),
                        commandTemplate = obj.optCleanString("commandTemplate"),
                        args = argsList,
                        timeoutSeconds = obj.optInt("timeoutSeconds", 30)
                    )
                    runCatching { validateAndNormalizeTool(spec) }.getOrNull()?.let { add(it) }
                }
            }.take(MAX_CUSTOM_TOOLS)
        }.getOrDefault(emptyList())
    }

    private fun saveCustomToolsLocked(tools: List<CustomToolSpec>) {
        pluginsRoot.mkdirs()
        val arr = JSONArray()
        for (tool in tools) {
            val argsArr = JSONArray()
            for (arg in tool.args) {
                argsArr.put(
                    JSONObject()
                        .put("name", arg.name)
                        .put("description", arg.description)
                        .put("required", arg.required)
                )
            }
            arr.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("runner", tool.runner)
                    .put("commandTemplate", tool.commandTemplate)
                    .put("args", argsArr)
                    .put("timeoutSeconds", tool.timeoutSeconds)
            )
        }
        atomicWriteBytes(toolsFile, arr.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun loadQuickPromptsLocked(): List<QuickPromptSpec> {
        if (!promptsFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(promptsFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val label = obj.optCleanString("label").trim()
                    val prompt = obj.optCleanString("prompt").trim()
                    if (label.isNotEmpty() && prompt.isNotEmpty()) {
                        add(QuickPromptSpec(label = label, prompt = prompt))
                    }
                }
            }.take(MAX_QUICK_PROMPTS)
        }.getOrDefault(emptyList())
    }

    private fun saveQuickPromptsLocked(prompts: List<QuickPromptSpec>) {
        pluginsRoot.mkdirs()
        val arr = JSONArray()
        for (item in prompts) {
            arr.put(
                JSONObject()
                    .put("label", item.label)
                    .put("prompt", item.prompt)
            )
        }
        atomicWriteBytes(promptsFile, arr.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun loadMiniAppsLocked(): List<MiniAppSpec> {
        if (!miniAppsDir.exists() || !miniAppsDir.isDirectory) return emptyList()
        val dirs = miniAppsDir.listFiles()?.filter { it.isDirectory && SLUG_REGEX.matches(it.name) }
            ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val indexFile = resolveSafeMiniAppFile(miniAppsDir, dir.name, "index.html") ?: return@mapNotNull null
            if (!indexFile.exists() || !indexFile.isFile) return@mapNotNull null
            val metaFile = resolveSafeMiniAppFile(miniAppsDir, dir.name, "meta.json")
            val meta = metaFile?.let { f -> runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() }
            val title = meta?.optCleanString("title")?.takeIf { it.isNotBlank() } ?: dir.name
            val updatedAt = meta?.optLong("updatedAtMs", indexFile.lastModified()) ?: indexFile.lastModified()
            MiniAppSpec(slug = dir.name, title = title, updatedAtMs = updatedAt)
        }.sortedByDescending { it.updatedAtMs }.take(MAX_MINIAPPS)
    }

    private fun atomicWriteBytes(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp.${UUID.randomUUID()}")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
            }
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    private fun JSONObject.optCleanString(key: String, fallback: String = ""): String =
        if (!has(key) || isNull(key)) fallback else optString(key, fallback)

    companion object {
        const val MAX_CUSTOM_TOOLS = 32
        const val MAX_QUICK_PROMPTS = 12
        const val MAX_MINIAPPS = 16
        const val MAX_MINIAPP_HTML_BYTES = 512 * 1024
        private const val MAX_TOOL_DESC_CHARS = 500
        private const val MAX_TEMPLATE_CHARS = 4096
        private const val MAX_PROMPT_LABEL_CHARS = 48
        private const val MAX_PROMPT_BODY_CHARS = 2000
        private const val MAX_MINIAPP_TITLE_CHARS = 80

        val TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_]{1,40}$")
        val SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
        val ARG_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]{0,31}$")
        val VALID_RUNNERS = setOf("local", "shizuku")

        private val ANY_MUSTACHE_REGEX = Regex("\\{\\{([^}]*)\\}\\}")
        private val PLACEHOLDER_REGEX = Regex("\\{\\{\\s*([a-zA-Z][a-zA-Z0-9_]{0,31})\\s*\\}\\}")

        fun validateAndNormalizeTool(spec: CustomToolSpec): CustomToolSpec {
            val name = spec.name.trim()
            val description = spec.description.trim()
            val runner = spec.runner.trim().lowercase(Locale.US)
            val template = spec.commandTemplate.trim()
            val timeout = spec.timeoutSeconds.coerceIn(1, 180)

            require(TOOL_NAME_REGEX.matches(name)) {
                "Invalid tool name '$name' (must match ${TOOL_NAME_REGEX.pattern})"
            }
            require(description.isNotEmpty() && description.length <= MAX_TOOL_DESC_CHARS) {
                "Tool description must be 1..$MAX_TOOL_DESC_CHARS characters"
            }
            require(runner in VALID_RUNNERS) {
                "Tool runner must be one of: ${VALID_RUNNERS.joinToString()}"
            }
            require(template.isNotEmpty() && template.length <= MAX_TEMPLATE_CHARS) {
                "commandTemplate must be 1..$MAX_TEMPLATE_CHARS characters"
            }
            require(!template.contains('\u0000')) {
                "commandTemplate must not contain NUL bytes"
            }

            val seenArgs = mutableSetOf<String>()
            val normalizedArgs = spec.args.map { arg ->
                val argName = arg.name.trim()
                require(ARG_NAME_REGEX.matches(argName)) {
                    "Invalid arg name '$argName' (must match ${ARG_NAME_REGEX.pattern})"
                }
                require(seenArgs.add(argName)) { "Duplicate argument name: $argName" }
                CustomToolArg(
                    name = argName,
                    description = arg.description.trim().ifEmpty { argName },
                    required = arg.required
                )
            }

            validateTemplatePlaceholders(template, seenArgs)

            return CustomToolSpec(
                name = name,
                description = description,
                runner = runner,
                commandTemplate = template,
                args = normalizedArgs,
                timeoutSeconds = timeout
            )
        }

        fun validateAndNormalizeQuickPrompts(prompts: List<QuickPromptSpec>): List<QuickPromptSpec> {
            require(prompts.size <= MAX_QUICK_PROMPTS) {
                "Maximum of $MAX_QUICK_PROMPTS quick prompts allowed"
            }
            return prompts.map { item ->
                val label = item.label.trim()
                val prompt = item.prompt.trim()
                require(label.isNotEmpty() && label.length <= MAX_PROMPT_LABEL_CHARS) {
                    "Quick prompt label must be 1..$MAX_PROMPT_LABEL_CHARS characters"
                }
                require(prompt.isNotEmpty() && prompt.length <= MAX_PROMPT_BODY_CHARS) {
                    "Quick prompt body must be 1..$MAX_PROMPT_BODY_CHARS characters"
                }
                QuickPromptSpec(label = label, prompt = prompt)
            }
        }

        fun validateMiniAppInput(slug: String, title: String, htmlContent: String): ByteArray {
            val cleanSlug = slug.trim()
            val cleanTitle = title.trim()
            require(SLUG_REGEX.matches(cleanSlug)) {
                "Invalid mini-app slug '$cleanSlug' (must match ${SLUG_REGEX.pattern})"
            }
            require(cleanTitle.isNotEmpty() && cleanTitle.length <= MAX_MINIAPP_TITLE_CHARS) {
                "Mini-app title must be 1..$MAX_MINIAPP_TITLE_CHARS characters"
            }
            require(htmlContent.isNotBlank()) {
                "Mini-app HTML content must not be blank"
            }
            val htmlBytes = htmlContent.toByteArray(Charsets.UTF_8)
            require(htmlBytes.size <= MAX_MINIAPP_HTML_BYTES) {
                "Mini-app HTML exceeds ${MAX_MINIAPP_HTML_BYTES / 1024} KB limit"
            }
            return htmlBytes
        }

        private fun ensureNoQuotedPlaceholders(template: String) {
            var inSingle = false
            var inDouble = false
            var i = 0
            while (i < template.length) {
                val c = template[i]
                if (c == '\\' && !inSingle && i + 1 < template.length) {
                    i += 2
                    continue
                }
                if (c == '\'' && !inDouble) {
                    inSingle = !inSingle
                    i++
                    continue
                }
                if (c == '"' && !inSingle) {
                    inDouble = !inDouble
                    i++
                    continue
                }
                if (c == '{' && i + 1 < template.length && template[i + 1] == '{') {
                    if (inSingle || inDouble) {
                        throw IllegalArgumentException(
                            "Do not wrap {{arg}} placeholders inside quotes; arguments are automatically shell-quoted."
                        )
                    }
                    i += 2
                    continue
                }
                i++
            }
        }

        private fun validateTemplatePlaceholders(template: String, declaredArgNames: Set<String>) {
            ensureNoQuotedPlaceholders(template)
            for (match in ANY_MUSTACHE_REGEX.findAll(template)) {
                val inner = match.groupValues[1].trim()
                require(ARG_NAME_REGEX.matches(inner)) {
                    "Malformed template placeholder: ${match.value}"
                }
                require(inner in declaredArgNames) {
                    "Undeclared template placeholder: $inner"
                }
            }
        }

        fun renderCommandTemplate(
            template: String,
            argSpecs: List<CustomToolArg>,
            args: JSONObject,
            shellQuote: (String) -> String
        ): String {
            require(template.isNotBlank()) { "commandTemplate must not be blank" }
            require(!template.contains('\u0000')) { "commandTemplate contains NUL byte" }

            val specByName = linkedMapOf<String, CustomToolArg>()
            for (spec in argSpecs) {
                require(ARG_NAME_REGEX.matches(spec.name)) {
                    "Invalid argument name: ${spec.name}"
                }
                specByName[spec.name] = spec
            }

            validateTemplatePlaceholders(template, specByName.keys)

            for (spec in argSpecs) {
                val present = args.has(spec.name) && !args.isNull(spec.name)
                if (spec.required && !present) {
                    throw IllegalArgumentException("Missing required argument: ${spec.name}")
                }
                if (present) {
                    val value = args.opt(spec.name)?.toString().orEmpty()
                    if (value.contains('\u0000')) {
                        throw IllegalArgumentException("Argument '${spec.name}' contains NUL byte")
                    }
                    if (spec.required && value.isEmpty()) {
                        throw IllegalArgumentException("Required argument '${spec.name}' must not be empty")
                    }
                }
            }

            return PLACEHOLDER_REGEX.replace(template) { match ->
                val argName = match.groupValues[1]
                val rawValue = if (!args.has(argName) || args.isNull(argName)) {
                    ""
                } else {
                    args.opt(argName)?.toString().orEmpty()
                }
                if (rawValue.contains('\u0000')) {
                    throw IllegalArgumentException("Argument '$argName' contains NUL byte")
                }
                shellQuote(rawValue)
            }
        }

        fun resolveSafeMiniAppFile(miniAppsRoot: File, slug: String, relativePath: String): File? {
            if (!SLUG_REGEX.matches(slug)) return null
            val cleanRel = relativePath.trim()
            if (cleanRel.isEmpty()) return null
            if (cleanRel.startsWith("/") || cleanRel.startsWith("\\")) return null
            if (cleanRel.contains('\u0000') || cleanRel.contains('\\')) return null
            val segments = cleanRel.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null

            return runCatching {
                val rootCanon = miniAppsRoot.canonicalFile
                val expectedDir = File(rootCanon, slug).canonicalFile
                val rootPrefix = rootCanon.canonicalPath + File.separator
                if (expectedDir.parentFile != rootCanon || !expectedDir.canonicalPath.startsWith(rootPrefix)) {
                    return@runCatching null
                }
                val target = File(expectedDir, cleanRel).canonicalFile
                val appPrefix = expectedDir.canonicalPath + File.separator
                if (target.canonicalPath.startsWith(appPrefix)) target else null
            }.getOrNull()
        }
    }
}
