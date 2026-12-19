package com.antigravity.samsung.mcp

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

data class McpToolSpec(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
    val eager: Boolean = false
)

data class McpToolResult(
    val text: String,
    val isError: Boolean = false
)

interface McpToolExecutor {
    fun listTools(): List<McpToolSpec>
    suspend fun callTool(name: String, arguments: JSONObject): McpToolResult
}

sealed class McpDispatchResponse {
    /** HTTP 200 OK with JSON body. */
    data class JsonBody(val body: String) : McpDispatchResponse()

    /** HTTP 202 Accepted for JSON-RPC notifications or client responses with no reply body. */
    data object AcceptedNoBody : McpDispatchResponse()
}

/**
 * Pure JSON-RPC 2.0 / MCP Streamable HTTP protocol dispatcher.
 * Separated from Android APIs so it can be unit tested directly on the JVM.
 */
class McpProtocolHandler(
    private val executor: McpToolExecutor,
    private val serverName: String = "samsung-device",
    private val serverVersion: String = "1.0.0",
    private val onLog: (String) -> Unit = {}
) {

    suspend fun handlePayload(rawBody: String): McpDispatchResponse {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            return McpDispatchResponse.JsonBody(
                jsonRpcError(JSONObject.NULL, -32700, "Empty JSON-RPC body").toString()
            )
        }

        if (trimmed.startsWith("[")) {
            return McpDispatchResponse.JsonBody(
                jsonRpcError(JSONObject.NULL, -32600, "JSON-RPC batches are not supported").toString()
            )
        }

        return try {
            val obj = JSONObject(trimmed)
            val reply = handleSingleObject(obj)
            if (reply == null) {
                McpDispatchResponse.AcceptedNoBody
            } else {
                McpDispatchResponse.JsonBody(reply.toString())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            McpDispatchResponse.JsonBody(
                jsonRpcError(JSONObject.NULL, -32700, "Parse error: ${t.message}").toString()
            )
        }
    }

    private suspend fun handleSingleObject(req: JSONObject): JSONObject? {
        val hasId = req.has("id")
        val id: Any = if (hasId) req.get("id") else JSONObject.NULL
        val method = if (req.isNull("method")) "" else req.optString("method", "")

        if (method.isEmpty()) {
            // Client JSON-RPC response objects (result/error without method) get 202 Accepted.
            if (req.has("result") || req.has("error")) {
                return null
            }
            return if (hasId) jsonRpcError(id, -32600, "Missing method") else null
        }

        // Notifications carry no id and expect HTTP 202 Accepted with no body.
        if (!hasId) {
            if (method == "notifications/initialized") {
                onLog("MCP client initialized")
            }
            return null
        }

        val params = req.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> {
                val requested = if (params.isNull("protocolVersion")) {
                    ""
                } else {
                    params.optString("protocolVersion", "")
                }
                onLog("MCP initialize (requested=${requested.ifBlank { "none" }}, negotiated=$SUPPORTED_PROTOCOL_VERSION)")
                val result = JSONObject()
                    .put("protocolVersion", SUPPORTED_PROTOCOL_VERSION)
                    .put(
                        "capabilities",
                        JSONObject().put("tools", JSONObject().put("listChanged", false))
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", serverName)
                            .put("version", serverVersion)
                    )
                jsonRpcSuccess(id, result)
            }

            "ping" -> jsonRpcSuccess(id, JSONObject())

            "tools/list" -> {
                val toolsArr = JSONArray()
                for (spec in executor.listTools()) {
                    toolsArr.put(
                        JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("inputSchema", spec.inputSchema)
                    )
                }
                jsonRpcSuccess(id, JSONObject().put("tools", toolsArr))
            }

            "tools/call" -> {
                val toolName = if (params.isNull("name")) "" else params.optString("name", "")
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                if (toolName.isBlank()) {
                    jsonRpcError(id, -32602, "Missing tool name")
                } else {
                    onLog("MCP tools/call -> $toolName")
                    val toolResult = try {
                        executor.callTool(toolName, arguments)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        McpToolResult(
                            text = "Tool execution failed: ${t.javaClass.simpleName}: ${t.message}",
                            isError = true
                        )
                    }
                    val content = JSONArray().put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", toolResult.text)
                    )
                    val result = JSONObject()
                        .put("content", content)
                        .put("isError", toolResult.isError)
                    jsonRpcSuccess(id, result)
                }
            }

            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }
    }

    private fun jsonRpcSuccess(id: Any, result: JSONObject): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)

    private fun jsonRpcError(id: Any, code: Int, message: String): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", code)
                    .put("message", message)
            )

    companion object {
        const val SUPPORTED_PROTOCOL_VERSION = "2025-03-26"
    }
}
