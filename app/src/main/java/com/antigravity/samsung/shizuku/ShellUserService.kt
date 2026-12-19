package com.antigravity.samsung.shizuku

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import com.antigravity.samsung.runtime.ShellExecutionResult
import com.antigravity.samsung.runtime.ShellRunner
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged process (typically uid=2000 ADB shell or uid=0 root).
 * Invoked via Binder IPC from [ShizukuBridge].
 */
@Keep
class ShellUserService : IShellUserService.Stub() {

    companion object {
        private const val MAX_STDOUT_BYTES = 80 * 1024
        private const val MAX_STDERR_BYTES = 24 * 1024
        private const val MAX_TIMEOUT_SECONDS = 180
        private const val INSTALL_TIMEOUT_SECONDS = 120L
        private const val MAX_APK_BYTES = 200L * 1024L * 1024L
        // Keep UTF-16 Binder reply well below Android's 1 MB transaction buffer even when JSON-escaped.
        private const val MAX_JSON_CHARS = 240_000
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val SESSION_ID_REGEX = Regex("\\[(\\d+)\\]")
    }

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun execJson(command: String?, cwd: String?, timeoutSeconds: Int): String {
        val cmd = command.orEmpty().trim()
        val safeTimeout = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        val result = try {
            ShellRunner.run(
                command = cmd,
                cwd = cwd,
                timeoutSeconds = safeTimeout,
                maxStdoutBytes = MAX_STDOUT_BYTES,
                maxStderrBytes = MAX_STDERR_BYTES
            )
        } catch (t: Throwable) {
            ShellExecutionResult.failure("${t.javaClass.simpleName}: ${t.message}", Process.myUid())
        }
        return toResultJson(result)
    }

    override fun installApkFromFd(
        apkFd: ParcelFileDescriptor?,
        apkSize: Long,
        expectedSha256: String?,
        allowDowngrade: Boolean
    ): String {
        val uid = Process.myUid()
        if (apkFd == null) {
            return toResultJson(ShellExecutionResult.failure("Missing APK ParcelFileDescriptor", uid))
        }
        if (apkSize !in 1L..MAX_APK_BYTES) {
            runCatching { apkFd.close() }
            return toResultJson(
                ShellExecutionResult.failure("Invalid APK size: $apkSize bytes (allowed 1..$MAX_APK_BYTES)", uid)
            )
        }
        val normalizedExpected = expectedSha256.orEmpty().trim().lowercase(Locale.US)
        if (!SHA256_HEX_REGEX.matches(normalizedExpected)) {
            runCatching { apkFd.close() }
            return toResultJson(
                ShellExecutionResult.failure("Missing or invalid 64-hex expectedSha256", uid)
            )
        }

        val startedAt = System.currentTimeMillis()
        val pmBin = if (File("/system/bin/pm").exists()) "/system/bin/pm" else "pm"

        // Step 1: Create staged pm install session.
        val createArgs = buildList {
            add("install-create")
            add("-r")
            if (allowDowngrade) add("-d")
            add("-S")
            add(apkSize.toString())
        }
        val createRes = runPmCommand(pmBin, createArgs, timeoutSeconds = 30L, uid = uid)
        val sessionId = SESSION_ID_REGEX.find("${createRes.stdout}\n${createRes.stderr}")
            ?.groupValues?.getOrNull(1)
        if (createRes.exitCode != 0 || sessionId.isNullOrBlank()) {
            runCatching { apkFd.close() }
            val detail = createRes.stderr.ifBlank { createRes.stdout }.ifBlank { "exit=${createRes.exitCode}" }
            return toResultJson(
                ShellExecutionResult.failure("pm install-create failed: $detail", uid)
            )
        }

        // Step 2: Stream APK bytes into pm install-write while computing SHA-256 on the exact bytes written.
        var proc: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder(pmBin, "install-write", "-S", apkSize.toString(), sessionId, "base.apk", "-")
            val env = pb.environment()
            if (env["PATH"].isNullOrBlank()) {
                env["PATH"] = "/system/bin:/system/xbin:/vendor/bin:/product/bin"
            }

            val started = pb.start()
            proc = started

            val stdoutHolder = ByteArrayOutputStream()
            val stderrHolder = ByteArrayOutputStream()
            var stdoutTruncated = false
            var stderrTruncated = false
            val streamError = AtomicReference<Throwable?>(null)
            val computedSha = AtomicReference<String?>(null)
            val bytesWritten = AtomicLong(0L)

            val tOut = Thread({
                stdoutTruncated = drainCapped(started.inputStream, stdoutHolder, MAX_STDOUT_BYTES)
            }, "pm-write-stdout").apply {
                isDaemon = true
                start()
            }

            val tErr = Thread({
                stderrTruncated = drainCapped(started.errorStream, stderrHolder, MAX_STDERR_BYTES)
            }, "pm-write-stderr").apply {
                isDaemon = true
                start()
            }

            // tIn exclusively owns apkFd via AutoCloseInputStream (do not close apkFd from timeout thread).
            val tIn = Thread({
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    ParcelFileDescriptor.AutoCloseInputStream(apkFd).use { input ->
                        started.outputStream.use { output ->
                            val buf = ByteArray(16 * 1024)
                            var remaining = apkSize
                            while (remaining > 0L) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n <= 0) break
                                digest.update(buf, 0, n)
                                output.write(buf, 0, n)
                                total += n.toLong()
                                remaining -= n.toLong()
                            }
                            output.flush()
                        }
                    }
                    bytesWritten.set(total)
                    computedSha.set(digest.digest().joinToString("") { "%02x".format(Locale.US, it) })
                } catch (t: Throwable) {
                    streamError.set(t)
                    runCatching { started.outputStream.close() }
                }
            }, "pm-write-stdin").apply {
                isDaemon = true
                start()
            }

            val finished = started.waitFor(INSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val timedOut = !finished
            if (timedOut) {
                runCatching { started.destroy() }
                if (!runCatching { started.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) {
                    runCatching { started.destroyForcibly() }
                }
                // Closing outputStream unblocks tIn cleanly without closing apkFd from another thread.
                runCatching { started.outputStream.close() }
            }

            tIn.join(3000)
            tOut.join(2000)
            tErr.join(2000)
            runCatching { started.inputStream.close() }
            runCatching { started.errorStream.close() }

            val writeExit = if (timedOut) 124 else runCatching { started.exitValue() }.getOrDefault(-1)
            var outText = stdoutHolder.toString(Charsets.UTF_8.name())
            var errText = stderrHolder.toString(Charsets.UTF_8.name())
            if (stdoutTruncated) outText += "\n...[truncated]"
            if (stderrTruncated) errText += "\n...[truncated]"

            val actualSha = computedSha.get().orEmpty()
            val hashMatched = actualSha.length == 64 && MessageDigest.isEqual(
                actualSha.toByteArray(Charsets.US_ASCII),
                normalizedExpected.toByteArray(Charsets.US_ASCII)
            )
            val sizeMatched = bytesWritten.get() == apkSize
            val streamErr = streamError.get()

            // Step 3: Abandon session on any write, size, or SHA-256 failure; commit ONLY if verified.
            if (timedOut || writeExit != 0 || streamErr != null || !sizeMatched || !hashMatched) {
                runPmCommand(pmBin, listOf("install-abandon", sessionId), timeoutSeconds = 15L, uid = uid)
                val reason = when {
                    timedOut -> "pm install-write timed out (session $sessionId abandoned)"
                    streamErr != null -> "APK stream error: ${streamErr.message} (session $sessionId abandoned)"
                    !sizeMatched -> "APK byte count mismatch: wrote ${bytesWritten.get()} of $apkSize (session $sessionId abandoned)"
                    !hashMatched -> "SHA-256 mismatch while streaming APK (TOCTOU protection; session $sessionId abandoned)"
                    else -> "pm install-write failed (exit=$writeExit): ${errText.ifBlank { outText }}"
                }
                return toResultJson(
                    ShellExecutionResult(
                        exitCode = if (timedOut) 124 else -1,
                        stdout = outText,
                        stderr = reason,
                        timedOut = timedOut,
                        durationMs = System.currentTimeMillis() - startedAt,
                        uid = uid
                    )
                )
            }

            val commitRes = runPmCommand(pmBin, listOf("install-commit", sessionId), timeoutSeconds = 60L, uid = uid)
            if (commitRes.exitCode != 0) {
                runPmCommand(pmBin, listOf("install-abandon", sessionId), timeoutSeconds = 10L, uid = uid)
            }
            toResultJson(
                commitRes.copy(
                    durationMs = System.currentTimeMillis() - startedAt,
                    uid = uid
                )
            )
        } catch (t: Throwable) {
            runCatching { proc?.destroyForcibly() }
            runPmCommand(pmBin, listOf("install-abandon", sessionId), timeoutSeconds = 10L, uid = uid)
            toResultJson(ShellExecutionResult.failure("${t.javaClass.simpleName}: ${t.message}", uid))
        }
    }

    private fun runPmCommand(
        pmBin: String,
        args: List<String>,
        timeoutSeconds: Long,
        uid: Int
    ): ShellExecutionResult {
        val startedAt = System.currentTimeMillis()
        var proc: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder(listOf(pmBin) + args)
            val env = pb.environment()
            if (env["PATH"].isNullOrBlank()) {
                env["PATH"] = "/system/bin:/system/xbin:/vendor/bin:/product/bin"
            }
            val started = pb.start()
            proc = started
            runCatching { started.outputStream.close() }

            val stdoutHolder = ByteArrayOutputStream()
            val stderrHolder = ByteArrayOutputStream()
            val tOut = Thread({
                drainCapped(started.inputStream, stdoutHolder, MAX_STDOUT_BYTES)
            }, "pm-cmd-stdout").apply {
                isDaemon = true
                start()
            }
            val tErr = Thread({
                drainCapped(started.errorStream, stderrHolder, MAX_STDERR_BYTES)
            }, "pm-cmd-stderr").apply {
                isDaemon = true
                start()
            }

            val finished = started.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            val timedOut = !finished
            if (timedOut) {
                runCatching { started.destroy() }
                if (!runCatching { started.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) {
                    runCatching { started.destroyForcibly() }
                }
            }
            tOut.join(1500)
            tErr.join(1500)
            runCatching { started.inputStream.close() }
            runCatching { started.errorStream.close() }

            ShellExecutionResult(
                exitCode = if (timedOut) 124 else runCatching { started.exitValue() }.getOrDefault(-1),
                stdout = stdoutHolder.toString(Charsets.UTF_8.name()),
                stderr = stderrHolder.toString(Charsets.UTF_8.name()),
                timedOut = timedOut,
                durationMs = System.currentTimeMillis() - startedAt,
                uid = uid
            )
        } catch (t: Throwable) {
            runCatching { proc?.destroyForcibly() }
            ShellExecutionResult.failure("${t.javaClass.simpleName}: ${t.message}", uid)
        }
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

    private fun toResultJson(res: ShellExecutionResult): String {
        val raw = buildJson(res.exitCode, res.stdout, res.stderr, res.timedOut, res.durationMs, res.uid)
        if (raw.length <= MAX_JSON_CHARS) return raw

        // Guard against binary/control-character output expanding up to 6x during JSON escaping.
        val truncatedOut = res.stdout.take(MAX_STDOUT_BYTES / 2) + "\n...[truncated for Binder limit]"
        val truncatedErr = res.stderr.take(MAX_STDERR_BYTES / 2) +
            if (res.stderr.length > MAX_STDERR_BYTES / 2) "\n...[truncated for Binder limit]" else ""
        val smaller = buildJson(res.exitCode, truncatedOut, truncatedErr, res.timedOut, res.durationMs, res.uid)
        if (smaller.length <= MAX_JSON_CHARS) return smaller

        return buildJson(
            exitCode = res.exitCode,
            stdout = res.stdout.take(16 * 1024) + "\n...[truncated for Binder limit]",
            stderr = res.stderr.take(4 * 1024),
            timedOut = res.timedOut,
            durationMs = res.durationMs,
            uid = res.uid
        )
    }

    private fun buildJson(
        exitCode: Int,
        stdout: String,
        stderr: String,
        timedOut: Boolean,
        durationMs: Long,
        uid: Int
    ): String = JSONObject()
        .put("exitCode", exitCode)
        .put("stdout", stdout)
        .put("stderr", stderr)
        .put("timedOut", timedOut)
        .put("durationMs", durationMs)
        .put("uid", uid)
        .toString()
}
