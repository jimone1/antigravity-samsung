package com.antigravity.samsung.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

data class AgyCliResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

/**
 * One-shot CLI runner for `libagy.so` with separate stdout/stderr draining,
 * bounded memory usage, and real timeout enforcement.
 */
object AgyCli {
    private const val MAX_STDOUT_BYTES = 64 * 1024
    private const val MAX_STDERR_BYTES = 32 * 1024

    fun runAgy(
        binary: File,
        args: List<String>,
        cwd: File,
        env: Map<String, String>,
        timeoutSeconds: Int
    ): AgyCliResult {
        val pb = ProcessBuilder(listOf(binary.absolutePath) + args)
        pb.directory(cwd)
        pb.environment().putAll(env)

        val proc = pb.start()
        runCatching { proc.outputStream.close() }

        val (stdoutThread, readStdout) = drainStreamBounded(
            stream = proc.inputStream,
            maxBytes = MAX_STDOUT_BYTES,
            threadName = "agy-cli-stdout"
        )
        val (stderrThread, readStderr) = drainStreamBounded(
            stream = proc.errorStream,
            maxBytes = MAX_STDERR_BYTES,
            threadName = "agy-cli-stderr"
        )

        val finished = try {
            proc.waitFor(timeoutSeconds.toLong().coerceAtLeast(1L), TimeUnit.SECONDS)
        } catch (ie: InterruptedException) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            Thread.currentThread().interrupt()
            throw ie
        }

        if (!finished) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            stdoutThread.join(1_000L)
            stderrThread.join(1_000L)
            return AgyCliResult(
                exitCode = 124,
                stdout = readStdout().trim(),
                stderr = readStderr().trim()
            )
        }

        stdoutThread.join(2_000L)
        stderrThread.join(2_000L)
        val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
        return AgyCliResult(
            exitCode = exitCode,
            stdout = readStdout().trim(),
            stderr = readStderr().trim()
        )
    }

    private fun drainStreamBounded(
        stream: InputStream,
        maxBytes: Int,
        threadName: String
    ): Pair<Thread, () -> String> {
        val lock = Any()
        val outBuf = ByteArrayOutputStream()
        val thread = Thread({
            runCatching {
                stream.use { input ->
                    val chunk = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n <= 0) break
                        val allowed = minOf(n, maxBytes - total)
                        if (allowed > 0) {
                            synchronized(lock) {
                                outBuf.write(chunk, 0, allowed)
                            }
                            total += allowed
                        }
                    }
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
        val reader = { synchronized(lock) { outBuf.toString(Charsets.UTF_8.name()) } }
        return thread to reader
    }
}
