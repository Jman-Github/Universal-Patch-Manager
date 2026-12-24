package app.universal.patch.manager.util

import android.app.Notification
import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Icon
import app.universal.patch.manager.ManagerApplication
import app.universal.patch.manager.R

fun Notification.Builder.applyManagerNotificationIcon(
    context: Context,
    icon: ManagerAppIcon = (context.applicationContext as ManagerApplication).notificationAppIcon()
): Notification.Builder {
    // Android renders the small notification icon as a monochrome silhouette.
    val statusIcon = if (icon == ManagerAppIcon.DEFAULT || icon.foreground == ManagerIconForeground.ORIGINAL) {
        R.drawable.ic_notification_status
    } else {
        R.drawable.ic_manager_notification_status
    }
    val artwork = if (icon == ManagerAppIcon.DEFAULT) {
        Icon.createWithResource(context, R.drawable.ic_notification_artwork).apply {
            try {
                setTint(context.getColor(R.color.notification_icon_tint))
            } catch (_: Resources.NotFoundException) {
                // A missing tint can fall back to the original artwork.
            }
        }
    } else {
        Icon.createWithResource(context, icon.icon)
    }
    return setSmallIcon(Icon.createWithResource(context, statusIcon))
        .setLargeIcon(artwork)
}
