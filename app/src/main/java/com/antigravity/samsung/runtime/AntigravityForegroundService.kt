package com.antigravity.samsung.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.antigravity.samsung.R
import com.antigravity.samsung.ui.MainActivity

class AntigravityForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val statusText = intent?.getStringExtra(EXTRA_STATUS)
            ?: "Antigravity 本地代理与 MCP 桥接运行中"

        // Always satisfy Android's startForegroundService() contract before inspecting stop actions.
        try {
            startForeground(NOTIFICATION_ID, buildNotification(this, statusText))
        } catch (t: Throwable) {
            synchronized(stateLock) {
                running = false
                startRequested = false
                pendingStop = false
            }
            DiagnosticLog.log("Service", "startForeground failed: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        val isStopAction = intent?.action == ACTION_STOP
        val shouldStopSession = isStopAction && intent?.getBooleanExtra(EXTRA_STOP_SESSION, false) == true
        val shouldStopNow = synchronized(stateLock) {
            if (isStopAction || pendingStop) {
                running = false
                startRequested = false
                pendingStop = false
                true
            } else {
                running = true
                startRequested = false
                false
            }
        }

        if (shouldStopNow) {
            if (shouldStopSession) {
                AgyRuntimeManager.stopSession()
            }
            stopForegroundSafely()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagnosticLog.log("Service", "Foreground service timeout (fgsType=$fgsType), stopping session")
        synchronized(stateLock) {
            running = false
            startRequested = false
            pendingStop = false
        }
        AgyRuntimeManager.stopSession()
        stopForegroundSafely()
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int) {
        DiagnosticLog.log("Service", "Foreground service timeout, stopping session")
        synchronized(stateLock) {
            running = false
            startRequested = false
            pendingStop = false
        }
        AgyRuntimeManager.stopSession()
        stopForegroundSafely()
        stopSelf(startId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            running = false
            startRequested = false
            pendingStop = false
        }
        super.onDestroy()
    }

    private fun stopForegroundSafely() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    companion object {
        private const val CHANNEL_ID = "antigravity_runtime_channel"
        private const val NOTIFICATION_ID = 4201
        private const val ACTION_STOP = "com.antigravity.samsung.ACTION_STOP"
        private const val EXTRA_STATUS = "extra_status"
        private const val EXTRA_STOP_SESSION = "extra_stop_session"

        private val stateLock = Any()

        @Volatile
        private var running = false

        @Volatile
        private var startRequested = false

        @Volatile
        private var pendingStop = false

        fun startOrUpdate(context: Context, statusText: String) {
            val alreadyRunning = synchronized(stateLock) {
                pendingStop = false
                if (running) {
                    true
                } else {
                    startRequested = true
                    false
                }
            }
            if (alreadyRunning) {
                updateNotification(context, statusText)
                return
            }
            val intent = Intent(context, AntigravityForegroundService::class.java).apply {
                putExtra(EXTRA_STATUS, statusText)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                synchronized(stateLock) {
                    startRequested = false
                }
                DiagnosticLog.log("Service", "Foreground service start skipped: ${it.message}")
            }
        }

        fun updateNotification(context: Context, statusText: String) {
            if (!running) return
            runCatching {
                createChannel(context)
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, buildNotification(context, statusText))
            }.onFailure {
                DiagnosticLog.log("Service", "Notification update skipped: ${it.message}")
            }
        }

        fun stop(context: Context) {
            val shouldSendStopIntent = synchronized(stateLock) {
                if (!running && !startRequested) {
                    return
                }
                pendingStop = true
                val wasRunning = running
                running = false
                wasRunning
            }
            if (shouldSendStopIntent) {
                val stopIntent = Intent(context, AntigravityForegroundService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_STOP_SESSION, false)
                }
                runCatching {
                    context.startService(stopIntent)
                }.onFailure {
                    runCatching {
                        context.stopService(Intent(context, AntigravityForegroundService::class.java))
                    }
                }
            }
        }

        private fun buildNotification(context: Context, statusText: String): Notification {
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = PendingIntent.getService(
                context,
                1,
                Intent(context, AntigravityForegroundService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_STOP_SESSION, true)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_agy)
                .setContentTitle("Antigravity for Samsung")
                .setContentText(statusText)
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(openIntent)
                .addAction(0, "停止会话", stopIntent)
                .build()
        }

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Antigravity 运行时保活",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "保持三星手机本地 Antigravity 进程与 Shizuku MCP 桥接在线"
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
