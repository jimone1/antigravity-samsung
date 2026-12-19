package com.antigravity.samsung.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * One-shot CLI runner for `libagy.so` with real timeout enforcement and bounded output draining.
 */
object AgyCli {
    private const val MAX_OUTPUT_BYTES = 64 * 1024

    fun runAgy(
        binary: File,
        args: List<String>,
        cwd: File,
        env: Map<String, String>,
        timeoutSeconds: Int
    ): Pair<Int, String> {
        val pb = ProcessBuilder(listOf(binary.absolutePath) + args)
        pb.directory(cwd)
        pb.environment().putAll(env)
        pb.redirectErrorStream(true)

        val proc = pb.start()
        runCatching { proc.outputStream.close() }

        val bufLock = Any()
        val outBuf = ByteArrayOutputStream()
        val drainThread = Thread({
            runCatching {
                proc.inputStream.use { input ->
                    val chunk = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n <= 0) break
                        val allowed = minOf(n, MAX_OUTPUT_BYTES - total)
                        if (allowed > 0) {
                            synchronized(bufLock) {
                                outBuf.write(chunk, 0, allowed)
                            }
                            total += allowed
                        }
                    }
                }
            }
        }, "agy-cli-drain").apply {
            isDaemon = true
            start()
        }

        val finished = try {
            proc.waitFor(timeoutSeconds.toLong().coerceAtLeast(1L), TimeUnit.SECONDS)
        } catch (ie: InterruptedException) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
            Thread.currentThread().interrupt()
            throw ie
        }

        if (!finished) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
            drainThread.join(1_000L)
            val output = synchronized(bufLock) { outBuf.toString(Charsets.UTF_8.name()) }.trim()
            return 124 to output
        }

        drainThread.join(2_000L)
        val output = synchronized(bufLock) { outBuf.toString(Charsets.UTF_8.name()) }.trim()
        val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
        return exitCode to output
    }
}
