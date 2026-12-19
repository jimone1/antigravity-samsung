package com.antigravity.samsung.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight embedded Streamable HTTP MCP server bound exclusively to 127.0.0.1.
 * Protected by a per-launch cryptographic Bearer token so only our local `libagy.so` process can call it.
 */
class SamsungMcpServer(
    private val handler: McpProtocolHandler,
    private val onLog: (String) -> Unit = {}
) {
    private var dispatcher: ExecutorCoroutineDispatcher? = null
    private var scope: CoroutineScope? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = -1
        private set

    val bearerToken: String = generateToken()
    private val sessionId: String = UUID.randomUUID().toString()

    val endpointUrl: String
        get() = "http://127.0.0.1:$port/mcp"

    val isRunning: Boolean
        get() = serverSocket?.let { !it.isClosed } == true && port > 0

    @Synchronized
    fun start(): Int {
        if (isRunning) return port

        // Clean up any stale dispatcher/scope from a prior stop or accept-loop exit.
        scope?.cancel()
        dispatcher?.close()

        val threadCounter = AtomicInteger(1)
        val executor = Executors.newFixedThreadPool(MAX_CONCURRENT_CONNECTIONS) { runnable ->
            Thread(runnable, "mcp-worker-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val freshDispatcher = executor.asCoroutineDispatcher()
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            val msg = "${throwable.javaClass.simpleName}: ${throwable.message}"
            onLog("MCP server coroutine error: $msg")
            com.antigravity.samsung.runtime.HealthMonitor.report(
                code = "MCP_SERVER_ERROR",
                severity = com.antigravity.samsung.runtime.HealthSeverity.ERROR,
                title = "MCP 本地服务协程异常",
                detail = msg
            )
        }
        val freshScope = CoroutineScope(SupervisorJob() + freshDispatcher + exceptionHandler)
        val connectionSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)

        val sock = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        dispatcher = freshDispatcher
        scope = freshScope
        serverSocket = sock
        port = sock.localPort
        onLog("MCP server listening on http://127.0.0.1:$port/mcp")

        val acceptor = Thread({
            try {
                while (!sock.isClosed) {
                    val client = try {
                        sock.accept()
                    } catch (t: Throwable) {
                        if (sock.isClosed) break
                        val msg = "${t.javaClass.simpleName}: ${t.message}"
                        onLog("MCP accept error: $msg")
                        com.antigravity.samsung.runtime.HealthMonitor.report(
                            code = "MCP_SERVER_ERROR",
                            severity = com.antigravity.samsung.runtime.HealthSeverity.ERROR,
                            title = "MCP 本地监听循环异常终止",
                            detail = msg
                        )
                        break
                    }
                    if (!connectionSemaphore.tryAcquire(2, TimeUnit.SECONDS)) {
                        runCatching { client.close() }
                        continue
                    }
                    try {
                        freshScope.launch {
                            try {
                                handleClient(client)
                            } finally {
                                connectionSemaphore.release()
                            }
                        }
                    } catch (t: Throwable) {
                        connectionSemaphore.release()
                        runCatching { client.close() }
                        if (sock.isClosed) break
                    }
                }
            } finally {
                runCatching { sock.close() }
                synchronized(this@SamsungMcpServer) {
                    if (serverSocket === sock) {
                        serverSocket = null
                        port = -1
                    }
                }
            }
        }, "mcp-accept").apply {
            isDaemon = true
            start()
        }
        acceptThread = acceptor
        return port
    }

    @Synchronized
    fun stop() {
        val sock = serverSocket
        serverSocket = null
        port = -1
        runCatching { sock?.close() }
        acceptThread?.interrupt()
        acceptThread = null
        scope?.cancel()
        scope = null
        dispatcher?.close()
        dispatcher = null
        onLog("MCP server stopped")
    }

    private suspend fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                val headerDeadlineNs = System.nanoTime() + HEADER_DEADLINE_NS
                s.soTimeout = HEADER_READ_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()

                val requestLine = try {
                    readAsciiLine(input, MAX_HEADER_LINE_BYTES, headerDeadlineNs) ?: return
                } catch (_: HeaderTooLargeException) {
                    writeHttp(output, 414, "URI Too Long", "application/json", """{"error":"Request line too long"}""")
                    return
                } catch (_: HeaderTimeoutException) {
                    writeHttp(output, 408, "Request Timeout", "application/json", """{"error":"Request header timeout"}""")
                    return
                }

                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeHttp(output, 400, "Bad Request", "application/json", """{"error":"Bad Request"}""")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val rawPath = parts[1].substringBefore("?")

                val headers = mutableMapOf<String, String>()
                var headerCount = 0
                try {
                    while (true) {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(headerDeadlineNs - System.nanoTime())
                        if (remainingMs <= 0L) throw HeaderTimeoutException()
                        s.soTimeout = remainingMs.coerceIn(1L, HEADER_READ_TIMEOUT_MS.toLong()).toInt()
                        val line = readAsciiLine(input, MAX_HEADER_LINE_BYTES, headerDeadlineNs) ?: break
                        if (line.isEmpty()) break
                        headerCount++
                        if (headerCount > MAX_HEADERS) {
                            writeHttp(
                                output,
                                431,
                                "Request Header Fields Too Large",
                                "application/json",
                                """{"error":"Too many headers"}"""
                            )
                            return
                        }
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val key = line.substring(0, idx).trim().lowercase(Locale.US)
                            val value = line.substring(idx + 1).trim()
                            headers[key] = value
                        }
                    }
                } catch (_: HeaderTooLargeException) {
                    writeHttp(
                        output,
                        431,
                        "Request Header Fields Too Large",
                        "application/json",
                        """{"error":"Header line too long"}"""
                    )
                    return
                } catch (_: HeaderTimeoutException) {
                    writeHttp(output, 408, "Request Timeout", "application/json", """{"error":"Request header timeout"}""")
                    return
                }

                s.soTimeout = SOCKET_READ_TIMEOUT_MS

                if (headers.containsKey("origin")) {
                    drainSmallBody(input, headers)
                    writeHttp(output, 403, "Forbidden", "application/json", """{"error":"Browser Origin not allowed"}""")
                    return
                }

                if (!isValidLocalHost(headers["host"])) {
                    drainSmallBody(input, headers)
                    writeHttp(output, 403, "Forbidden", "application/json", """{"error":"Invalid Host header"}""")
                    return
                }

                if (rawPath != "/mcp" && rawPath != "/mcp/") {
                    drainSmallBody(input, headers)
                    writeHttp(output, 404, "Not Found", "application/json", """{"error":"Not Found"}""")
                    return
                }

                val authHeader = headers["authorization"].orEmpty()
                if (!isAuthorized(authHeader)) {
                    drainSmallBody(input, headers)
                    writeHttp(output, 401, "Unauthorized", "application/json", """{"error":"Unauthorized"}""")
                    return
                }

                when (method) {
                    "GET" -> {
                        writeHttp(
                            output = output,
                            status = 405,
                            reason = "Method Not Allowed",
                            contentType = "application/json",
                            body = """{"error":"SSE GET stream not enabled; use POST"}""",
                            extraHeaders = mapOf("Allow" to "POST, DELETE")
                        )
                    }

                    "DELETE" -> {
                        writeHttp(
                            output = output,
                            status = 200,
                            reason = "OK",
                            contentType = "application/json",
                            body = """{"closed":true}""",
                            extraHeaders = mapOf("Mcp-Session-Id" to sessionId)
                        )
                    }

                    "POST" -> {
                        val bodyBytes = try {
                            readRequestBody(input, headers)
                        } catch (_: PayloadTooLargeException) {
                            writeHttp(
                                output,
                                413,
                                "Payload Too Large",
                                "application/json",
                                """{"error":"Request body exceeds 4MB limit"}"""
                            )
                            return
                        } catch (_: BadRequestException) {
                            writeHttp(
                                output,
                                400,
                                "Bad Request",
                                "application/json",
                                """{"error":"Malformed request body"}"""
                            )
                            return
                        }
                        val bodyStr = bodyBytes.toString(Charsets.UTF_8)
                        when (val reply = handler.handlePayload(bodyStr)) {
                            is McpDispatchResponse.AcceptedNoBody -> {
                                writeHttp(
                                    output = output,
                                    status = 202,
                                    reason = "Accepted",
                                    contentType = "application/json",
                                    body = "",
                                    extraHeaders = mapOf("Mcp-Session-Id" to sessionId)
                                )
                            }
                            is McpDispatchResponse.JsonBody -> {
                                writeHttp(
                                    output = output,
                                    status = 200,
                                    reason = "OK",
                                    contentType = "application/json; charset=utf-8",
                                    body = reply.body,
                                    extraHeaders = mapOf("Mcp-Session-Id" to sessionId)
                                )
                            }
                        }
                    }

                    else -> {
                        writeHttp(output, 405, "Method Not Allowed", "application/json", """{"error":"Method not allowed"}""")
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            onLog("MCP client error: $msg")
            if (t !is java.io.IOException) {
                com.antigravity.samsung.runtime.HealthMonitor.report(
                    code = "MCP_SERVER_ERROR",
                    severity = com.antigravity.samsung.runtime.HealthSeverity.ERROR,
                    title = "MCP 请求处理异常",
                    detail = msg
                )
            }
        }
    }

    private fun isAuthorized(authHeader: String): Boolean {
        val expected = "Bearer $bearerToken".toByteArray(Charsets.UTF_8)
        val actual = authHeader.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun isValidLocalHost(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val trimmed = hostHeader.trim().lowercase(Locale.US)
        val colonIdx = trimmed.indexOf(':')
        val hostPart = if (colonIdx >= 0) trimmed.substring(0, colonIdx) else trimmed
        if (hostPart != "127.0.0.1" && hostPart != "localhost") return false
        if (colonIdx >= 0) {
            val portPart = trimmed.substring(colonIdx + 1)
            val parsedPort = portPart.toIntOrNull() ?: return false
            if (parsedPort !in 1..65535) return false
        }
        return true
    }

    private fun drainSmallBody(input: InputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toIntOrNull() ?: return
        if (len in 1..MAX_DRAIN_ON_ERROR_BYTES) {
            runCatching { readExact(input, len) }
        }
    }

    private fun readRequestBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val te = headers["transfer-encoding"].orEmpty().lowercase(Locale.US)
        if (te.contains("chunked")) {
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val sizeLine = try {
                    readAsciiLine(input, MAX_HEADER_LINE_BYTES)?.trim()
                } catch (_: HeaderTooLargeException) {
                    throw BadRequestException()
                } ?: throw BadRequestException()
                val sizeHex = sizeLine.substringBefore(';').trim()
                val chunkSize = sizeHex.toLongOrNull(16) ?: throw BadRequestException()
                if (chunkSize < 0L) throw BadRequestException()
                if (chunkSize == 0L) {
                    // Consume trailing headers/CRLF until empty line.
                    var trailerLines = 0
                    while (trailerLines <= MAX_HEADERS) {
                        val trailer = try {
                            readAsciiLine(input, MAX_HEADER_LINE_BYTES)
                        } catch (_: HeaderTooLargeException) {
                            throw BadRequestException()
                        } ?: break
                        if (trailer.isEmpty()) break
                        trailerLines++
                    }
                    break
                }
                if (chunkSize > MAX_BODY_BYTES.toLong() || total.toLong() + chunkSize > MAX_BODY_BYTES.toLong()) {
                    throw PayloadTooLargeException()
                }
                val chunk = readExact(input, chunkSize.toInt())
                out.write(chunk)
                total += chunk.size
                try {
                    readAsciiLine(input, MAX_HEADER_LINE_BYTES) // chunk trailing CRLF
                } catch (_: HeaderTooLargeException) {
                    throw BadRequestException()
                }
            }
            return out.toByteArray()
        }

        val rawLen = headers["content-length"] ?: return ByteArray(0)
        val contentLength = rawLen.toLongOrNull() ?: throw BadRequestException()
        if (contentLength < 0L) throw BadRequestException()
        if (contentLength > MAX_BODY_BYTES.toLong()) throw PayloadTooLargeException()
        if (contentLength == 0L) return ByteArray(0)
        return readExact(input, contentLength.toInt())
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun readAsciiLine(
        input: InputStream,
        maxBytes: Int,
        deadlineNs: Long = Long.MAX_VALUE
    ): String? {
        val out = ByteArrayOutputStream()
        var prevCr = false
        while (true) {
            if (deadlineNs != Long.MAX_VALUE && System.nanoTime() >= deadlineNs) {
                throw HeaderTimeoutException()
            }
            val b = try {
                input.read()
            } catch (ste: java.net.SocketTimeoutException) {
                if (deadlineNs != Long.MAX_VALUE) throw HeaderTimeoutException()
                throw ste
            }
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (prevCr && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            if (out.size() >= maxBytes) {
                throw HeaderTooLargeException()
            }
            prevCr = (b == '\r'.code)
            out.write(b)
        }
    }

    private fun writeHttp(
        output: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }

    private class HeaderTooLargeException : Exception()
    private class HeaderTimeoutException : Exception()
    private class PayloadTooLargeException : Exception()
    private class BadRequestException : Exception()

    companion object {
        private const val MAX_CONCURRENT_CONNECTIONS = 8
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_DRAIN_ON_ERROR_BYTES = 64 * 1024
        private const val HEADER_READ_TIMEOUT_MS = 3_000
        private const val HEADER_DEADLINE_NS = 3_000_000_000L
        private const val SOCKET_READ_TIMEOUT_MS = 15_000

        private fun generateToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(Locale.US, it) }
        }
    }
}
