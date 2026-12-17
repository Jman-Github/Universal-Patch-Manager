package app.universal.patch.manager.patcher.worker

import androidx.compose.runtime.mutableStateListOf
import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.RemoteError
import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.ui.model.PatcherProgressTracker
import app.universal.patch.manager.ui.model.State
import app.universal.patch.manager.ui.model.Step
import app.universal.patch.manager.ui.model.StepCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PatchExecutionProgressTest {
    private val morphe = PatchBundleType.MORPHE
    private val execution = PatchExecutionProgress()
    private val adsA = StepId.ExecutePatch(0)
    private val ads = StepId.ExecutePatch(1)
    private val error = RemoteError("PatchError", "Ads failed", "phone failure")
    private val live = tracker()

    private fun tracker() = PatcherProgressTracker(
        steps = mutableStateListOf(
            Step(StepId.ReadAPK, "Read", StepCategory.PREPARING),
            Step(StepId.ExecutePatches, "Execute", StepCategory.PATCHING, hide = true),
            Step(adsA, "Ads A", StepCategory.PATCHING),
            Step(ads, "Ads", StepCategory.PATCHING),
            Step(StepId.WriteAPK, "Write", StepCategory.SAVING)
        ),
        stepSubSteps = mutableMapOf(),
        isMorpheSelection = { true }
    )

    private fun send(event: ProgressEvent) {
        execution.record(morphe, event)
        live.applyPatchExecutionOrder(execution.order)
        live.processProgressEventLocked(event)
    }

    private fun replay(event: ProgressEvent, failed: Set<Int> = emptySet()) = tracker().apply {
        applyPatchExecutionOrder(execution.snapshotOrder(morphe, event))
        // The single-run screen seeds earlier rows and known failures before replaying the event.
        val current = steps.indexOfFirst { it.id == event.stepId }
        steps.forEachIndexed { index, step ->
            val patch = step.id as? StepId.ExecutePatch
            when {
                patch != null && patch.index in failed -> steps[index] = step.copy(state = State.FAILED)
                index < current -> steps[index] = step.copy(state = State.COMPLETED)
            }
        }
        processProgressEventLocked(event)
    }

    private fun PatcherProgressTracker.row(id: StepId) = steps.single { it.id == id }

    @Test fun earlyFailureLeavesTheSkippedPatchWaitingLiveAndOnReplay() {
        send(ProgressEvent.Completed(StepId.ReadAPK))
        assertTrue(live.steps.none { it.id is StepId.ExecutePatch && it.state == State.RUNNING })
        send(ProgressEvent.Started(StepId.ExecutePatches))
        send(ProgressEvent.Started(ads))
        assertEquals(listOf(1), execution.order)
        assertEquals(0, execution.notificationIndex(morphe, ads.index))
        assertEquals("Ads", live.steps.single { !it.hide && it.state == State.RUNNING }.title)
        val failure = ProgressEvent.Failed(ads, error)
        send(failure)
        val restored = replay(failure, setOf(1))
        send(ProgressEvent.Failed(StepId.ExecutePatches, error))
        send(ProgressEvent.Failed(null, RemoteError("Bridge", "Stopped", "wrapper")))
        live.reconcileFailureState("Worker stopped")
        for (state in listOf(live, restored)) {
            assertEquals(State.FAILED, state.row(ads).state)
            assertEquals("phone failure", state.row(ads).message)
            assertEquals(State.WAITING, state.row(adsA).state)
            assertNull(state.row(adsA).message)
            assertEquals(State.WAITING, state.row(StepId.WriteAPK).state)
        }
    }

    private fun failWithDeferredFinalizer(): ProgressEvent.Failed {
        send(ProgressEvent.Completed(StepId.ReadAPK))
        send(ProgressEvent.Started(StepId.ExecutePatches))
        send(ProgressEvent.Started(adsA))
        send(ProgressEvent.Progress(adsA, 1L, 2L, "Pending"))
        send(ProgressEvent.Started(ads))
        return ProgressEvent.Failed(ads, error).also(::send)
    }

    @Test fun abortingTheGroupDoesNotBlameADeferredFinalizerLiveOrOnReplay() {
        val failure = failWithDeferredFinalizer()
        val restored = replay(failure, setOf(ads.index))
        val wrapped = replay(failure, setOf(ads.index))
        val bridge = ProgressEvent.Failed(null, RemoteError("Bridge", "Stopped", "wrapper"))
        send(ProgressEvent.Failed(StepId.ExecutePatches, error))
        assertEquals(State.WAITING, live.row(adsA).state)
        send(bridge)
        wrapped.processProgressEventLocked(bridge)
        for (state in listOf(live, restored, wrapped)) {
            state.reconcileFailureState("Worker stopped")
            assertEquals(State.FAILED, state.row(StepId.ExecutePatches).state)
            assertEquals(State.FAILED, state.row(ads).state)
            assertEquals(error.stackTrace, state.row(ads).message)
            assertEquals(State.WAITING, state.row(adsA).state)
            assertNull(state.row(adsA).message)
            assertNull(state.row(adsA).progress)
            assertEquals(State.WAITING, state.row(StepId.WriteAPK).state)
            assertTrue(state.steps.none { it.state == State.RUNNING })
        }
    }

    @Test fun distinctGroupErrorPreservesEveryReportedPatchFailure() {
        val blocked = StepId.ExecutePatch(2)
        live.steps.add(live.steps.lastIndex, Step(blocked, "Blocked", StepCategory.PATCHING))
        failWithDeferredFinalizer()
        send(ProgressEvent.Failed(blocked, RemoteError("Dependency", "Blocked", "dependency stack")))
        send(ProgressEvent.Failed(StepId.ExecutePatches, RemoteError("Group", "Stopped", "group stack")))
        assertEquals(State.WAITING, live.row(adsA).state)
        send(ProgressEvent.Failed(null, RemoteError("Bridge", "Stopped", "wrapper")))
        live.reconcileFailureState("Worker stopped")
        assertEquals("group stack", live.row(StepId.ExecutePatches).message)
        assertEquals(error.stackTrace, live.row(ads).message)
        assertEquals("dependency stack", live.row(blocked).message)
        assertEquals(State.WAITING, live.row(adsA).state)
        assertNull(live.row(adsA).message)
    }

    @Test fun bridgeWrapperAfterAllPatchesFailDoesNotBlameOutput() {
        failWithDeferredFinalizer()
        send(ProgressEvent.Failed(adsA, RemoteError("Finalizer", "Failed", "finalizer stack")))
        send(ProgressEvent.Failed(StepId.ExecutePatches, error))
        send(ProgressEvent.Failed(null, RemoteError("Bridge", "Stopped", "wrapper")))
        assertEquals("finalizer stack", live.row(adsA).message)
        assertEquals(error.stackTrace, live.row(ads).message)
        assertEquals(State.WAITING, live.row(StepId.WriteAPK).state)
    }

    @Test fun cancellationInterruptsAllPendingPatchesWithoutAttributingAnError() {
        send(ProgressEvent.Completed(StepId.ReadAPK))
        send(ProgressEvent.Started(StepId.ExecutePatches))
        send(ProgressEvent.Started(adsA))
        val latest = ProgressEvent.Started(ads)
        send(latest)
        for (state in listOf(live, replay(latest))) {
            state.reconcileFailureState("Cancelled")
            assertEquals(State.FAILED, state.row(StepId.ExecutePatches).state)
            assertEquals("Cancelled", state.row(StepId.ExecutePatches).message)
            for (id in listOf(adsA, ads)) {
                assertEquals(State.WAITING, state.row(id).state)
                assertNull(state.row(id).message)
            }
        }
    }

    @Test fun continuingAfterAnErrorStillAcceptsTheDeferredFinalizerResult() {
        val failure = failWithDeferredFinalizer()
        for (state in listOf(live, replay(failure, setOf(ads.index)))) {
            assertEquals(State.RUNNING, state.row(adsA).state)
            state.processProgressEventLocked(ProgressEvent.Completed(adsA))
            state.processProgressEventLocked(ProgressEvent.Completed(StepId.ExecutePatches))
            assertEquals(State.COMPLETED, state.row(StepId.ExecutePatches).state)
            assertEquals(State.COMPLETED, state.row(adsA).state)
            assertEquals(State.FAILED, state.row(ads).state)
            assertEquals(error.stackTrace, state.row(ads).message)
        }
    }

    @Test fun failureWithoutStartAndFrameworkRetryUseOneSlotAndResetWithTheAttempt() {
        send(ProgressEvent.Failed(ads, error))
        val failedOrder = execution.order
        send(ProgressEvent.Started(ads))
        assertEquals(State.RUNNING, live.row(ads).state)
        assertNull(live.row(ads).message)
        send(ProgressEvent.Completed(ads))
        send(ProgressEvent.Started(adsA))
        assertEquals(listOf(1), failedOrder)
        assertEquals(listOf(1, 0), execution.order)
        assertEquals(1, execution.notificationIndex(morphe, adsA.index))
        execution.record(morphe, ProgressEvent.Started(StepId.LoadPatches))
        assertTrue(execution.order.isEmpty())
        execution.record(morphe, ProgressEvent.Started(ads))
        assertEquals(listOf(1), execution.order)
        assertEquals(0, execution.notificationIndex(morphe, ads.index))
    }

    @Test fun continuingAfterFailureKeepsTheFailedIdWhenTheGroupIsRestored() {
        send(ProgressEvent.Started(ads))
        send(ProgressEvent.Failed(ads, error))
        send(ProgressEvent.Started(adsA))
        assertEquals(1, execution.notificationIndex(morphe, adsA.index))
        assertEquals(State.RUNNING, live.row(adsA).state)
        send(ProgressEvent.Completed(adsA))
        val done = ProgressEvent.Completed(StepId.ExecutePatches)
        send(done)
        val restored = replay(done, setOf(1))
        assertEquals(State.FAILED, restored.row(ads).state)
        assertEquals(State.COMPLETED, restored.row(adsA).state)
    }

    @Test fun deferredFinalizerDoesNotFinishWhenAnotherPatchReportsItsResult() {
        send(ProgressEvent.Started(ads))
        send(ProgressEvent.Started(adsA))
        val firstResult = ProgressEvent.Completed(adsA)
        send(firstResult)
        assertEquals(0, execution.notificationIndex(morphe, adsA.index))
        for (state in listOf(live, replay(firstResult))) {
            assertEquals(State.COMPLETED, state.row(adsA).state)
            assertEquals(State.RUNNING, state.row(ads).state)
            assertEquals(State.WAITING, state.row(StepId.WriteAPK).state)
        }
        val finalizer = ProgressEvent.Completed(ads)
        send(finalizer)
        assertEquals(listOf(1, 0), execution.order)
        assertEquals(1, execution.notificationIndex(morphe, ads.index))
        for (state in listOf(live, replay(finalizer))) {
            assertEquals(State.COMPLETED, state.row(adsA).state)
            assertEquals(State.COMPLETED, state.row(ads).state)
        }
    }

    @Test fun reseamKeepsFirstSeenOrderAndOtherRuntimesUseSelectionIndices() {
        for (type in listOf(PatchBundleType.RESEAM, PatchBundleType.REVANCED, PatchBundleType.AMPLE)) {
            val progress = PatchExecutionProgress()
            val last = ProgressEvent.Completed(ads)
            for (event in listOf(ProgressEvent.Started(ads), ProgressEvent.Started(adsA), last)) {
                progress.record(type, event)
            }
            val reseam = type == PatchBundleType.RESEAM
            assertEquals(if (reseam) listOf(1, 0) else emptyList(), progress.order)
            assertEquals(progress.order, progress.snapshotOrder(type, last))
            assertEquals(if (reseam) 0 else 1, progress.notificationIndex(type, ads.index))
            assertEquals(if (reseam) 1 else 0, progress.notificationIndex(type, adsA.index))
        }
    }
}
