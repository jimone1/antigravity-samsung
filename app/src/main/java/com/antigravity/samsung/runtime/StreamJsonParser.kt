package com.antigravity.samsung.runtime

import org.json.JSONObject

sealed class StreamEvent {
    data class Init(
        val conversationId: String,
        val tools: List<String>,
        val permissionMode: String
    ) : StreamEvent()

    data class AgentTextDelta(
        val stepIndex: Int,
        val textDelta: String
    ) : StreamEvent()

    data class ToolStep(
        val stepIndex: Int,
        val state: String,
        val toolName: String,
        val parametersJson: String,
        val output: String,
        val errorMessage: String?,
        val durationSeconds: Double?
    ) : StreamEvent()

    data class Result(
        val conversationId: String,
        val status: String,
        val response: String,
        val error: String?,
        val durationSeconds: Double?,
        val totalTokens: Int
    ) : StreamEvent()

    data class StepOther(
        val stepIndex: Int,
        val stepType: String,
        val state: String
    ) : StreamEvent()

    data class Unknown(val rawLine: String) : StreamEvent()
}

/**
 * Pure NDJSON encoder/decoder for `agy --input-format stream-json --output-format stream-json`.
 */
object StreamJsonParser {

    fun buildUserTurnJson(prompt: String): String {
        val message = JSONObject().put("content", prompt)
        return JSONObject()
            .put("event", "user")
            .put("message", message)
            .toString()
    }

    fun parseLine(rawLine: String): StreamEvent? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null

        val root = try {
            JSONObject(trimmed)
        } catch (_: Throwable) {
            return StreamEvent.Unknown(trimmed)
        }

        return when (root.optStringOrNull("event").orEmpty()) {
            "init" -> {
                val initObj = root.optJSONObject("init") ?: JSONObject()
                val toolsArr = initObj.optJSONArray("tools")
                val tools = buildList {
                    if (toolsArr != null) {
                        for (i in 0 until toolsArr.length()) {
                            if (!toolsArr.isNull(i)) {
                                val entry = toolsArr.optString(i, "")
                                if (entry.isNotBlank()) add(entry)
                            }
                        }
                    }
                }

                StreamEvent.Init(
                    conversationId = root.optStringOrNull("conversation_id").orEmpty(),
                    tools = tools,
                    permissionMode = initObj.optStringOrNull("permission_mode").orEmpty()
                )
            }

            "step_update" -> {
                val step = root.optJSONObject("step_update") ?: return StreamEvent.Unknown(trimmed)
                val stepIndex = step.optInt("step_index", -1)
                val state = step.optStringOrNull("state").orEmpty()
                val stepType = step.optStringOrNull("step_type").orEmpty()

                when (stepType) {
                    "agent_response" -> {
                        StreamEvent.AgentTextDelta(
                            stepIndex = stepIndex,
                            textDelta = step.optStringOrNull("text_delta").orEmpty()
                        )
                    }

                    "tool" -> {
                        val toolInfo = step.optJSONObject("tool_info") ?: JSONObject()
                        val toolName = step.optStringOrNull("tool_name")?.takeIf { it.isNotBlank() }
                            ?: toolInfo.optStringOrNull("name")?.takeIf { it.isNotBlank() }
                            ?: "tool"
                        val params = if (!toolInfo.has("parameters") || toolInfo.isNull("parameters")) {
                            ""
                        } else {
                            when (val p = toolInfo.opt("parameters")) {
                                is JSONObject -> p.toString(2)
                                null, JSONObject.NULL -> ""
                                else -> p.toString()
                            }
                        }
                        val output = toolInfo.optStringOrNull("output").orEmpty()
                        val errObj = toolInfo.optJSONObject("error")
                        val errMsg = if (errObj != null) {
                            val type = errObj.optStringOrNull("type")?.trim().orEmpty()
                            val msg = errObj.optStringOrNull("message")?.trim().orEmpty()
                            if (type.isNotEmpty() && msg.isNotEmpty()) "$type: $msg"
                            else msg.ifEmpty { type.ifEmpty { null } }
                        } else {
                            toolInfo.optStringOrNull("error")?.takeIf { it.isNotBlank() }
                        }
                        val dur = step.optDoubleOrNull("duration_seconds")

                        StreamEvent.ToolStep(
                            stepIndex = stepIndex,
                            state = state,
                            toolName = toolName,
                            parametersJson = params,
                            output = output,
                            errorMessage = errMsg,
                            durationSeconds = dur
                        )
                    }

                    else -> StreamEvent.StepOther(stepIndex = stepIndex, stepType = stepType, state = state)
                }
            }

            "result" -> {
                val res = root.optJSONObject("result") ?: root
                val usage = res.optJSONObject("usage") ?: JSONObject()
                val err = res.optStringOrNull("error")?.takeIf { it.isNotBlank() }
                val dur = res.optDoubleOrNull("duration_seconds")
                val status = res.optStringOrNull("status")?.takeIf { it.isNotBlank() }
                    ?: if (err == null) "SUCCESS" else "ERROR"
                val conversationId = res.optStringOrNull("conversation_id")
                    ?: root.optStringOrNull("conversation_id").orEmpty()

                StreamEvent.Result(
                    conversationId = conversationId,
                    status = status,
                    response = res.optStringOrNull("response").orEmpty(),
                    error = err,
                    durationSeconds = dur,
                    totalTokens = usage.optInt("total_tokens", 0)
                )
            }

            else -> StreamEvent.Unknown(trimmed)
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeUnless { it.isNaN() || it.isInfinite() }

    private val urlRegex = Regex("""https://[^\s"'<>]+""")

    fun extractFirstHttpsUrl(text: String): String? {
        val raw = urlRegex.find(text)?.value ?: return null
        return raw.trimEnd('.', ',', ')', ']', '>', ';')
            .takeIf { it.length > "https://".length }
    }
}
