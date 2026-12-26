package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class MulticastLockState(
    val isHeld: Boolean = false,
    val lastError: String? = null,
)

/**
 * Foreground Service keeping active `rclone serve` HTTP/WebDAV/DLNA servers alive in background
 * with a persistent notification and an explicit «Detener todos» action.
 *
 * Manages Android's `WifiManager.MulticastLock` ONLY while at least one DLNA server is active
 * (low battery impact for modest devices like Moto E32), always releasing it when DLNA stops
 * or the service is destroyed.
 *
 * Uses `START_NOT_STICKY` so Android never restarts unmonitored network listeners after
 * force-stop or credential wipe.
 */
class LocalServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var multicastLock: WifiManager.MulticastLock? = null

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
                    releaseMulticastLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_SERVICE -> {
                releaseMulticastLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 1) ?: 1
                val dlnaActiveCount = intent?.getIntExtra(EXTRA_DLNA_ACTIVE_COUNT, 0) ?: 0
                val summary = intent?.getStringExtra(EXTRA_SUMMARY_TEXT)
                if (activeCount <= 0) {
                    releaseMulticastLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (dlnaActiveCount > 0) {
                    acquireMulticastLock()
                } else {
                    releaseMulticastLock()
                }
                val notification = buildNotification(this, activeCount, dlnaActiveCount, summary)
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
        releaseMulticastLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireMulticastLock() {
        try {
            val existing = multicastLock
            if (existing?.isHeld == true) {
                _multicastLockState.value = MulticastLockState(isHeld = true, lastError = null)
                return
            }
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager == null) {
                _multicastLockState.value = MulticastLockState(
                    isHeld = false,
                    lastError = "WifiManager no disponible; el descubrimiento SSDP multicast puede fallar.",
                )
                return
            }
            val lock = existing ?: wifiManager.createMulticastLock("KiwaSync_DLNA_SSDP").apply {
                setReferenceCounted(false)
            }
            lock.acquire()
            multicastLock = lock
            _multicastLockState.value = MulticastLockState(isHeld = lock.isHeld, lastError = null)
        } catch (se: SecurityException) {
            _multicastLockState.value = MulticastLockState(
                isHeld = false,
                lastError = "Permiso multicast denegado: ${se.message ?: "CHANGE_WIFI_MULTICAST_STATE"}",
            )
        } catch (e: Exception) {
            _multicastLockState.value = MulticastLockState(
                isHeld = false,
                lastError = "No se pudo activar MulticastLock: ${e.message ?: "error desconocido"}",
            )
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            val lock = multicastLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        }
        multicastLock = null
        _multicastLockState.value = MulticastLockState(isHeld = false, lastError = null)
    }

    companion object {
        const val CHANNEL_ID = "kiwasync_local_servers"
        const val NOTIFICATION_ID = 4201
        const val ACTION_UPDATE = "com.example.kiwasync.action.SERVERS_UPDATE"
        const val ACTION_STOP_ALL = "com.example.kiwasync.action.SERVERS_STOP_ALL"
        const val ACTION_STOP_SERVICE = "com.example.kiwasync.action.SERVERS_STOP_SERVICE"
        const val EXTRA_ACTIVE_COUNT = "extra_active_count"
        const val EXTRA_DLNA_ACTIVE_COUNT = "extra_dlna_active_count"
        const val EXTRA_SUMMARY_TEXT = "extra_summary_text"

        private val _multicastLockState = MutableStateFlow(MulticastLockState())
        val multicastLockState: StateFlow<MulticastLockState> = _multicastLockState.asStateFlow()

        fun syncForegroundState(
            context: Context,
            activeCount: Int,
            summaryText: String?,
            dlnaActiveCount: Int = 0,
        ) {
            if (activeCount <= 0) {
                _multicastLockState.value = MulticastLockState(isHeld = false, lastError = null)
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
                putExtra(EXTRA_DLNA_ACTIVE_COUNT, dlnaActiveCount)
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
            dlnaActiveCount: Int,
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

            val title = when {
                dlnaActiveCount > 0 && activeCount == 1 -> "DLNA activo en red local"
                activeCount == 1 -> "1 servidor local activo"
                else -> "$activeCount servidores locales activos"
            }
            val baseText = summaryText?.takeIf { it.isNotBlank() }
                ?: "Compartiendo remotos con rclone serve"
            val text = if (dlnaActiveCount > 0) "$baseText · SSDP multicast" else baseText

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
