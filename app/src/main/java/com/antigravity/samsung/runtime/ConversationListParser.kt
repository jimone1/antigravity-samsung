package com.antigravity.samsung.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime

data class CliConversation(
    val id: String,
    val title: String,
    val project: String,
    val updatedAtMs: Long,
    val isRemote: Boolean
)

/**
 * Pure JVM-testable parser for `libagy.so` conversation list outputs
 * (supporting both JSON and plain-text/table CLI formats).
 */
object ConversationListParser {
    val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{3,99}$")

    private val UUID_REGEX =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val ISO_TIMESTAMP_REGEX =
        Regex("""\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?""")
    private val BOX_AND_PIPE_REGEX = Regex("[│─┌┐└┘├┤┬┴┼║═|]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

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

            val title = obj.firstNonBlank("title", "name", "summary", "label", "first_message")
                .ifBlank { id.take(12) }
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
        for (rawLine in raw.lineSequence()) {
            val match = UUID_REGEX.find(rawLine) ?: continue
            val id = match.value
            if (!isSafeId(id) || seen.containsKey(id)) continue

            val isRemote = rawLine.contains("remote", ignoreCase = true)
            var remainder = rawLine.removeRange(match.range)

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
                .ifBlank { id.take(12) }

            seen[id] = CliConversation(
                id = id,
                title = cleanedTitle,
                project = "",
                updatedAtMs = updatedAtMs,
                isRemote = isRemote
            )
        }
        return seen.values.toList()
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
