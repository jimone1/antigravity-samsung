package com.antigravity.samsung.runtime

import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

data class ShellExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val durationMs: Long,
    val uid: Int
) {
    companion object {
        fun failure(message: String, uid: Int = -1): ShellExecutionResult =
            ShellExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = message,
                timedOut = false,
                durationMs = 0L,
                uid = uid
            )
    }
}

/**
 * Shared safe shell runner used by both [com.antigravity.samsung.shizuku.ShellUserService]
 * and [com.antigravity.samsung.mcp.SamsungToolExecutor].
 */
object ShellRunner {
    private const val MAX_TIMEOUT_SECONDS = 300
    private const val TRUNCATION_MARKER = "\n...[truncated]"

    private val shellPath: String by lazy {
        if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
    }

    private val setsidPath: String? by lazy {
        listOf("/system/bin/setsid", "/usr/bin/setsid", "/bin/setsid")
            .firstOrNull { File(it).canExecute() }
    }

    fun run(
        command: String,
        cwd: String? = null,
        timeoutSeconds: Int = 30,
        maxStdoutBytes: Int = 96 * 1024,
        maxStderrBytes: Int = 32 * 1024
    ): ShellExecutionResult {
        val currentUid = runCatching { Process.myUid() }.getOrDefault(-1)
        val cmd = command.trim()
        if (cmd.isEmpty()) {
            return ShellExecutionResult(
                exitCode = 1,
                stdout = "",
                stderr = "Empty command",
                timedOut = false,
                durationMs = 0L,
                uid = currentUid
            )
        }

        val safeTimeout = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        val safeMaxStdout = maxStdoutBytes.coerceAtLeast(0)
        val safeMaxStderr = maxStderrBytes.coerceAtLeast(0)
        val startedAt = System.currentTimeMillis()

        val setsid = setsidPath
        val argv = if (setsid != null) {
            listOf(setsid, shellPath, "-c", cmd)
        } else {
            listOf(shellPath, "-c", cmd)
        }

        var proc: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder(argv)
            if (!cwd.isNullOrBlank()) {
                val dir = File(cwd)
                if (dir.exists() && dir.isDirectory) {
                    pb.directory(dir)
                }
            }
            val env = pb.environment()
            if (env["PATH"].isNullOrBlank()) {
                env["PATH"] = "/system/bin:/system/xbin:/vendor/bin:/product/bin"
            }

            val started = pb.start()
            proc = started
            // Close stdin immediately so interactive commands like `cat` or `read` never hang.
            runCatching { started.outputStream.close() }

            val pid = extractPid(started)
            val stdoutHolder = ByteArrayOutputStream()
            val stderrHolder = ByteArrayOutputStream()
            var stdoutTruncated = false
            var stderrTruncated = false

            val tOut = Thread({
                stdoutTruncated = drainCapped(started.inputStream, stdoutHolder, safeMaxStdout)
            }, "shell-stdout").apply {
                isDaemon = true
                start()
            }

            val tErr = Thread({
                stderrTruncated = drainCapped(started.errorStream, stderrHolder, safeMaxStderr)
            }, "shell-stderr").apply {
                isDaemon = true
                start()
            }

            val finished = started.waitFor(safeTimeout.toLong(), TimeUnit.SECONDS)
            val timedOut = !finished
            if (timedOut) {
                terminateProcessTree(started, pid, usedSetsid = setsid != null)
            }

            tOut.join(1500)
            tErr.join(1500)
            runCatching { started.inputStream.close() }
            runCatching { started.errorStream.close() }

            val exitCode = if (timedOut) {
                124
            } else {
                runCatching { started.exitValue() }.getOrDefault(-1)
            }
            var outText = stdoutHolder.toString(Charsets.UTF_8.name())
            var errText = stderrHolder.toString(Charsets.UTF_8.name())
            if (stdoutTruncated) outText += TRUNCATION_MARKER
            if (stderrTruncated) errText += TRUNCATION_MARKER

            ShellExecutionResult(
                exitCode = exitCode,
                stdout = outText,
                stderr = errText,
                timedOut = timedOut,
                durationMs = System.currentTimeMillis() - startedAt,
                uid = currentUid
            )
        } catch (ie: InterruptedException) {
            proc?.let { terminateProcessTree(it, extractPid(it), usedSetsid = setsid != null) }
            Thread.currentThread().interrupt()
            ShellExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "Interrupted",
                timedOut = false,
                durationMs = System.currentTimeMillis() - startedAt,
                uid = currentUid
            )
        } catch (t: Throwable) {
            proc?.let { terminateProcessTree(it, extractPid(it), usedSetsid = setsid != null) }
            ShellExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "${t.javaClass.simpleName}: ${t.message}",
                timedOut = false,
                durationMs = System.currentTimeMillis() - startedAt,
                uid = currentUid
            )
        }
    }

    private fun terminateProcessTree(proc: java.lang.Process, pid: Long?, usedSetsid: Boolean) {
        if (usedSetsid && pid != null && pid > 0L) {
            sendGroupSignal(pid, "TERM")
        }
        runCatching { proc.destroy() }
        val exited = runCatching { proc.waitFor(1500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!exited) {
            if (usedSetsid && pid != null && pid > 0L) {
                sendGroupSignal(pid, "KILL")
            }
            runCatching { proc.destroyForcibly() }
            runCatching { proc.waitFor(500, TimeUnit.MILLISECONDS) }
        }
    }

    private fun sendGroupSignal(pid: Long, signal: String) {
        runCatching {
            val killer = ProcessBuilder(
                shellPath,
                "-c",
                "kill -$signal -- -$pid 2>/dev/null || kill -$signal -$pid 2>/dev/null"
            ).start()
            runCatching { killer.outputStream.close() }
            killer.waitFor(1, TimeUnit.SECONDS)
            if (killer.isAlive) killer.destroyForcibly()
        }
    }

    private fun extractPid(proc: java.lang.Process): Long? {
        runCatching {
            val method = java.lang.Process::class.java.getMethod("pid")
            val value = method.invoke(proc) as? Long
            if (value != null && value > 0L) return value
        }
        var cls: Class<*>? = proc.javaClass
        while (cls != null) {
            try {
                val field = cls.getDeclaredField("pid")
                field.isAccessible = true
                val value = (field.get(proc) as? Number)?.toLong()
                if (value != null && value > 0L) return value
            } catch (_: Throwable) {
                // Keep walking class hierarchy.
            }
            cls = cls.superclass
        }
        return null
    }

    private fun drainCapped(input: InputStream, out: ByteArrayOutputStream, maxBytes: Int): Boolean {
        val buf = ByteArray(8192)
        var total = 0
        var truncated = false
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val remaining = maxBytes - total
                if (remaining > 0) {
                    val toWrite = minOf(n, remaining)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                    if (n > remaining) truncated = true
                } else {
                    truncated = true
                }
            }
        } catch (_: Throwable) {
            // Stream closed on process termination.
        }
        return truncated
    }
}
