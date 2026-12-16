package app.universal.patch.manager.patcher.worker

import app.universal.patch.manager.util.applyManagerNotificationIcon
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.work.WorkerParameters
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.R
import app.universal.patch.manager.MainActivity
import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.manager.PreferencesManager.Companion.MANAGER_NOTIFICATION_ID
import app.universal.patch.manager.domain.worker.Worker
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.util.ManagerUpdateDeepLinkIntent
import app.universal.patch.manager.util.permission.hasNotificationPermission
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class ManagerUpdateNotificationWorker(
    context: Context,
    parameters: WorkerParameters
) : Worker<ManagerUpdateNotificationWorker.Args>(context, parameters), KoinComponent {
    private val reVancedAPI: UpmAPI by inject()
    private val prefs: PreferencesManager by inject()
    private val networkInfo: NetworkInfo by inject()

    class Args

    private val managerNotificationChannel = NotificationChannel(
        "background-manager-update-channel",
        applicationContext.getString(R.string.notification_channel_manager_updates_name),
        NotificationManager.IMPORTANCE_HIGH
    )

    override suspend fun doWork(): Result {
        val wakeLock = runCatching {
            val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        return try {
            val notificationManager =
                applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            managerNotificationChannel.description =
                applicationContext.getString(R.string.notification_channel_manager_updates_description)
            notificationManager.createNotificationChannel(managerNotificationChannel)

            if (!prefs.managerAutoUpdates.get()) {
                prefs.edit { if (!prefs.managerAutoUpdates.value) prefs.clearPendingManagerUpdate(this) }
                return Result.success()
            }

            if (!networkInfo.isConnected()) {
                return Result.success()
            }

            val channel = prefs.useManagerPrereleasesForVersion(BuildConfig.VERSION_NAME)
            val update = reVancedAPI.getAppUpdate(channel)
            // Serialize the visible notification and its marker with channel/enablement changes.
            // Never suspend between revalidating the settings and posting or clearing the result.
            prefs.edit {
                if (!prefs.managerAutoUpdates.value || prefs.useManagerPrereleases.value != channel) return@edit
                if (update == null || !applicationContext.hasNotificationPermission()) {
                    prefs.clearPendingManagerUpdate(this)
                    return@edit
                }
                val versionMarker = update.version.trim().lowercase().hashCode()
                if (prefs.pendingManagerUpdateVersionCode.value == versionMarker) return@edit
                val notification = buildNotification(
                    title = applicationContext.getString(R.string.manager_updates_notification_title),
                    description = applicationContext.getString(R.string.manager_updates_notification_available, update.version),
                    pendingIntent = buildManagerUpdatePendingIntent()
                )
                notificationManager.notify(MANAGER_NOTIFICATION_ID, notification)
                prefs.pendingManagerUpdateVersionCode.value = versionMarker
            }
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.d("ManagerUpdateWorker", "Error during manager update check: ${e.message}")
            Result.failure()
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }

    private fun buildManagerUpdatePendingIntent(): PendingIntent {
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            ManagerUpdateDeepLinkIntent.addOpenManagerUpdate(this)
        }
        return PendingIntent.getActivity(
            applicationContext,
            MANAGER_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(
        title: String,
        description: String,
        pendingIntent: PendingIntent
    ): Notification {
        return Notification.Builder(applicationContext, managerNotificationChannel.id)
            .setContentTitle(title)
            .setContentText(description)
            .applyManagerNotificationIcon(applicationContext)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
    }

    private companion object {
        private const val WAKE_LOCK_TAG = "upm:manager_update_worker"
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L
    }
}
