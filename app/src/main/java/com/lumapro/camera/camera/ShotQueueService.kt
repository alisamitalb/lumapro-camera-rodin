package com.lumapro.camera.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Lightweight Foreground Service keeping background Vulkan 1.3 Compute shot development alive
 * when multiple 50MP shots are queued in the FIFO pipeline and the user switches apps briefly.
 */
class ShotQueueService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pendingCount = intent?.getIntExtra(EXTRA_PENDING_COUNT, 0) ?: 0
        if (pendingCount <= 0) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notif = buildNotification(pendingCount)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            // Gracefully degrade without crashing if Android restricts FGS in background
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "معالجة صور LumaPro",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "معالجة صور RAW عبر Vulkan 1.3 في الخلفية"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(count: Int): Notification {
        val text = if (count <= 1) {
            "جاري تطوير الصورة عبر Vulkan 1.3 Compute..."
        } else {
            "جاري معالجة $count صور في الطابور الخلفي (Vulkan 1.3)..."
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("LumaPro Camera")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "lumapro_shot_queue"
        private const val NOTIF_ID = 15001
        private const val EXTRA_PENDING_COUNT = "pending_count"

        fun update(context: Context, inFlightCount: Int) {
            try {
                val appCtx = context.applicationContext
                if (inFlightCount <= 0) {
                    appCtx.stopService(Intent(appCtx, ShotQueueService::class.java))
                    return
                }
                val intent = Intent(appCtx, ShotQueueService::class.java)
                    .putExtra(EXTRA_PENDING_COUNT, inFlightCount)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (_: Throwable) {
                // Non-fatal: background FIFO queue continues even if FGS notification is blocked
            }
        }
    }
}
