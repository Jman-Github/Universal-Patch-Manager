package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.ui.model.SelectedApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BatchExecutionControlTest {
    private fun finished(scheduled: Boolean = false, output: File? = null): BatchRunState {
        val failed = BatchPatchItem("failed", "failed", null, null, null, emptyMap(), emptyMap(),
            bundles = emptyList(), state = BatchItemState.FAILED)
        val done = failed.copy(key = "done", state = BatchItemState.SUCCEEDED, patchedFile = output)
        return BatchRunState(listOf(done, failed), BatchPhase.FINISHED, BatchInstallPolicy.SAVE_ONLY, scheduled)
    }

    @Test
    fun `only one coordinator owns batch execution at a time`() {
        val gate = BatchExecutionGate()
        val first = Any()
        val second = Any()

        assertTrue(gate.tryAcquire(first))
        assertTrue(gate.tryAcquire(first))
        assertFalse(gate.tryAcquire(second))
        assertFalse(gate.release(second))
        assertTrue(gate.release(first))
        assertTrue(gate.tryAcquire(second))
    }

    @Test
    fun `an unavailable manual result cannot be retried as a planned package lookup`() {
        val gate = BatchExecutionGate()
        val owner = Any()
        val missing = unavailableBatchResult(listOf("old.one", "old.two"), "Manual result unavailable")
        val state = MutableStateFlow<BatchRunState?>(missing)
        assertFalse(missing.canRetry)
        assertEquals(null, gate.claimRetry(owner, state))
        assertEquals(missing, state.value)
        assertFalse(gate.isOwnedBy(owner))

        val restoredResult = finished().copy(restored = true)
        state.value = restoredResult
        assertEquals(restoredResult, gate.claimRetry(owner, state))
    }

    @Test
    fun `retry cannot borrow the save lease while result persistence is suspended`() = runBlocking {
        val gate = BatchExecutionGate()
        val owner = Any()
        val other = Any()
        val persist = CompletableDeferred<Unit>()
        val state = MutableStateFlow<BatchRunState?>(finished())
        val save = async(start = CoroutineStart.UNDISPATCHED) {
            requireNotNull(gate.claimResultSave(owner, state, "done", false)).persist {
                persist.await()
                true
            }
        }
        try {
            // Even if the last row is already marked saved, the result snapshot can still be writing.
            assertTrue(gate.isSavingFor(owner))
            assertFalse(gate.isSavingFor(other))
            assertFalse(gate.tryAcquire(owner))
            assertFalse(gate.tryAcquire(other))
            assertEquals(null, gate.claimResultSave(owner, state, null, false))
            assertEquals(null, gate.claimRetry(owner, state))
        } finally {
            persist.complete(Unit)
        }
        assertTrue(save.await())
        assertTrue(gate.tryAcquire(owner))
        assertFalse(gate.tryAcquire(other))
        assertTrue(gate.release(owner))
        assertTrue(gate.tryAcquire(other))
    }

    @Test
    fun `save and leave cannot roll back a retry after Start even when there is nothing to save`() {
        val gate = BatchExecutionGate()
        val owner = Any()
        val result = finished(scheduled = true)
        val state = MutableStateFlow<BatchRunState?>(result)
        requireNotNull(gate.claimRetry(owner, state))
        state.value = result.copy(phase = BatchPhase.PREFLIGHT, resultBeforeRetry = result,
            items = result.items.map { if (it.state == BatchItemState.FAILED) it.copy(state = BatchItemState.READY) else it })
        requireNotNull(state.claimBatchStart())
        assertEquals(null, gate.claimResultSave(owner, state, null, true))
        assertEquals(BatchPhase.RUNNING, state.value?.phase)
        assertFalse(gate.tryAcquire(Any()))
    }

    @Test
    fun `cancelled result save clears the guard and respects scheduled ownership`() = runBlocking {
        for (retain in listOf(false, true)) {
            val gate = BatchExecutionGate()
            val owner = Any()
            assertTrue(gate.tryAcquire(owner))
            val state = MutableStateFlow<BatchRunState?>(finished(scheduled = true))
            val save = async(start = CoroutineStart.UNDISPATCHED) {
                requireNotNull(gate.claimResultSave(owner, state, "done", retain)).persist { CompletableDeferred<Boolean>().await() }
            }
            save.cancelAndJoin()
            assertEquals(retain, gate.isOwnedBy(owner))
            assertTrue(gate.tryAcquire(owner))
        }
    }

    @Test
    fun `only a successful save and leave abandons retry preflight`() = runBlocking {
        val output = File.createTempFile("batch-save", ".apk")
        try {
            for (live in listOf(false, true)) {
                val gate = BatchExecutionGate()
                val owner = Any()
                val other = Any()
                val result = finished(scheduled = true, output = output)
                val state = MutableStateFlow<BatchRunState?>(result)
                assertEquals(result, gate.claimRetry(owner, state))
                // No resolver coroutine has run yet. Neither kind of save can steal the retry lease.
                assertEquals(BatchPhase.PLANNING, state.value?.phase)
                assertEquals(null, gate.claimResultSave(owner, state, "done", live))
                assertEquals(null, gate.claimResultSave(owner, state, null, live))
                assertFalse(gate.tryAcquire(other))

                state.value = result.copy(phase = BatchPhase.PREFLIGHT, resultBeforeRetry = result,
                    items = result.items.map { if (it.state == BatchItemState.FAILED) it.copy(state = BatchItemState.READY) else it })
                assertEquals(null, gate.claimResultSave(owner, state, "done", live))
                val abandon = requireNotNull(gate.claimResultSave(owner, state, null, live))
                assertEquals(BatchPhase.PREFLIGHT, state.value?.phase)
                assertEquals(BatchItemState.READY, state.value?.items?.last()?.state)
                assertTrue(state.value!!.items.first().saving)
                assertEquals(null, gate.claimRetry(owner, state))
                assertEquals(null, state.claimBatchStart())
                assertFalse(gate.tryAcquire(other))
                assertTrue(abandon.persist { keys -> keys == setOf("done") })
                assertEquals(result, state.value)
                assertFalse(state.value!!.items.first().saving)
                assertEquals(live, gate.isOwnedBy(owner))
                assertEquals(!live, gate.tryAcquire(other))
            }
        } finally {
            output.delete()
        }
        Unit
    }

    @Test
    fun `failed and interrupted save and leave preserve the edited retry and its lease`() = runBlocking {
        val output = File.createTempFile("batch-retry", ".apk")
        try {
            val gate = BatchExecutionGate()
            val owner = Any()
            val other = Any()
            val result = finished(output = output)
            val state = MutableStateFlow<BatchRunState?>(result)
            assertEquals(result, gate.claimRetry(owner, state))
            val edited = result.items.last().copy(
                state = BatchItemState.READY,
                input = SelectedApp.Local("failed", "2", File("replacement.apk"), temporary = true),
                selection = mapOf(7 to setOf("custom")),
                options = mapOf(7 to mapOf("custom" to mapOf("path" to "picked.file"))),
                preserveOnAttach = true
            )
            val draft = result.copy(
                phase = BatchPhase.PREFLIGHT, policy = BatchInstallPolicy.INSTALL_AFTER,
                items = listOf(edited, result.items.first()), resultBeforeRetry = result
            )
            state.value = draft
            fun claim() = requireNotNull(gate.claimResultSave(owner, state, null, false))
            fun checkDraft() {
                assertEquals(draft, state.value)
                assertSame(edited, state.value!!.items.first())
                assertTrue(state.value!!.canStartBatchPatch())
                assertFalse(gate.isSavingFor(owner))
                assertTrue(gate.isOwnedBy(owner))
                assertFalse(gate.tryAcquire(other))
                assertEquals(null, gate.claimResultSave(other, state, null, false))
            }

            assertFalse(claim().persist { false })
            checkDraft()
            val error = IllegalStateException("result write failed")
            assertSame(error, runCatching { claim().persist { throw error } }.exceptionOrNull())
            checkDraft()
            val saving = async(start = CoroutineStart.UNDISPATCHED) {
                claim().persist { CompletableDeferred<Boolean>().await() }
            }
            try {
                assertSame(edited, state.value!!.items.first())
                assertTrue(state.value!!.items.last().saving)
                assertFalse(gate.tryAcquire(owner))
                assertFalse(gate.tryAcquire(other))
                assertEquals(null, state.claimBatchStart())
                assertEquals(null, gate.claimResultSave(owner, state, null, false))
            } finally {
                saving.cancelAndJoin()
            }
            checkDraft()
            assertTrue(gate.tryAcquire(owner))
            assertEquals(draft, state.claimBatchStart())
        } finally {
            output.delete()
        }
        Unit
    }

    @Test
    fun `a failed save on a finished interactive result releases the lease`() = runBlocking {
        val output = File.createTempFile("batch-result", ".apk")
        try {
            val gate = BatchExecutionGate()
            val owner = Any()
            val result = finished(output = output)
            val state = MutableStateFlow<BatchRunState?>(result)
            for (key in listOf("done", null)) {
                val claim = requireNotNull(gate.claimResultSave(owner, state, key, false))
                assertTrue(state.value!!.items.first().saving)
                assertFalse(claim.persist { false })
                assertEquals(result, state.value)
                assertFalse(gate.isSavingFor(owner))
                assertFalse(gate.isOwnedBy(owner))
            }
        } finally {
            output.delete()
        }
        Unit
    }

    @Test
    fun `only a live scheduled worker keeps batch execution after finishing`() {
        assertTrue(
            shouldRetainBatchExecutionAfterFinish(
                scheduled = true,
                liveScheduledExecution = true
            )
        )
        assertFalse(
            shouldRetainBatchExecutionAfterFinish(
                scheduled = true,
                liveScheduledExecution = false
            )
        )
        assertFalse(
            shouldRetainBatchExecutionAfterFinish(
                scheduled = false,
                liveScheduledExecution = true
            )
        )
    }

    @Test
    fun `request timeout includes delivery to an unavailable host`() = runBlocking {
        val requests = Channel<Unit>()
        val completion = CompletableDeferred<String>()

        val result = awaitBatchRequest(
            timeoutMs = 100L,
            completion = completion,
            timeoutResult = "cancelled"
        ) {
            requests.send(Unit)
        }

        assertEquals("cancelled", result)
        assertEquals("cancelled", completion.await())
        requests.close()
        Unit
    }
}
