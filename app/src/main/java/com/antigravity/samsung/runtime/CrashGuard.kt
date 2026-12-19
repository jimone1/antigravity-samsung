package com.antigravity.samsung.runtime

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks real uncaught startup crashes within a 10-second window after app start,
 * persists a redacted crash summary for HealthMonitor on next launch,
 * and enters Safe Mode after repeated startup crashes without false positives.
 */
object CrashGuard {
    private const val PREFS_NAME = "crash_guard_prefs"
    private const val KEY_CONSECUTIVE_CRASHES = "consecutive_crashes"
    private const val KEY_SAFE_MODE = "safe_mode"
    private const val KEY_LAST_CRASH_SUMMARY = "last_crash_summary"
    private const val CRASH_THRESHOLD = 2
    private const val STARTUP_WINDOW_MS = 10_000L
    private const val MAX_CRASH_SUMMARY_CHARS = 1500

    private val _isSafeMode = MutableStateFlow(false)
    val isSafeMode: StateFlow<Boolean> = _isSafeMode.asStateFlow()

    @Volatile
    private var startupTimeMs: Long = 0L

    @Volatile
    private var handlerInstalled: Boolean = false

    @Synchronized
    fun onAppStart(context: Context) {
        val appCtx = context.applicationContext
        startupTimeMs = SystemClock.elapsedRealtime()

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val consecutiveCrashes = prefs.getInt(KEY_CONSECUTIVE_CRASHES, 0)
        val safeMode = prefs.getBoolean(KEY_SAFE_MODE, false) || consecutiveCrashes >= CRASH_THRESHOLD

        if (safeMode && !prefs.getBoolean(KEY_SAFE_MODE, false)) {
            prefs.edit().putBoolean(KEY_SAFE_MODE, true).commit()
        }
        _isSafeMode.value = safeMode

        val lastCrashSummary = prefs.getString(KEY_LAST_CRASH_SUMMARY, null)?.trim().orEmpty()
        if (lastCrashSummary.isNotEmpty()) {
            prefs.edit().remove(KEY_LAST_CRASH_SUMMARY).commit()
            HealthMonitor.report(
                code = "UNCAUGHT_CRASH",
                severity = HealthSeverity.CRITICAL,
                title = "上次启动发生未捕获崩溃",
                detail = lastCrashSummary
            )
        }

        if (!handlerInstalled) {
            handlerInstalled = true
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val elapsed = SystemClock.elapsedRealtime() - startupTimeMs
                    val summary = buildRedactedCrashSummary(thread, throwable)
                    synchronized(this@CrashGuard) {
                        val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        val editor = p.edit().putString(KEY_LAST_CRASH_SUMMARY, summary)
                        if (elapsed in 0L..STARTUP_WINDOW_MS) {
                            val next = p.getInt(KEY_CONSECUTIVE_CRASHES, 0) + 1
                            val enterSafe = p.getBoolean(KEY_SAFE_MODE, false) || next >= CRASH_THRESHOLD
                            editor
                                .putInt(KEY_CONSECUTIVE_CRASHES, next)
                                .putBoolean(KEY_SAFE_MODE, enterSafe)
                        }
                        editor.commit()
                    }
                }
                prevHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    @Synchronized
    fun markHealthy(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_CONSECUTIVE_CRASHES, 0)
            .apply()
    }

    @Synchronized
    fun exitSafeMode(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_SAFE_MODE, false)
            .putInt(KEY_CONSECUTIVE_CRASHES, 0)
            .commit()

        _isSafeMode.value = false
    }

    private fun buildRedactedCrashSummary(thread: Thread, throwable: Throwable): String {
        val raw = buildString {
            append("Thread=").append(thread.name)
            append(" | ").append(throwable.javaClass.name)
            if (!throwable.message.isNullOrBlank()) {
                append(": ").append(throwable.message)
            }
            for (frame in throwable.stackTrace.take(15)) {
                append("\n  at ").append(frame.toString())
            }
            throwable.cause?.let { cause ->
                append("\nCaused by: ").append(cause.javaClass.name)
                if (!cause.message.isNullOrBlank()) {
                    append(": ").append(cause.message)
                }
                for (frame in cause.stackTrace.take(8)) {
                    append("\n  at ").append(frame.toString())
                }
            }
        }
        return LogRedactor.redact(raw).take(MAX_CRASH_SUMMARY_CHARS)
    }
}
