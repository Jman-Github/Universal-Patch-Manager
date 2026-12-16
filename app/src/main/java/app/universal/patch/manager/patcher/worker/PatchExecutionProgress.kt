package app.universal.patch.manager.patcher.worker

import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.patch.PatchBundleType

internal class PatchExecutionProgress {
    @Volatile
    var order: List<Int> = emptyList()
        private set
    private val pending = mutableSetOf<Int>()

    fun reset() {
        order = emptyList()
        pending.clear()
    }

    fun record(type: PatchBundleType?, event: ProgressEvent) {
        if (type != PatchBundleType.MORPHE && type != PatchBundleType.RESEAM) return
        if (event is ProgressEvent.Started && event.stepId == StepId.LoadPatches) {
            reset()
            return
        }
        // A blocked dependency can produce a failure without a start for the selected patch.
        val index = (event.stepId as? StepId.ExecutePatch)?.index ?: return
        if (index !in order) order = order + index
        if (type == PatchBundleType.MORPHE) {
            when (event) {
                is ProgressEvent.Started, is ProgressEvent.Progress -> pending += index
                is ProgressEvent.Completed, is ProgressEvent.Failed -> pending -= index
            }
        }
    }

    fun notificationIndex(type: PatchBundleType?, index: Int): Int = when (type) {
        // Several patches can be waiting for finalizers. Count only other settled results.
        PatchBundleType.MORPHE -> (order.size - pending.size - if (index in pending) 0 else 1)
            .coerceAtLeast(0)
        PatchBundleType.RESEAM -> order.indexOf(index).coerceAtLeast(0)
        else -> index
    }

    fun snapshotOrder(type: PatchBundleType?, event: ProgressEvent): List<Int> {
        if (type != PatchBundleType.MORPHE) return order
        val index = (event.stepId as? StepId.ExecutePatch)?.index ?: return order
        if (order.lastOrNull() == index && pending.all { it == index }) return order
        // Snapshot replay completes every row before the event. Keep deferred patches after it.
        val (settled, deferred) = order.filterNot { it == index }.partition { it !in pending }
        return settled + index + deferred
    }
}
