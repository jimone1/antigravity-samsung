package com.antigravity.samsung

import com.antigravity.samsung.mcp.McpProtocolHandler
import com.antigravity.samsung.mcp.McpToolExecutor
import com.antigravity.samsung.mcp.McpToolResult
import com.antigravity.samsung.mcp.McpToolSpec
import com.antigravity.samsung.mcp.SamsungMcpServer
import com.antigravity.samsung.runtime.AgyCli
import com.antigravity.samsung.runtime.ConversationListParser
import com.antigravity.samsung.runtime.ModelListParser
import com.antigravity.samsung.runtime.StreamEvent
import com.antigravity.samsung.runtime.StreamJsonParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real black-box contract integration tests against the actual `agy` v1.6.1 binary.
 * Uses `AGY_TEST_BIN` env var or `/tmp/agy-test-bin/agy`; gracefully skipped via `Assume`
 * on CI runners where the Linux binary is not installed, while running fully (`skipped="0"`)
 * whenever the binary is present.
 */
class RealAgyContractIntegrationTest {

    private fun requireRealAgyBinary(): File {
        val path = System.getenv("AGY_TEST_BIN")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "/tmp/agy-test-bin/agy"
        val bin = File(path)
        Assume.assumeTrue("Real agy binary not available at $path", bin.isFile && bin.canExecute())
        return bin
    }

    private fun baseEnv(
        homeDir: File,
        geminiApiKey: String? = null,
        geminiBaseUrl: String? = null
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = File(homeDir, "tmp").apply { mkdirs() }.absolutePath
        env["PATH"] = System.getenv("PATH") ?: "/usr/bin:/bin"
        env["TERM"] = "dumb"
        env["NO_COLOR"] = "1"
        env["AGY_CLI_FORCE_FILE_TOKEN_STORAGE"] = "1"
        env["AGY_CLI_DISABLE_AUTO_UPDATE"] = "1"
        if (!geminiApiKey.isNullOrBlank()) {
            env["GEMINI_API_KEY"] = geminiApiKey
        }
        if (!geminiBaseUrl.isNullOrBlank()) {
            env["GOOGLE_GEMINI_BASE_URL"] = geminiBaseUrl
        }
        return env
    }

    private fun writeGeminiSettings(homeDir: File) {
        val cliDir = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }
        File(cliDir, "settings.json").writeText("""{"modelProvider":"gemini"}""", Charsets.UTF_8)
    }

    private class MockGeminiServer(
        private val responder: (callIndex: Int, requestPath: String, requestBody: String) -> String
    ) {
        private val callCounter = AtomicInteger(0)
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        private val acceptThread = Thread({
            while (!serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                Thread({ handleClient(client) }, "mock-gemini-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "mock-gemini-accept").apply {
            isDaemon = true
            start()
        }

        private fun handleClient(socket: Socket) {
            runCatching {
                socket.use { s ->
                    s.soTimeout = 10_000
                    val input = BufferedInputStream(s.getInputStream())
                    val reqLine = readLine(input) ?: return
                    val parts = reqLine.split(" ")
                    val path = if (parts.size >= 2) parts[1] else "/"
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                                line.substring(idx + 1).trim()
                        }
                    }
                    val reqBody = readBody(input, headers).toString(Charsets.UTF_8)
                    val idx = callCounter.incrementAndGet()
                    val sseBytes = responder(idx, path, reqBody).toByteArray(Charsets.UTF_8)
                    val respHeader = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream; charset=utf-8\r\n")
                        append("Content-Length: ${sseBytes.size}\r\n")
                        append("Connection: close\r\n")
                        append("\r\n")
                    }
                    val out = s.getOutputStream()
                    out.write(respHeader.toByteArray(Charsets.US_ASCII))
                    out.write(sseBytes)
                    out.flush()
                }
            }
        }

        private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
            val te = headers["transfer-encoding"].orEmpty().lowercase(Locale.US)
            if (te.contains("chunked")) {
                val out = ByteArrayOutputStream()
                while (true) {
                    val sizeLine = readLine(input)?.trim() ?: break
                    val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                    if (size <= 0) {
                        readLine(input)
                        break
                    }
                    out.write(readExact(input, size))
                    readLine(input)
                }
                return out.toByteArray()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            return if (len > 0) readExact(input, len) else ByteArray(0)
        }

        private fun readExact(input: InputStream, length: Int): ByteArray {
            val buf = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(buf, off, length - off)
                if (n <= 0) break
                off += n
            }
            return if (off == length) buf else buf.copyOf(off)
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            var prevCr = false
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
                if (b == '\n'.code) {
                    val bytes = out.toByteArray()
                    val len = if (prevCr && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, len, Charsets.UTF_8)
                }
                prevCr = (b == '\r'.code)
                out.write(b)
            }
        }

        fun stop() {
            runCatching { serverSocket.close() }
            acceptThread.interrupt()
        }
    }

    private fun startMockGeminiServer(
        responder: (callIndex: Int, requestPath: String, requestBody: String) -> String
    ): Pair<MockGeminiServer, Int> {
        val srv = MockGeminiServer(responder)
        return srv to srv.port
    }

    private fun sseTextEvent(text: String): String {
        val obj = JSONObject()
            .put(
                "candidates",
                listOf(
                    JSONObject()
                        .put(
                            "content",
                            JSONObject()
                                .put("role", "model")
                                .put("parts", listOf(JSONObject().put("text", text)))
                        )
                        .put("finishReason", "STOP")
                )
            )
            .put(
                "usageMetadata",
                JSONObject()
                    .put("promptTokenCount", 12)
                    .put("candidatesTokenCount", 6)
                    .put("totalTokenCount", 18)
            )
        return "data: $obj\n\n"
    }

    private fun sseFunctionCallEvent(toolName: String, args: JSONObject = JSONObject()): String {
        val obj = JSONObject()
            .put(
                "candidates",
                listOf(
                    JSONObject()
                        .put(
                            "content",
                            JSONObject()
                                .put("role", "model")
                                .put(
                                    "parts",
                                    listOf(
                                        JSONObject().put(
                                            "functionCall",
                                            JSONObject()
                                                .put("name", toolName)
                                                .put("args", args)
                                        )
                                    )
                                )
                        )
                        .put("finishReason", "STOP")
                )
            )
            .put(
                "usageMetadata",
                JSONObject()
                    .put("promptTokenCount", 10)
                    .put("candidatesTokenCount", 5)
                    .put("totalTokenCount", 15)
            )
        return "data: $obj\n\n"
    }

    @Test
    fun realAgyVersionAndAuthStatusContracts() {
        val agyBin = requireRealAgyBinary()
        val tempRoot = Files.createTempDirectory("agy_contract_auth").toFile()
        try {
            val oauthHome = File(tempRoot, "oauth_home").apply { mkdirs() }
            val ws = File(tempRoot, "ws").apply { mkdirs() }

            // 1. --version contract: exit 0, pure stdout "1.6.1", empty stderr
            val ver = AgyCli.runAgy(agyBin, listOf("--version"), ws, baseEnv(oauthHome), 15)
            assertEquals(0, ver.exitCode)
            assertEquals("1.6.1", ver.stdout.trim())
            assertEquals("", ver.stderr.trim())

            // 2. login --status in signed-out OAuth home -> non-zero exit
            val signedOut = AgyCli.runAgy(agyBin, listOf("login", "--status"), ws, baseEnv(oauthHome), 15)
            assertTrue("Expected non-zero exit when signed out, got ${signedOut.exitCode}", signedOut.exitCode != 0)

            // 3. login --status in Gemini API key mode -> exit 0
            val geminiHome = File(tempRoot, "gemini_home").apply { mkdirs() }
            writeGeminiSettings(geminiHome)
            val geminiStatus = AgyCli.runAgy(
                agyBin,
                listOf("login", "--status"),
                ws,
                baseEnv(geminiHome, geminiApiKey = "test-key"),
                15
            )
            assertEquals("stderr=${geminiStatus.stderr}", 0, geminiStatus.exitCode)

            // 4. remote-control status -> exit 0, stdout contains "Daemon status"
            val rcStatus = AgyCli.runAgy(agyBin, listOf("remote-control", "status"), ws, baseEnv(oauthHome), 15)
            assertEquals("stderr=${rcStatus.stderr}", 0, rcStatus.exitCode)
            assertTrue(
                "Expected 'Daemon status' in stdout, got: ${rcStatus.stdout}",
                rcStatus.stdout.contains("Daemon status", ignoreCase = true)
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun realAgyModelsAndEffortSelectionAccepted() {
        val agyBin = requireRealAgyBinary()
        val tempRoot = Files.createTempDirectory("agy_contract_models").toFile()
        val (mockServer, mockPort) = startMockGeminiServer { _, _, _ -> sseTextEvent("MODEL_OK") }
        try {
            val home = File(tempRoot, "home").apply { mkdirs() }
            val ws = File(tempRoot, "ws").apply { mkdirs() }
            writeGeminiSettings(home)
            val env = baseEnv(home, geminiApiKey = "test-key", geminiBaseUrl = "http://127.0.0.1:$mockPort")

            // 1. Run real `agy models` and parse via ModelListParser
            val modelsRes = AgyCli.runAgy(agyBin, listOf("models"), ws, env, 15)
            assertEquals("stderr=${modelsRes.stderr}", 0, modelsRes.exitCode)

            val parsed = ModelListParser.parseCliModels(modelsRes.stdout)
            assertTrue("Expected >= 6 options (default + >=5 families), got ${parsed.size}: $parsed", parsed.size >= 6)
            assertEquals("", parsed.first().id)

            val invalidEffortIds = setOf("high", "medium", "low", "xhigh", "max", "none")
            assertFalse(
                "Parsed models must not contain raw effort labels as IDs: $parsed",
                parsed.any { it.id.lowercase() in invalidEffortIds }
            )

            // 2. Verify coerced (--model gemini-4-neon, --effort xhigh) is accepted by real agy
            val neonEffort = ModelListParser.coerceEffortForModel("gemini-4-neon", "xhigh", parsed)
            assertEquals("xhigh", neonEffort)
            val neonCmd = listOf(
                agyBin.absolutePath,
                "--model", "gemini-4-neon",
                "--effort", neonEffort,
                "--input-format", "stream-json",
                "--output-format", "stream-json",
                "--dangerously-skip-permissions"
            )
            val neonRun = runSingleTurnStreamJson(neonCmd, ws, env, "Ping neon")
            assertEquals("stderr=${neonRun.stderr}", 0, neonRun.exitCode)
            assertFalse(neonRun.stderr.contains("invalid model selection", ignoreCase = true))
            assertTrue(neonRun.events.any { it is StreamEvent.Result && it.status == "SUCCESS" })

            // 3. Verify coerced default model ("") with unsupported "medium" drops --effort so real agy succeeds
            val defaultCoerced = ModelListParser.coerceEffortForModel("", "medium", parsed)
            assertEquals("", defaultCoerced)
            val defaultCmd = buildList {
                add(agyBin.absolutePath)
                if (defaultCoerced.isNotBlank()) {
                    add("--effort")
                    add(defaultCoerced)
                }
                add("--input-format")
                add("stream-json")
                add("--output-format")
                add("stream-json")
                add("--dangerously-skip-permissions")
            }
            val defaultRun = runSingleTurnStreamJson(defaultCmd, ws, env, "Ping default")
            assertEquals("stderr=${defaultRun.stderr}", 0, defaultRun.exitCode)
            assertFalse(defaultRun.stderr.contains("invalid model selection", ignoreCase = true))
            assertTrue(defaultRun.events.any { it is StreamEvent.Result && it.status == "SUCCESS" })
        } finally {
            mockServer.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun realAgyEndToEndStreamJsonWithRealSamsungMcpServerAndConversationsList() {
        val agyBin = requireRealAgyBinary()
        val tempRoot = Files.createTempDirectory("agy_contract_e2e").toFile()

        // 1. Start REAL SamsungMcpServer with eager `device_info` tool
        val fakeExecutor = object : McpToolExecutor {
            override fun listTools(): List<McpToolSpec> = listOf(
                McpToolSpec(
                    name = "device_info",
                    description = "Return Samsung device info",
                    inputSchema = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject()),
                    eager = true
                )
            )

            override suspend fun callTool(name: String, arguments: JSONObject): McpToolResult {
                return if (name == "device_info") {
                    McpToolResult("SAMSUNG_S25_ULTRA_OK", isError = false)
                } else {
                    McpToolResult("Unknown tool: $name", isError = true)
                }
            }
        }
        val mcpServer = SamsungMcpServer(McpProtocolHandler(fakeExecutor))
        val capturedGeminiBodies = CopyOnWriteArrayList<String>()
        val (mockGemini, mockPort) = startMockGeminiServer { callIdx, _, reqBody ->
            capturedGeminiBodies.add(reqBody)
            if (callIdx == 1 && !reqBody.contains("SAMSUNG_S25_ULTRA_OK")) {
                sseFunctionCallEvent(
                    "mcp_samsung-device_device_info",
                    JSONObject().put("toolSummary", "Check Samsung device info")
                )
            } else {
                sseTextEvent("SAMSUNG_E2E_VERIFIED")
            }
        }

        try {
            val mcpPort = mcpServer.start()
            assertTrue(mcpPort > 0)

            val home = File(tempRoot, "home").apply { mkdirs() }
            val ws = File(tempRoot, "ws").apply { mkdirs() }
            writeGeminiSettings(home)
            File(ws, "GEMINI.md").writeText("# Samsung Workspace\nUse device_info when asked.\n", Charsets.UTF_8)

            // Exact mcp_config.json schema written by AgyRuntimeManager.syncAgyConfigs()
            val configDir = File(home, ".gemini/config").apply { mkdirs() }
            val mcpConfig = JSONObject().put(
                "mcpServers",
                JSONObject().put(
                    "samsung-device",
                    JSONObject()
                        .put("serverUrl", mcpServer.endpointUrl)
                        .put("headers", JSONObject().put("Authorization", "Bearer ${mcpServer.bearerToken}"))
                        .put("timeoutSeconds", 60)
                        .put(
                            "tools",
                            JSONObject().put("device_info", JSONObject().put("eager", true))
                        )
                )
            )
            File(configDir, "mcp_config.json").writeText(mcpConfig.toString(2), Charsets.UTF_8)

            val env = baseEnv(home, geminiApiKey = "test-key", geminiBaseUrl = "http://127.0.0.1:$mockPort")
            val cmd = listOf(
                agyBin.absolutePath,
                "--input-format", "stream-json",
                "--output-format", "stream-json",
                "--dangerously-skip-permissions"
            )

            val run = runSingleTurnStreamJson(cmd, ws, env, "Check device info marker E2E_TITLE_99")
            assertEquals("stderr=${run.stderr}", 0, run.exitCode)

            // Confirm real agy forwarded our eager MCP tool in functionDeclarations
            assertTrue("Expected at least 2 Gemini API calls, got ${capturedGeminiBodies.size}", capturedGeminiBodies.size >= 2)
            assertTrue(
                "Expected mcp_samsung-device_device_info in Gemini request functionDeclarations",
                capturedGeminiBodies[0].contains("mcp_samsung-device_device_info")
            )
            assertTrue(
                "Expected SAMSUNG_S25_ULTRA_OK in Gemini request functionResponse. calls=${capturedGeminiBodies.size}, events=${run.events}, secondBody=${capturedGeminiBodies.drop(1).map { it.take(500) }}",
                capturedGeminiBodies.drop(1).any { it.contains("SAMSUNG_S25_ULTRA_OK") }
            )

            // Confirm parsed StreamJsonParser events
            val initEvent = run.events.filterIsInstance<StreamEvent.Init>().firstOrNull()
            assertNotNull("Expected StreamEvent.Init", initEvent)
            assertTrue("Expected non-blank conversationId", initEvent!!.conversationId.isNotBlank())

            val toolEvents = run.events.filterIsInstance<StreamEvent.ToolStep>()
            assertTrue(
                "Expected StreamEvent.ToolStep containing SAMSUNG_S25_ULTRA_OK, got: $toolEvents",
                toolEvents.any { it.output.contains("SAMSUNG_S25_ULTRA_OK") }
            )

            val resultEvent = run.events.filterIsInstance<StreamEvent.Result>().lastOrNull()
            assertNotNull("Expected StreamEvent.Result", resultEvent)
            assertEquals("SUCCESS", resultEvent!!.status)
            assertTrue(
                "Expected SAMSUNG_E2E_VERIFIED in result response, got: ${resultEvent.response}",
                resultEvent.response.contains("SAMSUNG_E2E_VERIFIED")
            )

            // Now run real `agy conversations list --limit 0` and parse via ConversationListParser
            val listRes = AgyCli.runAgy(agyBin, listOf("conversations", "list", "--limit", "0"), ws, env, 15)
            assertEquals("stderr=${listRes.stderr}", 0, listRes.exitCode)

            val conversations = ConversationListParser.parse(listRes.stdout)
            val saved = conversations.firstOrNull { it.id == initEvent.conversationId }
            assertNotNull(
                "Expected conversation ${initEvent.conversationId} in parsed list: $conversations (raw:\n${listRes.stdout})",
                saved
            )
            assertFalse("Title must not contain raw size column 'KB': ${saved!!.title}", saved.title.contains("KB"))
            assertFalse("Title must not contain raw status 'idle': ${saved.title}", saved.title.contains("idle"))
            assertTrue("Expected clean title containing E2E_TITLE_99, got: ${saved.title}", saved.title.contains("E2E_TITLE_99"))
            assertTrue("Expected updatedAtMs > 0L", saved.updatedAtMs > 0L)
            assertFalse(saved.isRemote)
        } finally {
            mcpServer.stop()
            mockGemini.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun realAgyUnknownConversationReturnsNotFoundResult() {
        val agyBin = requireRealAgyBinary()
        val tempRoot = Files.createTempDirectory("agy_contract_notfound").toFile()
        val (mockGemini, mockPort) = startMockGeminiServer { _, _, _ -> sseTextEvent("UNREACHABLE") }
        try {
            val home = File(tempRoot, "home").apply { mkdirs() }
            val ws = File(tempRoot, "ws").apply { mkdirs() }
            writeGeminiSettings(home)
            val env = baseEnv(home, geminiApiKey = "test-key", geminiBaseUrl = "http://127.0.0.1:$mockPort")

            val cmd = listOf(
                agyBin.absolutePath,
                "--conversation", "00000000-0000-0000-0000-000000000000",
                "--input-format", "stream-json",
                "--output-format", "stream-json",
                "--dangerously-skip-permissions"
            )
            val run = runSingleTurnStreamJson(cmd, ws, env, "Hello dead session")
            val resultEvent = run.events.filterIsInstance<StreamEvent.Result>().lastOrNull()
            assertNotNull("Expected StreamEvent.Result for unknown conversation (stderr=${run.stderr})", resultEvent)
            assertEquals("ERROR", resultEvent!!.status)
            assertTrue(
                "Expected 'not found' in error, got: ${resultEvent.error}",
                resultEvent.error.orEmpty().contains("not found", ignoreCase = true)
            )
        } finally {
            mockGemini.stop()
            tempRoot.deleteRecursively()
        }
    }

    private data class StreamRunResult(
        val exitCode: Int,
        val events: List<StreamEvent>,
        val stderr: String
    )

    private fun runSingleTurnStreamJson(
        command: List<String>,
        cwd: File,
        env: Map<String, String>,
        prompt: String
    ): StreamRunResult {
        val pb = ProcessBuilder(command).directory(cwd)
        pb.environment().apply {
            clear()
            putAll(env)
        }
        val proc = pb.start()
        val stderrBuf = StringBuilder()
        val errThread = Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        stderrBuf.append(line).append('\n')
                    }
                }
            }
        }, "agy-test-stderr").apply {
            isDaemon = true
            start()
        }

        val events = mutableListOf<StreamEvent>()
        try {
            val stdin = proc.outputStream.bufferedWriter(Charsets.UTF_8)
            stdin.write(StreamJsonParser.buildUserTurnJson(prompt))
            stdin.newLine()
            stdin.flush()

            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    val ev = StreamJsonParser.parseLine(line) ?: continue
                    events.add(ev)
                    if (ev is StreamEvent.Result) {
                        runCatching { stdin.close() }
                        break
                    }
                }
            }
            runCatching { stdin.close() }
            val finished = proc.waitFor(20, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
            }
            errThread.join(2_000)
            val exitCode = if (finished) proc.exitValue() else 124
            return StreamRunResult(exitCode, events, stderrBuf.toString())
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }
}
