package app.universal.patch.manager.domain.batch

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout

internal fun shouldRetainBatchExecutionAfterFinish(
    scheduled: Boolean,
    liveScheduledExecution: Boolean
): Boolean = scheduled && liveScheduledExecution

class BatchExecutionGate {
    private val lock = Any()
    private var owner: Any? = null
    private var savingResult = false

    fun tryAcquire(candidate: Any): Boolean = synchronized(lock) {
        when {
            savingResult -> false
            owner === candidate -> true
            owner == null -> {
                owner = candidate
                true
            }
            else -> false
        }
    }

    fun release(candidate: Any): Boolean = synchronized(lock) {
        if (owner !== candidate) return@synchronized false
        owner = null
        true
    }

    /** Publish PLANNING before returning the lease, not when the resolver is dispatched. */
    internal fun claimRetry(candidate: Any, state: MutableStateFlow<BatchRunState?>): BatchRunState? = synchronized(lock) {
        val result = state.value ?: return null
        if (!result.canRetry || result.items.any { it.saving } || !tryAcquire(candidate)) return null
        state.value = result.copy(phase = BatchPhase.PLANNING, activeIndex = null, progress = 0f,
            detail = null, restored = false)
        result
    }

    /** Only a successful Save-and-leave (null key) may abandon a retry in preflight. */
    internal fun claimResultSave(
        candidate: Any, state: MutableStateFlow<BatchRunState?>, key: String?, liveScheduledExecution: Boolean,
    ): BatchResultSave? = synchronized(lock) {
        val current = state.value ?: return null
        val result = if (key == null) current.resultForSaveAndLeave() else current
        if (result.phase != BatchPhase.FINISHED || current.items.any { it.saving } || !tryAcquire(candidate)) return null
        savingResult = true
        val keys = if (key != null) setOf(key) else result.unsavedPatchedItems.mapTo(mutableSetOf()) { it.key }
        // Keep the draft visible and preserve the identity of rows awaiting an attachment.
        state.update { snapshot ->
            snapshot?.copy(items = snapshot.items.map { item ->
                if (item.key in keys && item.needsSaveBeforeLeaving) item.copy(saving = true) else item
            })
        }
        BatchResultSave(keys) { saved ->
            synchronized(lock) {
                state.update { latest ->
                    val next = if (saved) latest?.resultForSaveAndLeave() else latest
                    next?.copy(items = next.items.map { if (it.saving) it.copy(saving = false) else it })
                }
                val keepRetry = !saved && current.phase == BatchPhase.PREFLIGHT
                if (!keepRetry && !shouldRetainBatchExecutionAfterFinish(result.scheduled, liveScheduledExecution)) {
                    release(candidate)
                }
                savingResult = false
            }
        }
    }

    internal fun isSavingFor(candidate: Any): Boolean = synchronized(lock) { savingResult && owner === candidate }

    internal fun isOwnedBy(candidate: Any): Boolean = synchronized(lock) {
        owner === candidate
    }
}

internal class BatchResultSave(private val keys: Set<String>, private val finish: (Boolean) -> Unit) {
    suspend fun persist(save: suspend (Set<String>) -> Boolean): Boolean {
        var saved = false
        try {
            val success = keys.isEmpty() || save(keys)
            currentCoroutineContext().ensureActive()
            saved = success
            return saved
        } finally {
            finish(saved)
        }
    }
}

internal suspend fun <T> awaitBatchRequest(
    timeoutMs: Long,
    completion: CompletableDeferred<T>,
    timeoutResult: T,
    sendRequest: suspend () -> Unit
): T = try {
    withTimeout(timeoutMs) {
        sendRequest()
        completion.await()
    }
} catch (_: TimeoutCancellationException) {
    timeoutResult
} finally {
    if (!completion.isCompleted) completion.complete(timeoutResult)
}
