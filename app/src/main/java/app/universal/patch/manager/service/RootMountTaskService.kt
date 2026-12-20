package app.universal.patch.manager.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import app.universal.patch.manager.R
import app.universal.patch.manager.util.applyManagerNotificationIcon
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext

// The caller owns the transaction. Never replay an install from a service intent.
class RootMountTaskService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val channel = NotificationChannel(CHANNEL, getString(R.string.mount_install), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, CHANNEL)
                .setContentTitle(getText(R.string.mount_install))
                .setContentText(getText(R.string.mounting_ellipsis))
                .applyManagerNotificationIcon(this)
                .setOngoing(true)
                .setProgress(0, 0, true)
                .build()
            startForeground(9007, notification)
            synchronized(jobs) {
                if (jobs.isEmpty()) stopSelf(startId)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cannot promote root mount task", error)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "RootMountTask"
        private const val CHANNEL = "root-mount-progress"
        private val jobs = mutableSetOf<Job>()

        fun protect(context: Context, scope: CoroutineContext) {
            val job = scope[Job] ?: return
            val app = context.applicationContext
            val intent = Intent(app, RootMountTaskService::class.java)
            synchronized(jobs) {
                if (!job.isActive || !jobs.add(job)) return
                try {
                    if (jobs.size == 1) ContextCompat.startForegroundService(app, intent)
                } catch (error: Exception) {
                    // Android may deny a start if the app has already gone into the background.
                    jobs.remove(job)
                    Log.w(TAG, "Continuing mount without foreground priority", error)
                    return
                }
                job.invokeOnCompletion {
                    synchronized(jobs) {
                        jobs.remove(job)
                        if (jobs.isEmpty()) runCatching { app.stopService(intent) }
                    }
                }
            }
        }
    }
}
