package app.gpcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the app running while photos are processed after the user leaves it (as Pixel Camera's ProcessingService does):
 * without it Android freezes a backgrounded app and the merges stopped until it was opened again (owner 2026-12-15).
 * Started when a shot is queued, stopped when the queue is empty.
 */
class ProcessingService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Processing photos", NotificationManager.IMPORTANCE_LOW)
        )
        val n =
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Processing photos")
                .setOngoing(true)
                .build()
        val type =
            if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        runCatching { startForeground(NOTE_ID, n, type) }
            .onFailure { Log.w(TAG, "processing service not foreground: ${it.message}") }
        if (wake == null) {
            wake =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lospLens:processing")
                    .apply { acquire(WAKE_MAX_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GPCam"
        private const val CHANNEL = "processing"
        private const val NOTE_ID = 7
        /** Longest hold of the CPU awake, a safety net if the queue never empties. */
        private const val WAKE_MAX_MS = 10 * 60 * 1000L

        fun start(c: Context) {
            runCatching { c.startForegroundService(Intent(c, ProcessingService::class.java)) }
                .onFailure { Log.w(TAG, "processing service start failed: ${it.message}") }
        }

        fun stop(c: Context) {
            runCatching { c.stopService(Intent(c, ProcessingService::class.java)) }
        }
    }
}
