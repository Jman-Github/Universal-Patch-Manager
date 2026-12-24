package app.universal.patch.manager.domain.batch

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchRegressionContractTest {
    @Test
    fun `interactive downloader activities are limited to user batches`() {
        assertTrue(allowsInteractiveBatchActivity(scheduled = false))
        assertFalse(allowsInteractiveBatchActivity(scheduled = true))
    }

    @Test
    fun `active batch only reopens its matching request`() {
        val current = BatchRunState(emptyList(), BatchPhase.RUNNING, BatchInstallPolicy.SAVE_ONLY)
        val requested = batchPlanRequestKey(listOf("one", "two"))
        val different = batchPlanRequestKey(listOf("three", "four"))

        assertTrue(
            canOpenBatchPlan(
                current = current.copy(phase = BatchPhase.RUNNING),
                currentRequestKey = requested,
                requestedKey = requested
            )
        )
        assertFalse(
            canOpenBatchPlan(
                current = current.copy(phase = BatchPhase.RUNNING),
                currentRequestKey = requested,
                requestedKey = different
            )
        )
        assertTrue(
            canOpenBatchPlan(
                current = current.copy(phase = BatchPhase.FINISHED),
                currentRequestKey = requested,
                requestedKey = different
            )
        )
    }
}
