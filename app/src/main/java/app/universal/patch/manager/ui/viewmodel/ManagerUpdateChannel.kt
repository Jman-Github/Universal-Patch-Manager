package app.universal.patch.manager.ui.viewmodel

import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A channel change is an explicit check, even if automatic startup checks are disabled. */
internal suspend fun <T> observeManagerUpdateChannel(
    prereleases: Flow<Boolean>,
    automatic: Flow<Boolean>,
    invalidate: () -> Unit,
    check: suspend (Boolean) -> T,
    publish: suspend (T) -> Unit,
) = coroutineScope {
    var previous: Boolean? = null
    var request: Job? = null
    combine(prereleases, automatic) { channel, enabled -> channel to enabled }
        .collect { (channel, enabled) ->
            val switched = previous != null && previous != channel
            previous = channel
            request?.cancel()
            if (switched || !enabled) invalidate()
            if (enabled || switched) {
                // Do not wait for a slow old request to finish before starting the next one.
                request = launch {
                    val result = check(channel)
                    ensureActive()
                    publish(result)
                }
            }
        }
}
