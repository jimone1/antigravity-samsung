package com.antigravity.samsung.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Manages the interactive `agy login --no-browser` process lifecycle without leaking or
 * clobbering state across repeated login attempts or cancellations.
 */
class OAuthFlow {
    private val lock = Any()

    private val _state = MutableStateFlow<OAuthLoginState>(OAuthLoginState.Idle)
    val state: StateFlow<OAuthLoginState> = _state.asStateFlow()

    @Volatile
    private var oauthProcess: Process? = null

    @Volatile
    private var oauthStdin: BufferedWriter? = null

    @Volatile
    private var activeJob: Job? = null

    fun start(
        scope: CoroutineScope,
        binary: File,
        cwd: File,
        env: Map<String, String>,
        onSignedIn: suspend () -> Unit
    ) {
        cancelInternal(resetState = false)
        _state.value = OAuthLoginState.Launching

        if (!binary.exists()) {
            _state.value = OAuthLoginState.Failed("未找到 libagy.so")
            return
        }

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var proc: Process? = null
            var stdin: BufferedWriter? = null
            val thisJob = coroutineContext[Job]
            try {
                val pb = ProcessBuilder(binary.absolutePath, "login", "--no-browser")
                pb.directory(cwd)
                pb.environment().putAll(env)
                pb.redirectErrorStream(true)
                val started = pb.start()
                val writer = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
                proc = started
                stdin = writer

                val accepted = synchronized(lock) {
                    if (activeJob !== thisJob) {
                        false
                    } else {
                        oauthProcess = started
                        oauthStdin = writer
                        true
                    }
                }
                if (!accepted) {
                    runCatching { started.destroyForcibly() }
                    runCatching { writer.close() }
                    return@launch
                }

                val logSb = StringBuilder()
                var lastUrl: String? = null
                BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (oauthProcess !== started) break
                        val sanitized = sanitizeLogLine(line)
                        if (sanitized.isNotEmpty()) {
                            DiagnosticLog.log("OAuth", sanitized)
                        }
                        if (logSb.length < 4000) {
                            logSb.appendLine(line)
                        }
                        val url = StreamJsonParser.extractFirstHttpsUrl(line)
                        if (url != null) {
                            lastUrl = url
                            _state.value = OAuthLoginState.WaitingForCode(authUrl = url)
                        } else if (
                            _state.value is OAuthLoginState.Verifying &&
                            lastUrl != null &&
                            line.isNotBlank()
                        ) {
                            // If CLI re-prompts or prints an error after code submission, unlock UI for retry.
                            _state.value = OAuthLoginState.WaitingForCode(authUrl = lastUrl)
                        }
                    }
                }

                val exit = started.waitFor()
                val isCurrent = synchronized(lock) {
                    if (oauthProcess === started) {
                        oauthProcess = null
                        oauthStdin = null
                        if (activeJob === thisJob) activeJob = null
                        true
                    } else {
                        false
                    }
                }
                if (!isCurrent) return@launch

                if (exit == 0) {
                    _state.value = OAuthLoginState.Success("Google Antigravity 账号登录成功！")
                    onSignedIn()
                } else {
                    val fullText = logSb.toString().trim()
                    _state.value = OAuthLoginState.Failed(
                        "登录未完成 (exit=$exit):\n${fullText.takeLast(600)}"
                    )
                }
            } catch (ce: CancellationException) {
                cleanupProcessIfOwned(proc, stdin, thisJob)
                throw ce
            } catch (t: Throwable) {
                val isCurrent = cleanupProcessIfOwned(proc, stdin, thisJob)
                if (isCurrent) {
                    DiagnosticLog.log("OAuth", "Error: ${t.message}")
                    _state.value = OAuthLoginState.Failed("启动登录失败: ${t.message}")
                }
            }
        }

        synchronized(lock) {
            activeJob = job
        }
        job.start()
    }

    fun submitCode(scope: CoroutineScope, code: String) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val (proc, writer) = synchronized(lock) { oauthProcess to oauthStdin }
            if (proc == null || !proc.isAlive || writer == null) {
                _state.value = OAuthLoginState.Failed("登录进程已结束，请重新生成登录链接。")
                return@launch
            }
            try {
                _state.value = OAuthLoginState.Verifying
                writer.write(trimmed)
                writer.newLine()
                writer.flush()
                DiagnosticLog.log("OAuth", "Submitted authorization code (${trimmed.length} chars)")
            } catch (t: Throwable) {
                val isCurrent = synchronized(lock) { oauthProcess === proc }
                if (isCurrent) {
                    _state.value = OAuthLoginState.Failed("提交授权码失败: ${t.message}")
                }
            }
        }
    }

    fun cancel() {
        cancelInternal(resetState = true)
    }

    private fun cancelInternal(resetState: Boolean) {
        val proc: Process?
        val stdin: BufferedWriter?
        val job: Job?
        synchronized(lock) {
            proc = oauthProcess
            stdin = oauthStdin
            job = activeJob
            oauthProcess = null
            oauthStdin = null
            activeJob = null
        }
        job?.cancel()
        runCatching { proc?.destroyForcibly() }
        runCatching { stdin?.close() }
        if (resetState) {
            _state.value = OAuthLoginState.Idle
        }
    }

    private fun cleanupProcessIfOwned(proc: Process?, stdin: BufferedWriter?, thisJob: Job?): Boolean {
        val isCurrent = synchronized(lock) {
            when {
                proc != null && oauthProcess === proc -> {
                    oauthProcess = null
                    oauthStdin = null
                    if (activeJob === thisJob) activeJob = null
                    true
                }
                proc == null && activeJob === thisJob -> {
                    activeJob = null
                    true
                }
                else -> false
            }
        }
        runCatching { proc?.destroyForcibly() }
        runCatching { stdin?.close() }
        return isCurrent
    }

    private fun sanitizeLogLine(line: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return ""
        val url = StreamJsonParser.extractFirstHttpsUrl(trimmed)
        if (url != null) {
            return "OAuth URL received (${url.substringBefore('?')})"
        }
        return trimmed.take(160)
    }
}
