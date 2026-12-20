package com.antigravity.samsung.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class CliConversation(
    val id: String,
    val title: String,
    val project: String,
    val updatedAtMs: Long,
    val isRemote: Boolean
)

/**
 * Pure JVM-testable parser for real `libagy.so conversations list --limit 0` output
 * (and JSON / generic UUID formats).
 */
object ConversationListParser {
    val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{3,99}$")

    private val UUID_REGEX =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val TABLE_ROW_REGEX = Regex(
        """^\s*([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\s+[0-9.]+\s*(?:B|KB|MB|GB|TB|KiB|MiB|GiB)\s+(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}(?::\d{2})?)\s+(?:active|idle|running|stopped)\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val PRIMARY_HEADER_REGEX = Regex("""^\s*ID\s+SIZE\s+MODIFIED\s+STATUS\s+TITLE\s*$""", RegexOption.IGNORE_CASE)
    private val BACKUP_HEADER_REGEX = Regex("""^\s*ID\s+SIZE\s+MODIFIED\s+TITLE\s*$""", RegexOption.IGNORE_CASE)
    private val ISO_TIMESTAMP_REGEX =
        Regex("""\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?""")
    private val BOX_AND_PIPE_REGEX = Regex("[│─┌┐└┘├┤┬┴┼║═|]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    private val LOCAL_DT_MINUTES: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val LOCAL_DT_SECONDS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun parse(rawOutput: String): List<CliConversation> {
        val trimmed = rawOutput.trim()
        if (trimmed.isEmpty()) return emptyList()

        parseJsonIfPossible(trimmed)?.let { return it }
        return parsePlainText(trimmed)
    }

    private fun parseJsonIfPossible(trimmed: String): List<CliConversation>? {
        val array: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
            trimmed.startsWith("{") -> {
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                root.optJSONArray("conversations")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("data")
                    ?: return null
            }
            else -> return null
        }

        val seen = LinkedHashMap<String, CliConversation>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.firstNonBlank("id", "conversation_id", "conversationId", "uuid")
            if (!isSafeId(id) || seen.containsKey(id)) continue

            val rawTitle = obj.firstNonBlank("title", "name", "summary", "label", "first_message")
            val title = normalizeTitle(rawTitle, id)
            val project = obj.firstNonBlank("project", "project_name", "projectName", "project_id", "projectId")
            val updatedAtMs = obj.parseTimestamp("updated_at", "updatedAt", "last_updated", "timestamp", "created_at", "createdAt")
            val isRemote = obj.parseRemoteFlag()

            seen[id] = CliConversation(
                id = id,
                title = title,
                project = project,
                updatedAtMs = updatedAtMs,
                isRemote = isRemote
            )
        }
        return seen.values.toList()
    }

    private fun parsePlainText(raw: String): List<CliConversation> {
        val seen = LinkedHashMap<String, CliConversation>()
        var sawPrimaryHeader = false

        for (rawLine in raw.lineSequence()) {
            val trimmedLine = rawLine.trim()
            if (trimmedLine.isEmpty()) continue

            if (PRIMARY_HEADER_REGEX.matches(trimmedLine)) {
                sawPrimaryHeader = true
                continue
            }

            // Stop before any secondary pre-compact backup section/table.
            if (isBackupSectionBoundary(trimmedLine, sawPrimaryHeader)) {
                break
            }

            val rowMatch = TABLE_ROW_REGEX.matchEntire(rawLine)
            if (rowMatch != null) {
                val id = rowMatch.groupValues[1]
                if (!isSafeId(id) || seen.containsKey(id)) continue
                val modifiedRaw = rowMatch.groupValues[2].trim()
                val titleRaw = rowMatch.groupValues[3].trim()
                seen[id] = CliConversation(
                    id = id,
                    title = normalizeTitle(titleRaw, id),
                    project = "",
                    updatedAtMs = parseLocalDateTime(modifiedRaw),
                    isRemote = false
                )
                continue
            }

            val uuidMatch = UUID_REGEX.find(rawLine) ?: continue
            val id = uuidMatch.value
            if (!isSafeId(id) || seen.containsKey(id)) continue

            var remainder = rawLine.removeRange(uuidMatch.range)
            var updatedAtMs = 0L
            val tsMatch = ISO_TIMESTAMP_REGEX.find(remainder)
            if (tsMatch != null) {
                val parsed = parseIsoOrEpoch(tsMatch.value)
                if (parsed > 0L) {
                    updatedAtMs = parsed
                    remainder = remainder.removeRange(tsMatch.range)
                }
            }

            val cleanedTitle = remainder
                .replace(BOX_AND_PIPE_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .trim('-', ':', '*', '•')
                .trim()

            seen[id] = CliConversation(
                id = id,
                title = normalizeTitle(cleanedTitle, id),
                project = "",
                updatedAtMs = updatedAtMs,
                isRemote = false
            )
        }
        return seen.values.toList()
    }

    private fun isBackupSectionBoundary(trimmedLine: String, sawPrimaryHeader: Boolean): Boolean {
        if (UUID_REGEX.containsMatchIn(trimmedLine)) return false
        if (trimmedLine.contains("pre-compact", ignoreCase = true)) return true
        if (BACKUP_HEADER_REGEX.matches(trimmedLine)) return true
        if (sawPrimaryHeader && trimmedLine.contains("backup", ignoreCase = true) && trimmedLine.contains(":")) {
            return true
        }
        return false
    }

    private fun normalizeTitle(rawTitle: String, id: String): String {
        val clean = rawTitle.trim()
        return if (clean.isEmpty() || clean.equals("(untitled)", ignoreCase = true)) {
            "会话 ${id.take(8)}"
        } else {
            clean
        }
    }

    private fun parseLocalDateTime(raw: String): Long {
        val normalized = raw.trim().replace(MULTI_SPACE_REGEX, " ")
        val localDt = runCatching { LocalDateTime.parse(normalized, LOCAL_DT_SECONDS) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(normalized, LOCAL_DT_MINUTES) }.getOrNull()
            ?: return 0L
        return localDt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private fun isSafeId(id: String): Boolean =
        !id.startsWith("-") && SAFE_ID_REGEX.matches(id) && !id.contains("..") && id != "."

    private fun JSONObject.optCleanString(key: String): String =
        if (!has(key) || isNull(key)) "" else optString(key, "").trim()

    private fun JSONObject.firstNonBlank(vararg keys: String): String {
        for (key in keys) {
            val v = optCleanString(key)
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun JSONObject.parseTimestamp(vararg keys: String): Long {
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val value = opt(key) ?: continue
            when (value) {
                is Number -> {
                    val ms = normalizeEpoch(value.toLong())
                    if (ms > 0L) return ms
                }
                is String -> {
                    val ms = parseIsoOrEpoch(value.trim())
                    if (ms > 0L) return ms
                }
            }
        }
        return 0L
    }

    private fun JSONObject.parseRemoteFlag(): Boolean {
        val boolKeys = arrayOf("remote", "is_remote", "isRemote", "remote_agent", "remoteAgent")
        for (key in boolKeys) {
            if (!has(key) || isNull(key)) continue
            val v = opt(key)
            if (v is Boolean) return v
            if (v is String) {
                if (v.equals("true", ignoreCase = true)) return true
                if (v.equals("false", ignoreCase = true)) return false
            }
        }
        val modeHint = firstNonBlank("mode", "type", "location", "target")
        return modeHint.contains("remote", ignoreCase = true)
    }

    private fun parseIsoOrEpoch(raw: String): Long {
        if (raw.isEmpty()) return 0L
        raw.toLongOrNull()?.let { num ->
            val ms = normalizeEpoch(num)
            if (ms > 0L) return ms
        }
        val localMs = parseLocalDateTime(raw)
        if (localMs > 0L) return localMs

        val isoCandidate = if (' ' in raw && 'T' !in raw) raw.replace(' ', 'T') else raw
        val normalized = if (isoCandidate.endsWith("Z", ignoreCase = true) ||
            Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(isoCandidate)
        ) {
            isoCandidate
        } else {
            "${isoCandidate}Z"
        }
        return runCatching { Instant.parse(normalized).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }.getOrNull()
            ?: 0L
    }

    private fun normalizeEpoch(raw: Long): Long = when {
        raw in 1_000_000_000L..9_999_999_999L -> raw * 1000L
        raw >= 10_000_000_000L -> raw
        else -> 0L
    }
}
