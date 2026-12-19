package com.antigravity.samsung.runtime

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads strictly redacted diagnostic reports as private GitHub Issues
 * to the user's configured PRIVATE telemetry repository.
 * Enforces a mandatory pre-flight privacy gate (`private == true`) and auto-report rate limits.
 */
class TelemetryReporter(
    context: Context,
    private val prefs: AppPreferences,
    private val snapshotProvider: () -> String
) {
    private val appContext = context.applicationContext
    private val ratePrefs = appContext.getSharedPreferences(RATE_PREFS_NAME, Context.MODE_PRIVATE)
    private val sendMutex = Mutex()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _lastStatus = MutableStateFlow("")
    val lastStatus: StateFlow<String> = _lastStatus.asStateFlow()

    suspend fun sendReport(
        reason: String,
        triggerEvent: HealthEvent? = null,
        isAuto: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        sendMutex.withLock {
            val pat = prefs.githubPat.trim()
            if (pat.isEmpty()) {
                val msg = "未配置 GitHub PAT。请在设置中填入对私有诊断仓库具有 Issues: Read & Write 权限的 Token。"
                if (!isAuto) _lastStatus.value = msg
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val repo = prefs.telemetryRepo
            if (!AppPreferences.isValidGithubRepo(repo)) {
                val msg = "无效的诊断仓库格式：$repo"
                if (!isAuto) _lastStatus.value = msg
                return@withLock Result.failure(IllegalArgumentException(msg))
            }

            val nowMs = System.currentTimeMillis()
            if (isAuto) {
                val rateError = checkAutoRateLimit(triggerEvent?.fingerprint, nowMs)
                if (rateError != null) {
                    return@withLock Result.failure(IllegalStateException(rateError))
                }
            }

            _isSending.value = true
            try {
                // MANDATORY PRIVACY GATE: Verify target repository is private before uploading any diagnostics.
                val (repoCode, repoBody) = httpGet("https://api.github.com/repos/$repo", pat)
                if (!isSafePrivateRepoResponse(repoCode, repoBody)) {
                    val msg = if (repoCode == 200) {
                        "安全拦截：目标仓库 $repo 不是私有仓库，已拒绝上传诊断日志"
                    } else {
                        "安全拦截：无法确认目标仓库 $repo 为私有仓库 (HTTP $repoCode)，已拒绝上传诊断日志"
                    }
                    _lastStatus.value = msg
                    return@withLock Result.failure(SecurityException(msg))
                }

                val prefix = if (isAuto) "[Auto]" else "[Manual]"
                val codeLabel = triggerEvent?.code ?: "DIAG"
                val safeTitle = LogRedactor.redact("$prefix $codeLabel: ${reason.trim().ifEmpty { "App diagnostics" }}")
                    .replace(MULTI_SPACE_REGEX, " ")
                    .trim()
                    .take(MAX_TITLE_CHARS)

                val rawBody = buildString {
                    appendLine("## Report Metadata")
                    appendLine("- **Mode**: ${if (isAuto) "Auto (High-Severity)" else "Manual"}")
                    appendLine("- **Reason**: ${reason.trim().ifEmpty { "User requested diagnostics report" }}")
                    if (triggerEvent != null) {
                        appendLine("- **Trigger Event**: `[${triggerEvent.severity.name}] ${triggerEvent.code}` (x${triggerEvent.occurrences})")
                        appendLine("- **Trigger Title**: ${triggerEvent.title}")
                        if (triggerEvent.detail.isNotBlank()) {
                            appendLine("- **Trigger Detail**:")
                            appendLine("```text")
                            appendLine(triggerEvent.detail.take(1500))
                            appendLine("```")
                        }
                    }
                    appendLine()
                    appendLine(snapshotProvider())
                }
                val safeBody = LogRedactor.redact(rawBody).take(MAX_BODY_CHARS)

                val payload = JSONObject()
                    .put("title", safeTitle)
                    .put("body", safeBody)
                    .toString()

                val (issueCode, issueBody) = httpPostJson(
                    endpoint = "https://api.github.com/repos/$repo/issues",
                    pat = pat,
                    jsonBody = payload
                )
                if (issueCode !in 200..299) {
                    val errDetail = LogRedactor.redact(issueBody).take(220)
                    val msg = "上传诊断 Issue 失败 (HTTP $issueCode): $errDetail"
                    _lastStatus.value = msg
                    return@withLock Result.failure(IllegalStateException(msg))
                }

                val issueUrl = runCatching {
                    val obj = JSONObject(issueBody)
                    if (!obj.has("html_url") || obj.isNull("html_url")) "" else obj.optString("html_url", "")
                }.getOrDefault("").ifBlank { "https://github.com/$repo/issues" }

                if (isAuto) {
                    recordAutoReportSent(triggerEvent?.fingerprint, nowMs)
                }

                _lastStatus.value = "已上传私密诊断报告: $issueUrl"
                Result.success(issueUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = "上传诊断报告异常: ${t.javaClass.simpleName}: ${LogRedactor.redact(t.message.orEmpty())}"
                _lastStatus.value = msg
                Result.failure(t)
            } finally {
                _isSending.value = false
            }
        }
    }

    private fun checkAutoRateLimit(fingerprint: String?, nowMs: Long): String? {
        val dailyTimestamps = loadRecentDailyTimestamps(nowMs)
        if (dailyTimestamps.size >= AUTO_DAILY_LIMIT) {
            return "Auto telemetry daily limit reached ($AUTO_DAILY_LIMIT per 24h)"
        }
        if (!fingerprint.isNullOrBlank()) {
            val fpMap = loadFingerprintMap(nowMs)
            val lastSent = fpMap[fingerprint]
            if (lastSent != null && (nowMs - lastSent) in 0L until AUTO_FINGERPRINT_COOLDOWN_MS) {
                return "Auto telemetry cooldown active for $fingerprint"
            }
        }
        return null
    }

    private fun recordAutoReportSent(fingerprint: String?, nowMs: Long) {
        val daily = loadRecentDailyTimestamps(nowMs).toMutableList()
        daily.add(nowMs)
        val dailyArr = JSONArray()
        for (ts in daily.takeLast(AUTO_DAILY_LIMIT * 2)) {
            dailyArr.put(ts)
        }

        val fpMap = loadFingerprintMap(nowMs).toMutableMap()
        if (!fingerprint.isNullOrBlank()) {
            fpMap[fingerprint] = nowMs
        }
        val fpObj = JSONObject()
        for ((k, v) in fpMap) {
            fpObj.put(k, v)
        }

        ratePrefs.edit()
            .putString(KEY_DAILY_TIMESTAMPS, dailyArr.toString())
            .putString(KEY_FINGERPRINT_TIMESTAMPS, fpObj.toString())
            .apply()
    }

    private fun loadRecentDailyTimestamps(nowMs: Long): List<Long> {
        val raw = ratePrefs.getString(KEY_DAILY_TIMESTAMPS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val ts = arr.optLong(i, -1L)
                    if (ts > 0L && (nowMs - ts) in 0L until AUTO_DAILY_WINDOW_MS) {
                        add(ts)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun loadFingerprintMap(nowMs: Long): Map<String, Long> {
        val raw = ratePrefs.getString(KEY_FINGERPRINT_TIMESTAMPS, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = linkedMapOf<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val ts = obj.optLong(key, -1L)
                if (ts > 0L && (nowMs - ts) in 0L until AUTO_FINGERPRINT_COOLDOWN_MS) {
                    map[key] = ts
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun httpGet(endpoint: String, pat: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $pat")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = readCappedText(stream, MAX_HTTP_RESPONSE_BYTES)
            code to body
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPostJson(endpoint: String, pat: String, jsonBody: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $pat")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = readCappedText(stream, MAX_HTTP_RESPONSE_BYTES)
            code to body
        } finally {
            conn?.disconnect()
        }
    }

    private fun readCappedText(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    companion object {
        private const val RATE_PREFS_NAME = "telemetry_reporter_prefs"
        private const val KEY_DAILY_TIMESTAMPS = "auto_daily_timestamps"
        private const val KEY_FINGERPRINT_TIMESTAMPS = "auto_fp_timestamps"
        private const val AUTO_FINGERPRINT_COOLDOWN_MS = 60L * 60L * 1000L
        private const val AUTO_DAILY_WINDOW_MS = 24L * 60L * 60L * 1000L
        private const val AUTO_DAILY_LIMIT = 5
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_HTTP_RESPONSE_BYTES = 256 * 1024
        private const val MAX_TITLE_CHARS = 120
        private const val MAX_BODY_CHARS = 60_000
        private const val USER_AGENT = "AntigravitySamsung/TelemetryReporter"
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun isSafePrivateRepoResponse(statusCode: Int, body: String): Boolean {
            if (statusCode != 200) return false
            return runCatching {
                val obj = JSONObject(body)
                obj.opt("private") == true
            }.getOrDefault(false)
        }
    }
}
