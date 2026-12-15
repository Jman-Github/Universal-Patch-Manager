package app.universal.patch.manager.ui.model

import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import app.universal.patch.manager.util.PatchSelection

internal fun PatchSelection.morpheStepLabels(
    bundles: Map<Int, PatchBundleInfo>
): Map<Pair<Int, String>, String> = buildMap {
    for ((uid, keys) in this@morpheStepLabels) {
        if (keys.isEmpty()) continue
        val bundle = bundles[uid] ?: continue
        if (bundle.bundleType != PatchBundleType.MORPHE) continue
        for (patch in bundle.patches) {
            if (patch.name in keys && patch.displayName.isNotBlank()) {
                put(uid to patch.name, patch.displayName)
            }
        }
    }
}

internal fun PatchSelection.patchExecutionSteps(
    labels: Map<Pair<Int, String>, String>,
    preserveSplitApks: Boolean
): List<Step> = entries.asSequence()
    .flatMap { (uid, keys) -> keys.asSequence().map { uid to it } }
    // Runtime events index the globally sorted selection keys, not the visible titles.
    .sortedBy { (_, key) -> key }
    .mapIndexed { index, entry ->
        val key = entry.second
        val title = if (preserveSplitApks) ReseamBundleFormat.patchDisplayName(key) else labels[entry] ?: key
        Step(StepId.ExecutePatch(index), title, StepCategory.PATCHING)
    }.toList()
