package app.universal.patch.manager.domain.repository

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal enum class BundleUpdateNetworkBlock { OFFLINE, METERED }

/** Only an explicit, metadata-only request can bypass the metered download restriction. */
internal fun bundleVersionCheckBlock(
    downloadBlock: BundleUpdateNetworkBlock?, userInitiated: Boolean,
): BundleUpdateNetworkBlock? = downloadBlock.takeUnless { userInitiated && it == BundleUpdateNetworkBlock.METERED }

/** A manual Update first checks selected versions; a forced re-download already names a payload. */
internal sealed interface ManualBundleDownload<out T> {
    data object Offline : ManualBundleDownload<Nothing>
    data object UpToDate : ManualBundleDownload<Nothing>
    data class Download<T>(val targets: List<T>) : ManualBundleDownload<T>
    data class Confirm<T>(val targets: List<T>, val unchecked: List<T> = emptyList()) : ManualBundleDownload<T>
}

internal suspend fun <T> planManualBundleDownload(
    targets: List<T>, force: Boolean, block: BundleUpdateNetworkBlock?, needsDownload: suspend (T) -> Boolean,
): ManualBundleDownload<T> = when (block) {
    BundleUpdateNetworkBlock.OFFLINE -> ManualBundleDownload.Offline
    null -> ManualBundleDownload.Download(targets)
    BundleUpdateNetworkBlock.METERED -> {
        val unchecked = mutableListOf<T>()
        var firstFailure: Exception? = null
        val needed = if (force) targets else targets.filter { target ->
            try {
                needsDownload(target)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                unchecked += target
                if (firstFailure == null) firstFailure = error
                false
            }
        }
        if (needed.isNotEmpty()) ManualBundleDownload.Confirm(needed, unchecked)
        else firstFailure?.let { throw it } ?: ManualBundleDownload.UpToDate
    }
}

/** A pin's badge tracks its notification channel, not the selected download. */
internal suspend fun <T : Any> MutableStateFlow<Map<Int, T>>.clearWithdrawnBundleBadge(
    uid: Int,
    observed: T,
    checkedKey: String,
    currentKey: String,
    pinned: Boolean,
) {
    if (pinned || checkedKey != currentKey) return
    coroutineContext.ensureActive()
    // A newer check can publish a new badge for the same version while metadata is in flight.
    update { current -> if (current[uid] === observed) current - uid else current }
}

/** Only the original selection can follow a committed discovery migration or hydration. */
internal class SelectedBundleDownloads(keys: Map<Int, String>) {
    private val requested = ConcurrentHashMap(keys)

    fun matches(uid: Int, key: String) = requested[uid] == key

    fun migrated(uid: Int, oldKey: String, newKey: String) {
        requested.replace(uid, oldKey, newKey)
    }
}

// A background refresh can commit a migration while a manual request waits for its turn.
// Only active requests can follow it. Never keep an alias for a future, possibly recycled UID.
internal class PendingBundleDownloads {
    private val requests = CopyOnWriteArraySet<SelectedBundleDownloads>()

    suspend fun <T> track(keys: Map<Int, String>, block: suspend (SelectedBundleDownloads) -> T): T {
        val request = SelectedBundleDownloads(keys)
        requests.add(request)
        try {
            return block(request)
        } finally {
            requests.remove(request)
        }
    }

    fun migrated(uid: Int, oldKey: String, newKey: String) {
        requests.forEach { it.migrated(uid, oldKey, newKey) }
    }
}

/** Reconcile only a committed discovery reload, before filtering the requested downloads. */
internal fun reconcileDiscoverySelection(
    uid: Int,
    previousEndpoint: String,
    previousKey: String,
    newKey: String?,
    legacyMigration: Boolean,
    onMigration: ((Int, String, String) -> Unit)?,
    clearBadge: () -> Unit,
) {
    if (newKey == previousKey) return
    // Hydrating an unpinned JSON import replaces its release key with the same registry URL.
    val hydratedInPlace = newKey == previousEndpoint
    if (newKey != null && (legacyMigration || hydratedInPlace)) {
        onMigration?.invoke(uid, previousKey, newKey)
    }
    if (!hydratedInPlace) clearBadge()
}

/** Metered permission never substitutes for an actual network connection. */
internal fun bundleUpdateNetworkBlock(
    connected: Boolean,
    unmetered: Boolean,
    allowMetered: Boolean,
    allowUnsafe: Boolean = false,
): BundleUpdateNetworkBlock? = when {
    !connected -> BundleUpdateNetworkBlock.OFFLINE
    !unmetered && !allowMetered && !allowUnsafe -> BundleUpdateNetworkBlock.METERED
    else -> null
}
