package com.antigravity.samsung.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ModelOption(
    val id: String,
    val label: String
)

data class EffortOption(
    val id: String,
    val label: String
)

/**
 * Pure JVM-testable parser and validator for `libagy.so models` output
 * and per-conversation Model / Reasoning Effort options.
 */
object ModelListParser {
    val DEFAULT_MODELS: List<ModelOption> = listOf(
        ModelOption("", "自动默认"),
        ModelOption("gemini-4-neon", "Gemini Neon"),
        ModelOption("gemini-4-carbon", "Gemini Carbon"),
        ModelOption("gemini-helium", "Gemini Helium"),
        ModelOption("gemini-4-hydrogen", "Gemini Hydrogen"),
        ModelOption("claude-opus-5-5-medium", "Claude Opus 5.5"),
        ModelOption("claude-sonnet-5-5-medium", "Claude Sonnet 5.5")
    )

    val EFFORT_OPTIONS: List<EffortOption> = listOf(
        EffortOption("", "默认"),
        EffortOption("low", "Low"),
        EffortOption("medium", "Medium"),
        EffortOption("high", "High"),
        EffortOption("xhigh", "Extra")
    )

    val SAFE_MODEL_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._:/ ()-]{0,79}$")

    private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val BOX_AND_PIPE_REGEX = Regex("[│─┌┐└┘├┤┬┴┼║═|]+")
    private val KNOWN_ID_TOKEN_REGEX =
        Regex("""\b((?:gemini|claude|gpt|o[1-9]|llama|deepseek|qwen)[A-Za-z0-9._:/-]{1,60})\b""", RegexOption.IGNORE_CASE)
    private val PAREN_ID_REGEX = Regex("""^(.+?)\s*\(([A-Za-z0-9][A-Za-z0-9._:/-]{1,60})\)\s*$""")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    fun isValidModelId(id: String): Boolean {
        if (id.isEmpty()) return true
        if (id.startsWith("-")) return false
        if (id.any { it.code < 0x20 || it.code == 0x7F }) return false
        return SAFE_MODEL_ID_REGEX.matches(id)
    }

    fun parseCliModels(rawStdout: String): List<ModelOption> {
        val cleaned = LogRedactor.stripBenignNoise(ANSI_ESCAPE_REGEX.replace(rawStdout, "")).trim()
        if (cleaned.isEmpty()) return DEFAULT_MODELS

        val parsed = parseJsonModels(cleaned) ?: parsePlainTextModels(cleaned)
        return mergeWithDefaults(parsed)
    }

    fun displayLabelForModel(
        modelId: String,
        options: List<ModelOption> = DEFAULT_MODELS
    ): String {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return DEFAULT_MODELS.first().label
        return options.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }?.label
            ?: DEFAULT_MODELS.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }?.label
            ?: trimmed
    }

    fun displayLabelForEffort(effort: String): String {
        val trimmed = effort.trim()
        if (trimmed.isEmpty()) return EFFORT_OPTIONS.first().label
        return EFFORT_OPTIONS.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }?.label
            ?: trimmed
    }

    private fun mergeWithDefaults(parsed: List<ModelOption>): List<ModelOption> {
        val defaultLabels = DEFAULT_MODELS.associate { it.id.lowercase(Locale.US) to it.label }
        val merged = LinkedHashMap<String, ModelOption>()
        merged[""] = DEFAULT_MODELS.first()

        for (item in parsed) {
            val id = item.id.trim()
            if (id.isEmpty() || !isValidModelId(id)) continue
            val key = id.lowercase(Locale.US)
            if (merged.containsKey(key)) continue
            val label = item.label.trim().takeIf { it.isNotEmpty() && !it.equals(id, ignoreCase = true) }
                ?: defaultLabels[key]
                ?: id
            merged[key] = ModelOption(id = id, label = label)
        }

        for (def in DEFAULT_MODELS) {
            val key = def.id.lowercase(Locale.US)
            if (!merged.containsKey(key)) {
                merged[key] = def
            }
        }
        return merged.values.toList()
    }

    private fun parseJsonModels(trimmed: String): List<ModelOption>? {
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
            trimmed.startsWith("{") -> {
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                root.optJSONArray("models")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("data")
                    ?: return null
            }
            else -> return null
        }

        val out = mutableListOf<ModelOption>()
        for (i in 0 until arr.length()) {
            if (arr.isNull(i)) continue
            val raw = arr.opt(i) ?: continue
            when (raw) {
                is String -> {
                    val id = raw.trim()
                    if (id.isNotEmpty() && isValidModelId(id)) {
                        out.add(ModelOption(id = id, label = id))
                    }
                }
                is JSONObject -> {
                    val id = raw.firstNonBlank("id", "model", "model_id", "modelId", "slug", "name")
                    if (id.isEmpty() || !isValidModelId(id)) continue
                    val label = raw.firstNonBlank("label", "display_name", "displayName", "title", "name")
                        .ifBlank { id }
                    out.add(ModelOption(id = id, label = label))
                }
            }
        }
        return out
    }

    private fun parsePlainTextModels(cleaned: String): List<ModelOption> {
        val out = mutableListOf<ModelOption>()
        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine
                .replace(BOX_AND_PIPE_REGEX, " ")
                .trim()
                .trimStart('*', '-', '•', '>', ' ')
                .trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase(Locale.US)
            if (lower.startsWith("available models") ||
                lower == "models" ||
                lower == "id name" ||
                lower.startsWith("model ") && lower.contains("description") ||
                line.all { it == '-' || it == '=' || it == '_' || it == ' ' }
            ) {
                continue
            }

            // Format: "Orchestrator (gemini-4-neon)" or "Gemini Neon (gemini-4-neon)"
            val parenMatch = PAREN_ID_REGEX.matchEntire(line)
            if (parenMatch != null) {
                val labelPart = parenMatch.groupValues[1].trim()
                val idPart = parenMatch.groupValues[2].trim()
                if (isValidModelId(idPart)) {
                    out.add(ModelOption(id = idPart, label = labelPart.ifEmpty { idPart }))
                    continue
                }
            }

            // Format: "gemini-4-neon   Gemini Neon" or "claude-opus-5-5-medium - Claude Opus 5.5"
            val tokenMatch = KNOWN_ID_TOKEN_REGEX.find(line)
            if (tokenMatch != null) {
                val idPart = tokenMatch.groupValues[1].trim()
                if (isValidModelId(idPart)) {
                    val remainder = line.removeRange(tokenMatch.range)
                        .replace(MULTI_SPACE_REGEX, " ")
                        .trim()
                        .trim('-', ':', '(', ')', '•')
                        .trim()
                    out.add(ModelOption(id = idPart, label = remainder.ifEmpty { idPart }))
                    continue
                }
            }

            // Orchestrator line without parenthesized id
            if (lower.startsWith("orchestrator")) {
                val collapsed = line.replace(MULTI_SPACE_REGEX, " ").trim()
                if (isValidModelId(collapsed)) {
                    out.add(ModelOption(id = collapsed, label = collapsed))
                }
            }
        }
        return out
    }

    private fun JSONObject.optCleanString(key: String): String =
        if (!has(key) || isNull(key)) "" else optString(key, "").trim()

    private fun JSONObject.firstNonBlank(vararg keys: String): String {
        for (key in keys) {
            val v = optCleanString(key)
            if (v.isNotEmpty()) return v
        }
        return ""
    }
}
