package com.antigravity.samsung.shizuku

import android.os.Process
import androidx.annotation.Keep
import com.antigravity.samsung.runtime.ShellExecutionResult
import com.antigravity.samsung.runtime.ShellRunner
import org.json.JSONObject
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
        // Keep UTF-16 Binder reply well below Android's 1 MB transaction buffer even when JSON-escaped.
        private const val MAX_JSON_CHARS = 240_000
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
