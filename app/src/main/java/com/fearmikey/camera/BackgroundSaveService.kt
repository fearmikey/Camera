package com.fearmikey.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps the app's process alive while photos captured a moment ago are still being finished
 * (Portrait is blurred and saved behind the free shutter), so leaving the camera, or swiping
 * it away, right after a shot does not lose them. It does no work itself: the capture engine
 * holds it with [acquire] / [release] around each photo, and it runs as a foreground "short
 * service" for those few seconds. The system only shows its notification if the work takes
 * unusually long.
 */
class BackgroundSaveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0
            )
        } catch (e: Exception) {
            // The app left the foreground before this ran: it stays a plain started service,
            // which still keeps the process ahead of cached apps for a moment.
            Log.w(TAG, "Not promoted to a foreground service: ${e.message}")
        }
        // Everything may have finished before the service even started.
        if (synchronized(lock) { pending } == 0) stopSelf()
        return START_NOT_STICKY
    }

    /** The system's time limit for short services (Android 14+); a save never takes that long. */
    override fun onTimeout(startId: Int) {
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Finishing photos", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Finishing photo")
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val TAG = "BackgroundSaveService"
        private const val CHANNEL_ID = "background_saves"
        private const val NOTIFICATION_ID = 1

        private val lock = Any()
        private var pending = 0

        /** A photo starts being finished in the background. Pair every call with [release]. */
        fun acquire(context: Context) {
            synchronized(lock) {
                if (pending++ == 0) {
                    try {
                        context.startService(Intent(context, BackgroundSaveService::class.java))
                    } catch (e: Exception) {
                        // Not allowed from the background; captures start in the foreground.
                        Log.w(TAG, "Cannot start: ${e.message}")
                    }
                }
            }
        }

        /** That photo is saved (or failed). */
        fun release(context: Context) {
            synchronized(lock) {
                if (--pending == 0) context.stopService(Intent(context, BackgroundSaveService::class.java))
            }
        }
    }
}
