package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.KiwaSyncApplication
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground Service keeping active `rclone serve` HTTP/WebDAV servers alive in background
 * with a persistent notification and an explicit «Detener todos» action.
 *
 * Uses `START_NOT_STICKY` so Android never restarts unmonitored network listeners after
 * force-stop or credential wipe. Uses `dataSync` foreground service type matching the
 * existing manifest permission (no extra dangerous permissions).
 */
class LocalServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                val app = application as? KiwaSyncApplication
                serviceScope.launch {
                    app?.container?.localServerManager?.stopAllServers()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_SERVICE -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 1) ?: 1
                val summary = intent?.getStringExtra(EXTRA_SUMMARY_TEXT)
                if (activeCount <= 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                val notification = buildNotification(this, activeCount, summary)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "kiwasync_local_servers"
        const val NOTIFICATION_ID = 4201
        const val ACTION_UPDATE = "com.example.kiwasync.action.SERVERS_UPDATE"
        const val ACTION_STOP_ALL = "com.example.kiwasync.action.SERVERS_STOP_ALL"
        const val ACTION_STOP_SERVICE = "com.example.kiwasync.action.SERVERS_STOP_SERVICE"
        const val EXTRA_ACTIVE_COUNT = "extra_active_count"
        const val EXTRA_SUMMARY_TEXT = "extra_summary_text"

        fun syncForegroundState(
            context: Context,
            activeCount: Int,
            summaryText: String?,
        ) {
            if (activeCount <= 0) {
                runCatching {
                    val stopIntent = Intent(context, LocalServerService::class.java).apply {
                        action = ACTION_STOP_SERVICE
                    }
                    context.stopService(stopIntent)
                }
                return
            }

            val intent = Intent(context, LocalServerService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_ACTIVE_COUNT, activeCount)
                putExtra(EXTRA_SUMMARY_TEXT, summaryText)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.local_servers_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.local_servers_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            activeCount: Int,
            summaryText: String?,
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_ROUTE, com.example.navigation.KiwaRoutes.SERVERS)
            }
            val openPending = PendingIntent.getActivity(
                context,
                100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val stopIntent = Intent(context, LocalServerService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            val stopPending = PendingIntent.getService(
                context,
                101,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val title = if (activeCount == 1) {
                "1 servidor local activo"
            } else {
                "$activeCount servidores locales activos"
            }
            val text = summaryText?.takeIf { it.isNotBlank() }
                ?: "Compartiendo remotos con rclone serve"

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .addAction(
                    android.R.drawable.ic_media_pause,
                    "Detener todos",
                    stopPending,
                )
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }
    }
}
