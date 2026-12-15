package app.universal.patch.manager.ui.model

import androidx.compose.runtime.toMutableStateList
import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.RemoteError
import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PatchExecutionStepsTest {
    private val firstKey = "Ads [morphe:0123456789abcdef0123456789abcdef]"
    private val secondKey = "Ads [morphe:fedcba9876543210fedcba9876543210]"

    private fun bundle(
        uid: Int,
        vararg rows: Pair<String, String>,
        type: PatchBundleType = PatchBundleType.MORPHE
    ) = PatchBundleInfo.Global(
        "Bundle", null, uid, type, true,
        rows.map { (key, label) -> PatchInfo(key, null, true, null, null, displayName = label) }
    )

    @Test fun globalAndScopedLabelsKeepCanonicalIndicesEvenAfterRuntimeReordering() {
        val selection = mapOf(2 to setOf(secondKey), 1 to setOf(firstKey))
        val global = mapOf(1 to bundle(1, firstKey to "Zulu"), 2 to bundle(2, secondKey to "Alpha"))
        val scoped = global.mapValues { (_, bundle) -> bundle.forPackage("test.app", null) }
        val labels = selection.morpheStepLabels(global)
        assertEquals(labels, selection.morpheStepLabels(scoped))
        val steps = selection.patchExecutionSteps(labels, preserveSplitApks = false)
        assertEquals(listOf(
            Step(StepId.ExecutePatch(0), "Zulu", StepCategory.PATCHING),
            Step(StepId.ExecutePatch(1), "Alpha", StepCategory.PATCHING)
        ), steps)

        val tracker = PatcherProgressTracker(steps.toMutableStateList(), mutableMapOf(), { true })
        tracker.applyPatchExecutionOrder(listOf(1, 0))
        tracker.processProgressEventLocked(ProgressEvent.Failed(
            StepId.ExecutePatch(0), RemoteError("PatchError", "failure", "original stack")
        ))
        assertEquals(listOf("Alpha", "Zulu"), tracker.steps.map { it.title })
        assertEquals("Zulu", tracker.steps.single { it.state == State.FAILED }.title)
        assertEquals("original stack", tracker.steps.last().message)
    }

    @Test fun equalKeysInDifferentBundlesAndEqualTitlesStaySeparate() {
        val selection = mapOf(7 to setOf(secondKey, firstKey), 4 to setOf(firstKey))
        val labels = selection.morpheStepLabels(mapOf(
            7 to bundle(7, firstKey to "Ads", secondKey to "Ads"),
            4 to bundle(4, firstKey to "Other bundle")
        ))
        val steps = selection.patchExecutionSteps(labels, preserveSplitApks = false)
        assertEquals(listOf("Ads", "Other bundle", "Ads"), steps.map { it.title })
        assertEquals(listOf(0, 1, 2).map { StepId.ExecutePatch(it) }, steps.map { it.id })
    }

    @Test fun missingOrBlankLabelsAndNonMorpheNamesFallBackToTheExactKey() {
        val selection = mapOf(1 to setOf(firstKey, secondKey), 2 to setOf("Custom [Beta]"), 3 to setOf("Missing"))
        val labels = selection.morpheStepLabels(mapOf(
            1 to bundle(1, firstKey to "  ", "Ignored" to "Unselected"),
            2 to bundle(2, "Custom [Beta]" to "Renamed", type = PatchBundleType.REVANCED)
        ))
        assertEquals(emptyMap<Pair<Int, String>, String>(), labels)
        val steps = selection.patchExecutionSteps(labels, preserveSplitApks = false)
        assertEquals(listOf(firstKey, secondKey, "Custom [Beta]", "Missing"), steps.map { it.title })
    }

    @Test fun reseamStillStripsOnlyItsAppendedPatchId() {
        val selection = mapOf(1 to setOf("Custom [Beta] [patch.id]"))
        val steps = selection.patchExecutionSteps(emptyMap(), preserveSplitApks = true)
        assertEquals("Custom [Beta]", steps.single().title)
    }
}
