package com.antigravity.samsung.runtime

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

data class SessionRecord(
    val id: String,
    val title: String,
    val project: String,
    val model: String = "",
    val effort: String = "",
    val updatedAtMs: Long,
    val messageCount: Int
)

/**
 * Private on-device store for Projects, Conversation history index (with per-conversation model & effort),
 * deleted tombstones, and local chat transcripts.
 * Stored strictly under `context.filesDir/sessions` (never on shared storage).
 */
class SessionStore(context: Context) {
    private val lock = Any()
    private val sessionsRoot: File = File(context.applicationContext.filesDir, "sessions")
    private val indexFile: File = File(sessionsRoot, "index.json")
    private val transcriptsDir: File = File(sessionsRoot, "transcripts")

    private var savedProjects: LinkedHashSet<String> = linkedSetOf()
    private var deletedIds: LinkedHashSet<String> = linkedSetOf()

    private val _sessions = MutableStateFlow<List<SessionRecord>>(emptyList())
    val sessions: StateFlow<List<SessionRecord>> = _sessions.asStateFlow()

    private val _projects = MutableStateFlow<List<String>>(emptyList())
    val projects: StateFlow<List<String>> = _projects.asStateFlow()

    fun reload() {
        synchronized(lock) {
            val loaded = loadIndexLocked()
            savedProjects = loaded.projects
            deletedIds = loaded.deletedIds
            publishLocked(loaded.sessions.filterNot { it.id in deletedIds })
        }
    }

    fun clearDeleted(id: String) {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return
        synchronized(lock) {
            if (deletedIds.remove(cleanId)) {
                saveIndexLocked(_sessions.value)
            }
        }
    }

    fun recordSession(
        id: String,
        titleHint: String,
        project: String,
        model: String = "",
        effort: String = "",
        messageCount: Int
    ) {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return

        val cleanHint = titleHint.trim().replace(MULTI_SPACE_REGEX, " ").take(MAX_TITLE_CHARS)
        val cleanProject = project.trim().takeIf { isValidProjectName(it) }.orEmpty()
        val cleanModel = sanitizeModel(model)
        val cleanEffort = sanitizeEffort(effort)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            if (cleanId in deletedIds) return

            val map = _sessions.value.associateBy { it.id }.toMutableMap()
            val existing = map[cleanId]
            val finalTitle = when {
                existing != null && !isGenericTitle(existing.title, cleanId) -> existing.title
                cleanHint.isNotEmpty() -> cleanHint
                existing != null && existing.title.isNotBlank() -> existing.title
                else -> cleanId.take(12)
            }
            val finalProject = when {
                cleanProject.isNotEmpty() -> cleanProject
                existing != null -> existing.project
                else -> ""
            }
            if (finalProject.isNotEmpty()) {
                savedProjects.add(finalProject)
            }

            map[cleanId] = SessionRecord(
                id = cleanId,
                title = finalTitle,
                project = finalProject,
                model = cleanModel,
                effort = cleanEffort,
                updatedAtMs = now,
                messageCount = messageCount.coerceAtLeast(0)
            )
            val sorted = map.values.sortedByDescending { it.updatedAtMs }.take(MAX_SESSIONS)
            saveIndexLocked(sorted)
            publishLocked(sorted)
        }
    }

    fun updateSessionConfig(id: String, model: String, effort: String) {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return
        val cleanModel = sanitizeModel(model)
        val cleanEffort = sanitizeEffort(effort)

        synchronized(lock) {
            if (cleanId in deletedIds) return
            val current = _sessions.value.toMutableList()
            val idx = current.indexOfFirst { it.id == cleanId }
            if (idx < 0) return
            val existing = current[idx]
            val updated = existing.copy(model = cleanModel, effort = cleanEffort)
            if (updated == existing) return
            current[idx] = updated
            saveIndexLocked(current)
            publishLocked(current)
        }
    }

    fun saveTranscript(id: String, items: List<ChatItem>) {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return

        val recent = items.takeLast(MAX_TRANSCRIPT_ITEMS)
        val arr = JSONArray()
        for (item in recent) {
            when (item) {
                is ChatItem.UserMessage -> arr.put(
                    JSONObject()
                        .put("type", "user")
                        .put("id", item.id)
                        .put("text", item.text)
                )
                is ChatItem.AssistantMessage -> arr.put(
                    JSONObject()
                        .put("type", "assistant")
                        .put("id", item.id)
                        .put("text", item.text)
                        .put("metaFooter", item.metaFooter ?: JSONObject.NULL)
                        .put("isError", item.isError)
                )
                is ChatItem.ToolCard -> arr.put(
                    JSONObject()
                        .put("type", "tool")
                        .put("id", item.id)
                        .put("stepIndex", item.stepIndex)
                        .put("toolName", item.toolName)
                        .put("state", item.state)
                        .put("parametersJson", item.parametersJson.take(MAX_TOOL_OUTPUT_CHARS))
                        .put("output", item.output.take(MAX_TOOL_OUTPUT_CHARS))
                        .put("errorMessage", item.errorMessage?.take(MAX_TOOL_OUTPUT_CHARS) ?: JSONObject.NULL)
                        .put("durationSeconds", item.durationSeconds ?: JSONObject.NULL)
                )
                is ChatItem.SystemNotice -> arr.put(
                    JSONObject()
                        .put("type", "notice")
                        .put("id", item.id)
                        .put("text", item.text)
                )
            }
        }

        synchronized(lock) {
            if (cleanId in deletedIds) return
            transcriptsDir.mkdirs()
            val target = resolveTranscriptFileLocked(cleanId) ?: return
            atomicWriteBytes(target, arr.toString().toByteArray(Charsets.UTF_8))
        }
    }

    fun loadTranscript(id: String): List<ChatItem> {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return emptyList()

        val raw = synchronized(lock) {
            if (cleanId in deletedIds) return emptyList()
            val target = resolveTranscriptFileLocked(cleanId) ?: return emptyList()
            if (!target.exists() || !target.isFile) return emptyList()
            runCatching { target.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        }

        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val type = obj.optCleanString("type")
                    val itemId = obj.optCleanString("id").ifEmpty { UUID.randomUUID().toString() }
                    when (type) {
                        "user" -> add(
                            ChatItem.UserMessage(
                                id = itemId,
                                text = obj.optCleanString("text")
                            )
                        )
                        "assistant" -> add(
                            ChatItem.AssistantMessage(
                                id = itemId,
                                text = obj.optCleanString("text"),
                                isStreaming = false,
                                metaFooter = obj.optCleanStringOrNull("metaFooter"),
                                isError = obj.optBoolean("isError", false)
                            )
                        )
                        "tool" -> add(
                            ChatItem.ToolCard(
                                id = itemId,
                                stepIndex = obj.optInt("stepIndex", 0),
                                toolName = obj.optCleanString("toolName"),
                                state = obj.optCleanString("state", "COMPLETED"),
                                parametersJson = obj.optCleanString("parametersJson"),
                                output = obj.optCleanString("output"),
                                errorMessage = obj.optCleanStringOrNull("errorMessage"),
                                durationSeconds = obj.optDoubleOrNull("durationSeconds")
                            )
                        )
                        "notice" -> add(
                            ChatItem.SystemNotice(
                                id = itemId,
                                text = obj.optCleanString("text")
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun mergeCliConversations(cliItems: List<CliConversation>) {
        if (cliItems.isEmpty()) return
        synchronized(lock) {
            val map = _sessions.value.associateBy { it.id }.toMutableMap()
            var changed = false

            for (cli in cliItems) {
                val cleanId = cli.id.trim()
                if (!isValidSessionId(cleanId) || cleanId in deletedIds) continue

                val cliTitle = cli.title.trim().replace(MULTI_SPACE_REGEX, " ").take(MAX_TITLE_CHARS)
                val cliProject = cli.project.trim().takeIf { isValidProjectName(it) }.orEmpty()
                if (cliProject.isNotEmpty()) {
                    if (savedProjects.add(cliProject)) changed = true
                }

                val existing = map[cleanId]
                if (existing == null) {
                    map[cleanId] = SessionRecord(
                        id = cleanId,
                        title = cliTitle.ifEmpty { cleanId.take(12) },
                        project = cliProject,
                        model = "",
                        effort = "",
                        updatedAtMs = cli.updatedAtMs,
                        messageCount = 0
                    )
                    changed = true
                } else {
                    val mergedTitle = if (isGenericTitle(existing.title, cleanId) && cliTitle.isNotEmpty()) {
                        cliTitle
                    } else {
                        existing.title
                    }
                    val mergedProject = existing.project.ifEmpty { cliProject }
                    val mergedUpdated = maxOf(existing.updatedAtMs, cli.updatedAtMs)
                    val updated = existing.copy(
                        title = mergedTitle,
                        project = mergedProject,
                        updatedAtMs = mergedUpdated
                    )
                    if (updated != existing) {
                        map[cleanId] = updated
                        changed = true
                    }
                }
            }

            if (changed) {
                val sorted = map.values.sortedByDescending { it.updatedAtMs }.take(MAX_SESSIONS)
                saveIndexLocked(sorted)
                publishLocked(sorted)
            }
        }
    }

    fun addProject(name: String): Boolean {
        val clean = name.trim()
        if (!isValidProjectName(clean)) return false
        synchronized(lock) {
            savedProjects.add(clean)
            saveIndexLocked(_sessions.value)
            publishLocked(_sessions.value)
            return true
        }
    }

    fun deleteSession(id: String): Boolean {
        val cleanId = id.trim()
        if (!isValidSessionId(cleanId)) return false
        synchronized(lock) {
            val addedTombstone = deletedIds.add(cleanId)
            trimDeletedIdsLocked()

            val current = _sessions.value.toMutableList()
            val removed = current.removeAll { it.id == cleanId }
            resolveTranscriptFileLocked(cleanId)?.let { file ->
                if (file.exists()) runCatching { file.delete() }
            }
            if (removed || addedTombstone) {
                saveIndexLocked(current)
                publishLocked(current)
            }
            return removed
        }
    }

    private fun trimDeletedIdsLocked() {
        while (deletedIds.size > MAX_DELETED_IDS) {
            val iter = deletedIds.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            } else {
                break
            }
        }
    }

    private fun publishLocked(sortedSessions: List<SessionRecord>) {
        _sessions.value = sortedSessions
        val mergedProjects = linkedSetOf<String>()
        mergedProjects.addAll(savedProjects)
        for (s in sortedSessions) {
            if (s.project.isNotBlank() && isValidProjectName(s.project)) {
                mergedProjects.add(s.project)
            }
        }
        _projects.value = mergedProjects.sorted()
    }

    private data class LoadedIndex(
        val projects: LinkedHashSet<String>,
        val deletedIds: LinkedHashSet<String>,
        val sessions: List<SessionRecord>
    )

    private fun loadIndexLocked(): LoadedIndex {
        if (!indexFile.exists() || !indexFile.isFile) {
            return LoadedIndex(linkedSetOf(), linkedSetOf(), emptyList())
        }
        return runCatching {
            val root = JSONObject(indexFile.readText(Charsets.UTF_8))

            val projectsSet = linkedSetOf<String>()
            val projectsArr = root.optJSONArray("projects")
            if (projectsArr != null) {
                for (i in 0 until projectsArr.length()) {
                    if (projectsArr.isNull(i)) continue
                    val p = projectsArr.optString(i, "").trim()
                    if (isValidProjectName(p)) projectsSet.add(p)
                }
            }

            val deletedSet = linkedSetOf<String>()
            val deletedArr = root.optJSONArray("deletedIds")
            if (deletedArr != null) {
                for (i in 0 until deletedArr.length()) {
                    if (deletedArr.isNull(i)) continue
                    val id = deletedArr.optString(i, "").trim()
                    if (isValidSessionId(id)) deletedSet.add(id)
                }
            }
            while (deletedSet.size > MAX_DELETED_IDS) {
                val it = deletedSet.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }

            val sessionsArr = root.optJSONArray("sessions")
            val sessionsList = buildList {
                if (sessionsArr != null) {
                    for (i in 0 until sessionsArr.length()) {
                        val obj = sessionsArr.optJSONObject(i) ?: continue
                        val id = obj.optCleanString("id")
                        if (!isValidSessionId(id) || id in deletedSet) continue
                        val title = obj.optCleanString("title").ifEmpty { id.take(12) }
                        val project = obj.optCleanString("project").takeIf { isValidProjectName(it) }.orEmpty()
                        val model = sanitizeModel(obj.optCleanString("model"))
                        val effort = sanitizeEffort(obj.optCleanString("effort"))
                        add(
                            SessionRecord(
                                id = id,
                                title = title,
                                project = project,
                                model = model,
                                effort = effort,
                                updatedAtMs = obj.optLong("updatedAtMs", 0L),
                                messageCount = obj.optInt("messageCount", 0).coerceAtLeast(0)
                            )
                        )
                    }
                }
            }.sortedByDescending { it.updatedAtMs }.take(MAX_SESSIONS)

            LoadedIndex(projectsSet, deletedSet, sessionsList)
        }.getOrDefault(LoadedIndex(linkedSetOf(), linkedSetOf(), emptyList()))
    }

    private fun saveIndexLocked(sessions: List<SessionRecord>) {
        sessionsRoot.mkdirs()
        val projectsArr = JSONArray()
        for (p in savedProjects.sorted()) {
            projectsArr.put(p)
        }
        val deletedArr = JSONArray()
        for (id in deletedIds) {
            deletedArr.put(id)
        }
        val sessionsArr = JSONArray()
        for (s in sessions) {
            sessionsArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("project", s.project)
                    .put("model", s.model)
                    .put("effort", s.effort)
                    .put("updatedAtMs", s.updatedAtMs)
                    .put("messageCount", s.messageCount)
            )
        }
        val root = JSONObject()
            .put("projects", projectsArr)
            .put("deletedIds", deletedArr)
            .put("sessions", sessionsArr)
        atomicWriteBytes(indexFile, root.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun resolveTranscriptFileLocked(cleanId: String): File? {
        if (!isValidSessionId(cleanId)) return null
        return runCatching {
            val dirCanon = transcriptsDir.canonicalFile
            val target = File(dirCanon, "$cleanId.json").canonicalFile
            val prefix = dirCanon.canonicalPath + File.separator
            if (target.parentFile == dirCanon && target.canonicalPath.startsWith(prefix)) target else null
        }.getOrNull()
    }

    private fun isGenericTitle(title: String, id: String): Boolean {
        val t = title.trim()
        return t.isEmpty() ||
            t == id ||
            t == id.take(12) ||
            t.equals("New chat", ignoreCase = true) ||
            t.equals("Untitled", ignoreCase = true) ||
            t == "新对话"
    }

    private fun sanitizeModel(raw: String): String {
        val trimmed = raw.trim()
        return if (ModelListParser.isValidModelId(trimmed)) trimmed else ""
    }

    private fun sanitizeEffort(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.US)
        return if (trimmed in VALID_EFFORTS) trimmed else ""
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
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun JSONObject.optCleanString(key: String, fallback: String = ""): String =
        if (!has(key) || isNull(key)) fallback else optString(key, fallback)

    private fun JSONObject.optCleanStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeUnless { it.isNaN() || it.isInfinite() }

    companion object {
        const val MAX_SESSIONS = 200
        const val MAX_DELETED_IDS = 500
        const val MAX_TRANSCRIPT_ITEMS = 80
        const val MAX_TOOL_OUTPUT_CHARS = 8 * 1024
        private const val MAX_TITLE_CHARS = 80

        val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{3,99}$")
        val SAFE_PROJECT_REGEX = Regex("^[\\p{L}\\p{N} ._/-]{1,64}$")
        private val VALID_EFFORTS = setOf("", "low", "medium", "high", "xhigh")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun isValidSessionId(id: String): Boolean {
            val trimmed = id.trim()
            return !trimmed.startsWith("-") &&
                SAFE_ID_REGEX.matches(trimmed) &&
                !trimmed.contains("..") &&
                trimmed != "."
        }

        fun isValidProjectName(name: String): Boolean {
            val trimmed = name.trim()
            if (trimmed.startsWith("-")) return false
            if (!SAFE_PROJECT_REGEX.matches(trimmed)) return false
            if (trimmed.contains("..")) return false
            if (trimmed.startsWith("/") || trimmed.endsWith("/")) return false
            return trimmed.none { it.code < 0x20 || it.code == 0x7F }
        }
    }
}
