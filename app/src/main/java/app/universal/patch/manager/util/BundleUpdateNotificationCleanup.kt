package app.universal.patch.manager.util

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import app.universal.patch.manager.R
import app.universal.patch.manager.MainActivity
import app.universal.patch.manager.receiver.BundleUpdateNotificationDismissReceiver

internal const val MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID = 9101
internal const val EXTRA_MANUAL_BUNDLE_UIDS = "manual_bundle_uids"

internal const val EXTRA_MANUAL_BUNDLE_GENERATIONS = "manual_bundle_generations"

// Match the order of the inbox lines. Only the random generation ID is stored, never the token.
internal fun Bundle.putManualBundleRows(rows: Map<Int, String?>) {
    putIntArray(EXTRA_MANUAL_BUNDLE_UIDS, rows.keys.toIntArray())
    putStringArray(EXTRA_MANUAL_BUNDLE_GENERATIONS, rows.values.map { it.orEmpty() }.toTypedArray())
}

internal fun removeStaleBundleNotifications(context: Context, activeGeneration: String?) {
    updatePostedNotification(context) { it.withoutStaleBundles(context, activeGeneration) }
}

internal fun Notification.withoutStaleBundles(context: Context, activeGeneration: String?): Notification? {
    // Older alerts predate credential-scoped rows. Do not infer ownership from an empty badge map.
    val generations = extras.getStringArray(EXTRA_MANUAL_BUNDLE_GENERATIONS) ?: return this
    val uids = extras.getIntArray(EXTRA_MANUAL_BUNDLE_UIDS) ?: return null
    if (generations.size != uids.size) return null
    val stale = uids.indices.filter { generations[it].isNotEmpty() && generations[it] != activeGeneration }
    return withoutUpdatedBundles(context, stale.mapTo(mutableSetOf()) { uids[it] })
}

internal fun removeUpdatedBundleNotifications(
    context: Context,
    updatedUids: Set<Int>
) {
    if (updatedUids.isEmpty()) return
    updatePostedNotification(context) { it.withoutUpdatedBundles(context, updatedUids) }
}

/** Update only an existing alert; never recreate one the user has dismissed. */
private inline fun updatePostedNotification(context: Context, update: (Notification) -> Notification?) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val posted = manager.activeNotifications.firstOrNull {
        it.id == MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID && it.tag == null
    }?.notification ?: return
    val remaining = update(posted)
    if (remaining === posted) return
    if (remaining == null) manager.cancel(MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID)
    else manager.notify(MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID, remaining)
}

internal fun Notification.withoutUpdatedBundles(context: Context, updatedUids: Set<Int>): Notification? {
    val uids = extras.getIntArray(EXTRA_MANUAL_BUNDLE_UIDS) ?: return this
    val retained = uids.indices.filter { uids[it] !in updatedUids }
    if (retained.size == uids.size) return this
    if (retained.isEmpty()) return null
    val oldLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().drop(1)
    val generations = extras.getStringArray(EXTRA_MANUAL_BUNDLE_GENERATIONS)
    if (generations != null && generations.size != uids.size) return null
    if (oldLines.size != uids.size) return if (generations == null) this else null
    val remainingUids = retained.map { uids[it] }.toIntArray()
    val lines = retained.map { oldLines[it] }
    val remainingUidSet = remainingUids.toSet()
    val markers = extras.getStringArray(BundleUpdateNotificationDismissReceiver.EXTRA_DISMISSAL_MARKERS)
        .orEmpty().filter { it.substringBefore(':').toIntOrNull() in remainingUidSet }.toTypedArray()
    val count = remainingUids.size
    val title = context.resources.getQuantityString(R.plurals.bundle_updates_notification_title_found_quantity, count, count)
    val header = context.resources.getQuantityString(R.plurals.bundle_updates_notification_available_quantity, count, count)
    val contentIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        BundleDeepLinkIntent.addBundleUid(this, remainingUids.singleOrNull())
        putExtra(BundleUpdateNotificationDismissReceiver.EXTRA_DISMISSAL_MARKERS, markers)
    }
    val deleteIntent = Intent(context, BundleUpdateNotificationDismissReceiver::class.java).apply {
        action = BundleUpdateNotificationDismissReceiver.ACTION_BUNDLE_UPDATE_NOTIFICATION_DISMISSED
        putExtra(BundleUpdateNotificationDismissReceiver.EXTRA_DISMISSAL_MARKERS, markers)
    }
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val style = Notification.InboxStyle().setBigContentTitle(title).addLine(header)
    lines.forEach(style::addLine)
    // recoverBuilder can mutate its input. Keep the posted instance as the no-change signal.
    return Notification.Builder.recoverBuilder(context, clone())
        .setContentTitle(title)
        .setContentText((listOf(header) + lines).joinToString("\n"))
        .setStyle(style)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(context, MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID, contentIntent, flags))
        .setDeleteIntent(PendingIntent.getBroadcast(context, MANUAL_BUNDLE_UPDATE_NOTIFICATION_ID, deleteIntent, flags))
        .addExtras(Bundle().apply {
            putIntArray(EXTRA_MANUAL_BUNDLE_UIDS, remainingUids)
            if (generations != null) {
                putStringArray(EXTRA_MANUAL_BUNDLE_GENERATIONS, retained.map { generations[it] }.toTypedArray())
            }
            putStringArray(BundleUpdateNotificationDismissReceiver.EXTRA_DISMISSAL_MARKERS, markers)
        })
        .build()
}
