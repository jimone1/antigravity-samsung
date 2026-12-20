package com.antigravity.samsung.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ModelOption(
    val id: String,
    val label: String,
    val supportedEfforts: List<String> = emptyList()
)

data class EffortOption(
    val id: String,
    val label: String
)

/**
 * Pure JVM-testable parser and validator for real `libagy.so models` output
 * and per-conversation Model / Reasoning Effort options.
 */
object ModelListParser {
    val DEFAULT_MODELS: List<ModelOption> = listOf(
        ModelOption("", "自动默认", listOf("low", "high")),
        ModelOption("gemini-4-neon", "Gemini 4 Neon", listOf("low", "medium", "high", "xhigh")),
        ModelOption("gemini-4-carbon", "Gemini 4 Carbon", listOf("low", "medium", "high")),
        ModelOption("gemini-4-hydrogen", "Gemini 4 Hydrogen", listOf("low", "medium", "high", "xhigh")),
        ModelOption("gemini-4-argon", "Gemini 4 Argon", listOf("low", "medium", "high")),
        ModelOption("gemini-3.8-flash", "Gemini 3.8 Flash", listOf("low", "medium", "high")),
        ModelOption("gemini-3.1-pro", "Gemini 3.1 Pro", listOf("low", "high")),
        ModelOption("claude-opus-5-5", "Claude Opus 5.5", listOf("low", "medium", "high", "max")),
        ModelOption("claude-sonnet-5-5", "Claude Sonnet 5.5", listOf("low", "medium", "high", "max"))
    )

    val EFFORT_OPTIONS: List<EffortOption> = listOf(
        EffortOption("", "默认"),
        EffortOption("none", "无"),
        EffortOption("low", "Low"),
        EffortOption("medium", "Medium"),
        EffortOption("high", "High"),
        EffortOption("xhigh", "Extra"),
        EffortOption("max", "Max")
    )

    val VALID_EFFORTS: Set<String> = setOf("", "none", "low", "medium", "high", "xhigh", "max")
    val SAFE_MODEL_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._:/ ()-]{0,79}$")

    private val CANONICAL_EFFORT_ORDER = listOf("none", "low", "medium", "high", "xhigh", "max")
    private val EMBEDDED_EFFORT_SUFFIX_REGEX =
        Regex("-(none|low|medium|high|xhigh|max)$", RegexOption.IGNORE_CASE)
    private val TRAILING_EFFORT_PAREN_REGEX =
        Regex("""\s*\((?:none|low|medium|high|xhigh|max)\)\s*$""", RegexOption.IGNORE_CASE)

    private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val BOX_AND_PIPE_REGEX = Regex("[│─┌┐└┘├┤┬┴┼║═|]+")
    private val KNOWN_ID_TOKEN_REGEX =
        Regex("""\b((?:gemini|claude|gpt|o[1-9]|llama|deepseek|qwen)[A-Za-z0-9._:/-]{1,60})\b""", RegexOption.IGNORE_CASE)
    private val PAREN_ID_REGEX = Regex("""^(.+?)\s*\(([A-Za-z0-9][A-Za-z0-9._:/-]{1,60})\)\s*$""")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    private data class RawModelRow(
        val id: String,
        val label: String,
        val explicitEfforts: List<String> = emptyList()
    )

    fun isValidModelId(id: String): Boolean {
        if (id.isEmpty()) return true
        if (id.startsWith("-")) return false
        if (id.any { it.code < 0x20 || it.code == 0x7F }) return false
        return SAFE_MODEL_ID_REGEX.matches(id)
    }

    fun hasEmbeddedEffortSuffix(modelId: String): Boolean =
        EMBEDDED_EFFORT_SUFFIX_REGEX.containsMatchIn(modelId.trim())

    fun allowedEffortsForModel(
        modelId: String,
        options: List<ModelOption> = DEFAULT_MODELS
    ): List<EffortOption> {
        val trimmed = modelId.trim()
        if (trimmed.isNotEmpty() && hasEmbeddedEffortSuffix(trimmed)) {
            return listOf(EffortOption("", "由模型决定"))
        }
        val spec = options.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
            ?: DEFAULT_MODELS.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
        if (spec != null && spec.supportedEfforts.isNotEmpty()) {
            val allowedSet = spec.supportedEfforts.map { it.lowercase(Locale.US) }.toSet()
            return listOf(EffortOption("", "默认")) +
                EFFORT_OPTIONS.filter { it.id.isNotEmpty() && it.id in allowedSet }
        }
        return EFFORT_OPTIONS
    }

    fun coerceEffortForModel(
        modelId: String,
        effort: String,
        options: List<ModelOption> = DEFAULT_MODELS
    ): String {
        val cleanEffort = effort.trim().lowercase(Locale.US)
        if (cleanEffort.isEmpty()) return ""
        val allowed = allowedEffortsForModel(modelId, options)
        return if (allowed.any { it.id == cleanEffort }) cleanEffort else ""
    }

    fun parseCliModels(rawStdout: String): List<ModelOption> {
        val cleaned = LogRedactor.stripBenignNoise(ANSI_ESCAPE_REGEX.replace(rawStdout, "")).trim()
        if (cleaned.isEmpty()) return DEFAULT_MODELS

        val rawRows = parseJsonModels(cleaned) ?: parsePlainTextModels(cleaned)
        val grouped = normalizeAndGroupFamilies(rawRows)
        if (grouped.isEmpty()) return DEFAULT_MODELS
        return listOf(DEFAULT_MODELS.first()) + grouped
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

    private fun normalizeAndGroupFamilies(rows: List<RawModelRow>): List<ModelOption> {
        val defaultById = DEFAULT_MODELS.associateBy { it.id.lowercase(Locale.US) }

        class FamilyAccumulator(
            val id: String,
            var label: String,
            val efforts: LinkedHashSet<String> = linkedSetOf()
        )

        val families = LinkedHashMap<String, FamilyAccumulator>()
        for (row in rows) {
            val rawId = row.id.trim()
            if (rawId.isEmpty() || !isValidModelId(rawId)) continue

            val suffixMatch = EMBEDDED_EFFORT_SUFFIX_REGEX.find(rawId)
            val baseId: String
            val extractedEffort: String?
            if (suffixMatch != null && suffixMatch.range.first > 0) {
                baseId = rawId.substring(0, suffixMatch.range.first)
                extractedEffort = suffixMatch.groupValues[1].lowercase(Locale.US)
            } else {
                baseId = rawId
                extractedEffort = null
            }
            if (!isValidModelId(baseId)) continue

            val key = baseId.lowercase(Locale.US)
            val strippedLabel = row.label.replace(TRAILING_EFFORT_PAREN_REGEX, "").trim()
            val bestLabel = strippedLabel.takeIf { it.isNotEmpty() && !it.equals(rawId, ignoreCase = true) && !it.equals(baseId, ignoreCase = true) }
                ?: defaultById[key]?.label
                ?: baseId

            val acc = families.getOrPut(key) {
                FamilyAccumulator(id = baseId, label = bestLabel)
            }
            if (acc.label.equals(acc.id, ignoreCase = true) && !bestLabel.equals(acc.id, ignoreCase = true)) {
                acc.label = bestLabel
            }
            if (extractedEffort != null) {
                acc.efforts.add(extractedEffort)
            }
            for (eff in row.explicitEfforts) {
                val clean = eff.trim().lowercase(Locale.US)
                if (clean.isNotEmpty() && clean in VALID_EFFORTS) {
                    acc.efforts.add(clean)
                }
            }
        }

        return families.values.map { acc ->
            val key = acc.id.lowercase(Locale.US)
            val orderedEfforts = if (acc.efforts.isNotEmpty()) {
                CANONICAL_EFFORT_ORDER.filter { it in acc.efforts }
            } else {
                defaultById[key]?.supportedEfforts.orEmpty()
            }
            ModelOption(
                id = acc.id,
                label = acc.label,
                supportedEfforts = orderedEfforts
            )
        }
    }

    private fun parseJsonModels(trimmed: String): List<RawModelRow>? {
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

        val out = mutableListOf<RawModelRow>()
        for (i in 0 until arr.length()) {
            if (arr.isNull(i)) continue
            val raw = arr.opt(i) ?: continue
            when (raw) {
                is String -> {
                    val id = raw.trim()
                    if (id.isNotEmpty() && isValidModelId(id)) {
                        out.add(RawModelRow(id = id, label = id))
                    }
                }
                is JSONObject -> {
                    val id = raw.firstNonBlank("id", "model", "model_id", "modelId", "slug", "name")
                    if (id.isEmpty() || !isValidModelId(id)) continue
                    val label = raw.firstNonBlank("label", "display_name", "displayName", "title", "name")
                        .ifBlank { id }
                    val efforts = buildList {
                        val effArr = raw.optJSONArray("supportedEfforts")
                            ?: raw.optJSONArray("supported_efforts")
                            ?: raw.optJSONArray("efforts")
                        if (effArr != null) {
                            for (j in 0 until effArr.length()) {
                                if (!effArr.isNull(j)) {
                                    val e = effArr.optString(j, "").trim().lowercase(Locale.US)
                                    if (e.isNotEmpty() && e in VALID_EFFORTS) add(e)
                                }
                            }
                        }
                    }
                    out.add(RawModelRow(id = id, label = label, explicitEfforts = efforts))
                }
            }
        }
        return out
    }

    private fun parsePlainTextModels(cleaned: String): List<RawModelRow> {
        val out = mutableListOf<RawModelRow>()
        for (rawLine in cleaned.lineSequence()) {
            if (rawLine.isBlank()) continue

            // Priority 1: Real `agy models` tab-separated output: `<id>\t<Display Name> (<Effort>)`
            if (rawLine.contains('\t')) {
                val parts = rawLine.split('\t', limit = 2)
                val idPart = parts[0].trim().trimStart('*', '-', '•', '>', ' ').trim()
                val labelPart = parts.getOrNull(1)?.trim().orEmpty()
                if (idPart.isNotEmpty() &&
                    !idPart.equals("id", ignoreCase = true) &&
                    !idPart.equals("model", ignoreCase = true) &&
                    isValidModelId(idPart)
                ) {
                    out.add(RawModelRow(id = idPart, label = labelPart.ifEmpty { idPart }))
                }
                continue
            }

            val line = rawLine
                .replace(BOX_AND_PIPE_REGEX, " ")
                .trim()
                .trimStart('*', '-', '•', '>', ' ')
                .trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase(Locale.US)
            if (lower.startsWith("fetching available models") ||
                lower.startsWith("available models") ||
                lower.startsWith("error:") ||
                lower == "models" ||
                lower == "id name" ||
                (lower.startsWith("model ") && lower.contains("description")) ||
                line.all { it == '-' || it == '=' || it == '_' || it == ' ' }
            ) {
                continue
            }

            // Priority 2: Known model ID token anywhere on the line (e.g. `gemini-4-neon-high  Gemini 4 Neon (High)`)
            val tokenMatch = KNOWN_ID_TOKEN_REGEX.find(line)
            if (tokenMatch != null) {
                val idPart = tokenMatch.groupValues[1].trim()
                if (isValidModelId(idPart)) {
                    val remainder = line.removeRange(tokenMatch.range)
                        .replace(MULTI_SPACE_REGEX, " ")
                        .trim()
                        .trim('-', ':', '(', ')', '•')
                        .trim()
                    out.add(RawModelRow(id = idPart, label = remainder.ifEmpty { idPart }))
                    continue
                }
            }

            // Priority 3: `Display Label (model-id)` ONLY when not ending in an effort tag like `(High)`
            if (!TRAILING_EFFORT_PAREN_REGEX.containsMatchIn(line)) {
                val parenMatch = PAREN_ID_REGEX.matchEntire(line)
                if (parenMatch != null) {
                    val labelPart = parenMatch.groupValues[1].trim()
                    val idPart = parenMatch.groupValues[2].trim()
                    if (isValidModelId(idPart) && (idPart.contains('-') || idPart.contains('.') || idPart.contains(':'))) {
                        out.add(RawModelRow(id = idPart, label = labelPart.ifEmpty { idPart }))
                        continue
                    }
                }
            }

            if (lower.startsWith("orchestrator")) {
                val collapsed = line.replace(MULTI_SPACE_REGEX, " ").trim()
                if (isValidModelId(collapsed)) {
                    out.add(RawModelRow(id = collapsed, label = collapsed))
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
