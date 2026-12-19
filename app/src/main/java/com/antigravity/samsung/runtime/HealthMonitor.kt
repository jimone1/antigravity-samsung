package com.antigravity.samsung.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.util.UUID

enum class HealthSeverity {
    INFO,
    WARN,
    ERROR,
    CRITICAL
}

data class HealthEvent(
    val id: String,
    val code: String,
    val severity: HealthSeverity,
    val title: String,
    val detail: String,
    val timestampMs: Long,
    val fingerprint: String,
    val occurrences: Int = 1,
    val lastNotifiedMs: Long = timestampMs
)

/**
 * Pure JVM-testable real-time health monitor with automatic log redaction,
 * 5-minute fixed-window fingerprint deduplication, banner state, and redacted diagnostic snapshot builder.
 */
object HealthMonitor {
    private const val MAX_EVENTS = 50
    private const val DEDUP_WINDOW_MS = 5 * 60 * 1000L
    private const val MAX_SNAPSHOT_EVENTS = 20
    private const val MAX_SNAPSHOT_LOG_LINES = 60

    private val lock = Any()

    private val _events = MutableStateFlow<List<HealthEvent>>(emptyList())
    val events: StateFlow<List<HealthEvent>> = _events.asStateFlow()

    private val _activeBanner = MutableStateFlow<HealthEvent?>(null)
    val activeBanner: StateFlow<HealthEvent?> = _activeBanner.asStateFlow()

    @Volatile
    var onHighSeverityEvent: ((HealthEvent) -> Unit)? = null

    fun report(
        code: String,
        severity: HealthSeverity,
        title: String,
        detail: String,
        nowMs: Long = System.currentTimeMillis()
    ): HealthEvent? {
        val cleanCode = code.trim().ifEmpty { "UNKNOWN" }
        val safeTitle = LogRedactor.redact(title).trim().take(200)
        val safeDetail = LogRedactor.redact(detail).trim().take(2000)
        val fingerprint = "$cleanCode:${severity.name}"

        var newlyEmittedHighSeverity: HealthEvent? = null
        val result: HealthEvent? = synchronized(lock) {
            val current = _events.value.toMutableList()
            val existingIdx = current.indexOfFirst { existing ->
                existing.fingerprint == fingerprint &&
                    (nowMs - existing.lastNotifiedMs) in 0L until DEDUP_WINDOW_MS
            }
            if (existingIdx >= 0) {
                val existing = current.removeAt(existingIdx)
                val updated = existing.copy(
                    title = safeTitle,
                    detail = safeDetail,
                    timestampMs = nowMs,
                    occurrences = existing.occurrences + 1,
                    lastNotifiedMs = existing.lastNotifiedMs
                )
                current.add(0, updated)
                _events.value = current.toList()
                if (_activeBanner.value?.fingerprint == fingerprint) {
                    _activeBanner.value = updated
                }
                null
            } else {
                val created = HealthEvent(
                    id = UUID.randomUUID().toString(),
                    code = cleanCode,
                    severity = severity,
                    title = safeTitle,
                    detail = safeDetail,
                    timestampMs = nowMs,
                    fingerprint = fingerprint,
                    occurrences = 1,
                    lastNotifiedMs = nowMs
                )
                current.add(0, created)
                if (current.size > MAX_EVENTS) {
                    current.subList(MAX_EVENTS, current.size).clear()
                }
                _events.value = current.toList()
                if (severity == HealthSeverity.ERROR || severity == HealthSeverity.CRITICAL) {
                    _activeBanner.value = created
                    newlyEmittedHighSeverity = created
                }
                created
            }
        }

        newlyEmittedHighSeverity?.let { event ->
            runCatching { onHighSeverityEvent?.invoke(event) }
        }
        return result
    }

    fun dismissBanner(eventId: String? = null) {
        synchronized(lock) {
            val current = _activeBanner.value ?: return
            if (eventId == null || current.id == eventId) {
                _activeBanner.value = null
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _events.value = emptyList()
            _activeBanner.value = null
        }
    }

    fun summaryText(): String {
        val current = _events.value
        if (current.isEmpty()) return "健康状态正常（0 条异常）"
        val latest = current.first()
        return "检测到 ${current.size} 条诊断事件，最新：[${latest.severity.name}] ${latest.title}"
    }

    fun buildRedactedSnapshot(
        appVersion: String,
        agyVersion: String,
        deviceSummary: String,
        shizukuStatus: String,
        mcpPort: Int,
        recentLogs: List<String>
    ): String {
        val currentEvents = _events.value.take(MAX_SNAPSHOT_EVENTS)
        val filteredLogs = recentLogs
            .filterNot { LogRedactor.isBenignAndroidInitLine(it) }
            .takeLast(MAX_SNAPSHOT_LOG_LINES)

        val rawMarkdown = buildString {
            appendLine("# Antigravity Samsung Diagnostics Snapshot")
            appendLine()
            appendLine("## Environment")
            appendLine("- **Generated**: ${Instant.now()}")
            appendLine("- **App Version**: $appVersion")
            appendLine("- **CLI Version**: $agyVersion")
            appendLine("- **Device**: $deviceSummary")
            appendLine("- **Shizuku**: $shizukuStatus")
            appendLine("- **MCP Local Port**: $mcpPort")
            appendLine("- **Summary**: ${summaryText()}")
            appendLine()
            appendLine("## Recent Health Events (${currentEvents.size})")
            if (currentEvents.isEmpty()) {
                appendLine("_No health events recorded._")
            } else {
                for (ev in currentEvents) {
                    val ts = Instant.ofEpochMilli(ev.timestampMs)
                    val countTag = if (ev.occurrences > 1) " (x${ev.occurrences})" else ""
                    appendLine("- **[${ev.severity.name}] `${ev.code}`**$countTag @ `$ts`: ${ev.title}")
                    if (ev.detail.isNotBlank()) {
                        appendLine("  - Detail: ${ev.detail.replace("\n", " | ").take(600)}")
                    }
                }
            }
            appendLine()
            appendLine("## Recent Internal Logs (${filteredLogs.size} lines)")
            if (filteredLogs.isEmpty()) {
                appendLine("_No recent logs._")
            } else {
                appendLine("```text")
                for (line in filteredLogs) {
                    appendLine(line)
                }
                appendLine("```")
            }
        }.trimEnd()

        return LogRedactor.redact(rawMarkdown)
    }
}
