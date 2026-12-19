package com.antigravity.samsung

import com.antigravity.samsung.mcp.McpProtocolHandler
import com.antigravity.samsung.mcp.McpToolExecutor
import com.antigravity.samsung.mcp.McpToolResult
import com.antigravity.samsung.mcp.McpToolSpec
import com.antigravity.samsung.mcp.SamsungMcpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL

class McpProtocolAndServerTest {

    private class FakeExecutor : McpToolExecutor {
        override fun listTools(): List<McpToolSpec> = listOf(
            McpToolSpec(
                name = "shizuku_shell",
                description = "Fake Shizuku shell",
                inputSchema = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject().put("command", JSONObject().put("type", "string"))
                    )
                    .put("required", JSONArray(listOf("command")))
            )
        )

        override suspend fun callTool(name: String, arguments: JSONObject): McpToolResult {
            return if (name == "shizuku_shell") {
                val cmd = arguments.optString("command", "")
                McpToolResult("ran:$cmd uid=2000", isError = false)
            } else {
                McpToolResult("unknown:$name", isError = true)
            }
        }
    }

    @Test
    fun streamableHttpEndToEndFlow() {
        val handler = McpProtocolHandler(FakeExecutor())
        val server = SamsungMcpServer(handler)
        val port = server.start()
        try {
            assertTrue(port > 0)

            // 1. Unauthorized request must fail with 401
            val unauth = post(server.endpointUrl, null, """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
            assertEquals(401, unauth.first)

            // 2. Initialize returns protocolVersion + Mcp-Session-Id header
            val initResp = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{}}}"""
            )
            assertEquals(200, initResp.first)
            assertNotNull(initResp.third["Mcp-Session-Id"])
            val initJson = JSONObject(initResp.second)
            assertEquals("2025-03-26", initJson.getJSONObject("result").getString("protocolVersion"))
            assertEquals("samsung-device", initJson.getJSONObject("result").getJSONObject("serverInfo").getString("name"))

            // 3. Notification returns 202 Accepted with empty body
            val notifResp = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
            )
            assertEquals(202, notifResp.first)

            // 4. tools/list returns shizuku_shell
            val listResp = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
            )
            assertEquals(200, listResp.first)
            val tools = JSONObject(listResp.second).getJSONObject("result").getJSONArray("tools")
            assertEquals(1, tools.length())
            assertEquals("shizuku_shell", tools.getJSONObject(0).getString("name"))

            // 5. tools/call invokes executor and returns MCP text content
            val callResp = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"shizuku_shell","arguments":{"command":"id"}}}"""
            )
            assertEquals(200, callResp.first)
            val callResult = JSONObject(callResp.second).getJSONObject("result")
            assertFalse(callResult.getBoolean("isError"))
            assertEquals(
                "ran:id uid=2000",
                callResult.getJSONArray("content").getJSONObject(0).getString("text")
            )

            // 6. GET /mcp returns 405 Method Not Allowed per Streamable HTTP spec
            val conn = (URL(server.endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer ${server.bearerToken}")
            }
            assertEquals(405, conn.responseCode)
            conn.disconnect()
        } finally {
            server.stop()
        }
    }

    @Test
    fun stopFollowedByStartRestartsCleanlyAndServesRequests() {
        val server = SamsungMcpServer(McpProtocolHandler(FakeExecutor()))
        try {
            val firstPort = server.start()
            assertTrue(firstPort > 0)
            assertTrue(server.isRunning)

            val firstPing = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
            )
            assertEquals(200, firstPing.first)
            assertEquals(1, JSONObject(firstPing.second).getInt("id"))

            server.stop()
            assertFalse(server.isRunning)
            assertEquals(-1, server.port)

            val secondPort = server.start()
            assertTrue(secondPort > 0)
            assertTrue(server.isRunning)

            val secondPing = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":2,"method":"ping"}"""
            )
            assertEquals(200, secondPing.first)
            assertEquals(2, JSONObject(secondPing.second).getInt("id"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsRequestWithOriginHeader() {
        val server = SamsungMcpServer(McpProtocolHandler(FakeExecutor()))
        val port = server.start()
        try {
            val body = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val statusLine = Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val rawReq = buildString {
                    append("POST /mcp HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Origin: https://evil.example\r\n")
                    append("Authorization: Bearer ${server.bearerToken}\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("\r\n")
                }
                out.write(rawReq.toByteArray(Charsets.US_ASCII))
                out.write(bodyBytes)
                out.flush()
                BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8)).readLine()
            }
            assertNotNull(statusLine)
            assertTrue("Expected 403 status line, got: $statusLine", statusLine!!.startsWith("HTTP/1.1 403"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun batchJsonArrayReturnsInvalidRequestError() {
        val server = SamsungMcpServer(McpProtocolHandler(FakeExecutor()))
        server.start()
        try {
            val emptyBatch = post(server.endpointUrl, server.bearerToken, "[]")
            assertEquals(200, emptyBatch.first)
            val emptyErr = JSONObject(emptyBatch.second).getJSONObject("error")
            assertEquals(-32600, emptyErr.getInt("code"))

            val nonEmptyBatch = post(
                server.endpointUrl,
                server.bearerToken,
                """[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""
            )
            assertEquals(200, nonEmptyBatch.first)
            val batchErr = JSONObject(nonEmptyBatch.second).getJSONObject("error")
            assertEquals(-32600, batchErr.getInt("code"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientDisconnectMidRequestDoesNotCrashServer() {
        val server = SamsungMcpServer(McpProtocolHandler(FakeExecutor()))
        val port = server.start()
        try {
            // 1. Disconnect immediately after sending partial headers
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }

            // 2. Disconnect mid-body after declaring larger Content-Length
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                val partial = buildString {
                    append("POST /mcp HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Authorization: Bearer ${server.bearerToken}\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: 512\r\n")
                    append("\r\n")
                    append("""{"jsonrpc":"2.0","id":99""")
                }
                out.write(partial.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            // 3. Subsequent valid request must still succeed with 200
            assertTrue(server.isRunning)
            val okResp = post(
                server.endpointUrl,
                server.bearerToken,
                """{"jsonrpc":"2.0","id":42,"method":"ping"}"""
            )
            assertEquals(200, okResp.first)
            assertEquals(42, JSONObject(okResp.second).getInt("id"))
        } finally {
            server.stop()
        }
    }

    private fun post(
        url: String,
        bearerToken: String?,
        body: String
    ): Triple<Int, String, Map<String, String>> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (bearerToken != null) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        val headers = conn.headerFields
            .filterKeys { it != null }
            .mapValues { it.value.joinToString(",") }
        conn.disconnect()
        return Triple(code, text, headers)
    }
}
