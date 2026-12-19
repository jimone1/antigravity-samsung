package com.antigravity.samsung.runtime

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks real uncaught startup crashes within a 10-second window after app start
 * and enters Safe Mode after repeated crashes without false positives from background wakes
 * or normal user swipe-away.
 */
object CrashGuard {
    private const val PREFS_NAME = "crash_guard_prefs"
    private const val KEY_CONSECUTIVE_CRASHES = "consecutive_crashes"
    private const val KEY_SAFE_MODE = "safe_mode"
    private const val CRASH_THRESHOLD = 2
    private const val STARTUP_WINDOW_MS = 10_000L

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

        if (!handlerInstalled) {
            handlerInstalled = true
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val elapsed = SystemClock.elapsedRealtime() - startupTimeMs
                    if (elapsed in 0L..STARTUP_WINDOW_MS) {
                        synchronized(this@CrashGuard) {
                            val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            val next = p.getInt(KEY_CONSECUTIVE_CRASHES, 0) + 1
                            val enterSafe = p.getBoolean(KEY_SAFE_MODE, false) || next >= CRASH_THRESHOLD
                            p.edit()
                                .putInt(KEY_CONSECUTIVE_CRASHES, next)
                                .putBoolean(KEY_SAFE_MODE, enterSafe)
                                .commit()
                        }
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
}
