package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import app.universal.patch.manager.domain.repository.optionKeysToPreserveAfterRun
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PatchSelection

/** Keep unresolved selections the picker could not display. A concrete variant claims its
 * own legacy aliases; a reset discards all ambiguous aliases in the reset bundle. */
internal class PickerSelectionEdit(
    private val edits: PatchSelection?,
    private val bundles: List<PatchBundleInfo.Scoped>,
    private val resetBundles: Set<Int> = emptySet(),
    private val resetOptionPatches: PatchSelection = emptyMap(),
    initialSelection: PatchSelection? = null,
    previousState: SelectionState.Customized? = null,
    private val previousBuilds: Map<Int, Set<String>> = emptyMap(),
) {
    private val recommendation = previousState?.takeIf { it.unsavedRecommendation }

    // Room needs the recommendation's visible IDs once. Only a picker edit replaces the live request.
    val replacesSetupSelection = edits != initialSelection || resetBundles.isNotEmpty() ||
        (recommendation != null && edits == null)
    val editsSelection = recommendation != null || replacesSetupSelection

    fun setupAfterSave(previous: SelectionState, merged: PatchSelection?): SelectionState = when {
        replacesSetupSelection -> merged?.let { SelectionState.Customized(it) } ?: SelectionState.Default
        editsSelection && previous is SelectionState.Customized -> previous.copy(unsavedRecommendation = false)
        else -> previous
    }

    // Room can contain pending keys even when the active configuration came from a profile.
    // A scoped write never owns a different build's stored rows, including on reset.
    val preserveStoredKeys: PatchSelection = bundles.associate { bundle ->
        val pending = bundle.otherBuildPatches.toMutableSet()
        if (edits != null && bundle.uid !in resetBundles && bundle.ambiguousMorpheNames.isNotEmpty()) {
            val ambiguous = (bundle.ambiguousMorpheNames - bundle.storedPatchIndex.keys).toMutableSet()
            for (id in edits[bundle.uid].orEmpty()) {
                val patch = bundle.storedPatchIndex[id] ?: continue
                patch.legacyMorpheName?.let(ambiguous::remove)
                ambiguous.removeAll(patch.formerMorpheIds)
            }
            pending += ambiguous
        }
        bundle.uid to pending
    }.filterValues { it.isNotEmpty() }

    val editedBuilds = bundles.mapNotNull { bundle ->
        val build = bundle.formFactor ?: return@mapNotNull null
        if (edits?.get(bundle.uid).orEmpty().any { it in bundle.otherBuildPatches }) return@mapNotNull null
        bundle.uid to build
    }.toMap()

    // Before attachment the picker shows defaults for every build of the recommended package.
    // Remembered choices can have identical IDs, but only own their previously saved builds.
    fun recommendationBuilds(packageName: String): Map<Int, Set<String>> {
        val uid = recommendation?.recommendationBundleUid ?: return emptyMap()
        if (replacesSetupSelection || edits?.get(uid).isNullOrEmpty()) return emptyMap()
        val bundle = bundles.firstOrNull { it.uid == uid } ?: return emptyMap()
        if (bundle.formFactor != null || bundle.bundleType != PatchBundleType.MORPHE) return emptyMap()
        if (recommendation.patchSelection.isNotEmpty()) return previousBuilds.filterKeys { it == uid }

        val builds = buildSet<String> {
            for (patch in bundle.patches) {
                patch.anyPackageFormFactors.filterNotNullTo(this)
                for (target in patch.compatiblePackages.orEmpty()) {
                    if (target.packageName == packageName) target.formFactor?.let(::add)
                }
            }
        }
        return if (builds.size > 1) mapOf(uid to builds) else emptyMap()
    }

    fun updatedBuilds(previous: Map<Int, Set<String>>): Map<Int, Set<String>> {
        if (!replacesSetupSelection) return previous
        return (previous - bundles.map { it.uid }.toSet()) + editedBuilds.mapValues { (uid, build) ->
            previous[uid].orEmpty() + build
        }
    }

    // A reset owns the patch's deferred aliases, not its siblings' canonical settings.
    val optionResetScopes = bundles.filter { it.uid in resetBundles || it.uid in resetOptionPatches }
        .mapTo(mutableSetOf()) { it.uid to it.formFactor }
    val preserveOptionKeys = bundles.associate { it.uid to it.optionsToKeep(resetBundles, resetOptionPatches) }

    fun remainingPendingOptions(payload: PatchProfilePayload?): PatchProfilePayload? {
        if (payload == null || (resetBundles.isEmpty() && resetOptionPatches.isEmpty())) return payload
        val remaining = payload.bundles.mapNotNull { entry ->
            val uid = entry.bundleUid
            val keep = preserveOptionKeys[uid] ?: return@mapNotNull entry
            val keptOptions = when (uid) {
                in resetBundles -> entry.options.filterKeys(keep::contains)
                in resetOptionPatches -> entry.options - bundles.first { it.uid == uid }.resetOptionKeys(resetOptionPatches)
                else -> return@mapNotNull entry
            }
            if (keptOptions.isEmpty()) null else entry.copy(options = keptOptions)
        }
        return if (remaining.isEmpty()) null else payload.copy(bundles = remaining)
    }

    /** Only the bundles included in the overwrite inherit unresolved rows. */
    fun mergeProfile(
        previous: PatchProfilePayload,
        replacement: PatchProfilePayload,
        sources: ProfileSourceIndex,
    ): PatchProfilePayload {
        val stored = previous.bundles.groupBy(sources::resolveForEdit)
        return replacement.copy(bundles = replacement.bundles.map { fresh ->
            val uid = fresh.bundleUid
            // Profiles are explicit requests, not Room's per-build picker state. A known
            // sibling from a different build would block the APK used for this overwrite.
            val pending = preserveStoredKeys[uid] ?: return@map fresh
            val hidden = pending - bundles.first { it.uid == uid }.otherBuildPatches
            if (hidden.isEmpty()) return@map fresh
            val options = hidden.intersect(preserveOptionKeys[uid].orEmpty())
            stored[uid].orEmpty().fold(fresh) { current, old ->
                val patches = old.patches.filter(hidden::contains)
                val values = old.options.filterKeys(options::contains)
                if (patches.isEmpty() && values.isEmpty()) return@fold current
                val keptLabels = old.patchDisplayInfo.orEmpty().filterKeys(patches::contains)
                val keptOptions = old.optionDisplayInfo.orEmpty().filterKeys(values::containsKey)
                current.copy(
                    patches = (current.patches + patches).distinct(),
                    options = current.options + values.mapValues { (key, row) -> current.options[key].orEmpty() + row },
                    patchDisplayInfo = (current.patchDisplayInfo.orEmpty() + keptLabels).ifEmpty { null },
                    optionDisplayInfo = (current.optionDisplayInfo.orEmpty() + keptOptions.mapValues { (key, row) ->
                        current.optionDisplayInfo?.get(key).orEmpty() + row
                    }).ifEmpty { null },
                )
            }
        })
    }

    fun applyTo(previous: PatchSelection): PatchSelection? {
        if (!editsSelection) return previous.takeIf { edits != null || it.isNotEmpty() }
        if (edits == null) {
            return previous.mapValues { (uid, keys) -> keys.intersect(preserveStoredKeys[uid].orEmpty()) }
                .filterValues { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
        }
        val result = previous.toMutableMap()
        for (bundle in bundles) {
            val uid = bundle.uid
            val selected = edits[uid]
            // preserveStoredKeys already excludes reset aliases, but retains other APK builds.
            val pending = previous[uid].orEmpty().intersect(preserveStoredKeys[uid].orEmpty())
            if (pending.isNotEmpty()) result[uid] = selected.orEmpty() + pending
            else if (selected != null) result[uid] = selected
            else result.remove(uid)
        }
        return result
    }

    suspend fun persist(repository: PatchSelectionRepository, packageName: String, merged: PatchSelection?) {
        if (edits == null) {
            if (editsSelection) repository.resetSelectionForPackage(packageName, preserveStoredKeys, editedBuilds)
            return
        }
        val seen = bundles.associate { it.uid to it.patches.map(PatchInfo::name).toSet() }
        if (editsSelection) {
            repository.updateSelectionWithSeenPatches(
                packageName, merged.orEmpty(), seen, preserveStoredKeys, editedBuilds,
                recommendationBuilds = recommendationBuilds(packageName),
            )
        } else {
            repository.markPickerPatchesSeen(packageName, seen, preserveStoredKeys)
        }
    }
}

/** Only these options may be edited or passed to the worker for this APK. */
internal fun Options.visiblePickerOptions(
    bundles: List<PatchBundleInfo.Scoped>, resetScopes: Set<Pair<Int, String?>> = emptySet(),
): Options = buildMap {
    for (bundle in bundles) {
        val rows = this@visiblePickerOptions[bundle.uid] ?: continue
        val visible = bundle.resolveStoredOptions(rows)
        // An empty group replaces the destination's settings. Hidden rows alone are not a reset.
        val reset = (bundle.uid to bundle.formFactor) in resetScopes ||
            (rows.isEmpty() && resetScopes.none { it.first == bundle.uid })
        if (visible.isNotEmpty() || reset) put(bundle.uid, visible)
    }
}

internal data class PostRunOptionWrite(val rows: Options, val preserve: Map<Int, Set<String>>)

/** A rename defers the picker write until the output package is known. Its visible rows
 * include deselected patches and explicit resets that never went to the Morphe worker. */
internal fun Options.forPostRunSave(
    selection: PatchSelection,
    scoped: Map<Int, PatchBundleInfo.Scoped>,
    deferredPicker: Options = emptyMap(),
): PostRunOptionWrite {
    val rows = toMutableMap()
    val preserve = scoped.mapValues { (uid, bundle) ->
        val edits = deferredPicker[uid]?.takeIf { bundle.bundleType == PatchBundleType.MORPHE }
        if (edits != null) {
            val visible = bundle.resolveStoredOptions(edits)
            // A download can hide all of the edited rows. Only an explicit empty group is a reset.
            if (visible.isNotEmpty() || edits.isEmpty()) {
                rows[uid] = visible + this[uid].orEmpty()
                return@mapValues bundle.unresolvedMorpheOptionKeys
            }
        }
        bundle.optionKeysToPreserveAfterRun(selection[uid].orEmpty())
    }
    return PostRunOptionWrite(rows, preserve)
}

private fun PatchBundleInfo.Scoped.resetOptionKeys(resets: PatchSelection): Set<String> = buildSet {
    for (id in resets[uid].orEmpty()) {
        val patch = storedPatchIndex[id] ?: continue
        add(patch.name)
        for (alias in patch.formerMorpheIds + listOfNotNull(patch.legacyMorpheName)) {
            val owner = storedPatchIndex[alias]
            if (owner?.name == patch.name || (owner == null && alias in ambiguousMorpheNames)) add(alias)
        }
    }
}

private fun PatchBundleInfo.Scoped.optionsToKeep(resetBundles: Set<Int>, resets: PatchSelection) =
    if (uid in resetBundles) otherBuildPatches else unresolvedMorpheOptionKeys - resetOptionKeys(resets)

/** Replace visible values (including resets), without relinquishing an inactive build's inputs. */
internal fun Options.mergePickerEdits(
    edits: Options, bundles: List<PatchBundleInfo.Scoped>, resetBundles: Set<Int> = emptySet(),
    resetOptionPatches: PatchSelection = emptyMap(),
): Options {
    val byUid = bundles.associateBy { it.uid }
    val visible = edits.visiblePickerOptions(bundles).toMutableMap()
    for ((uid, previous) in this) {
        val bundle = byUid[uid]
        if (bundle == null) {
            visible[uid] = previous
        } else {
            val keep = bundle.optionsToKeep(resetBundles, resetOptionPatches)
            val hidden = previous.filterKeys { it in keep && it !in bundle.storedPatchIndex }
            // An empty enabled group records an explicit reset for the Room replacement write.
            visible[uid] = hidden + visible[uid].orEmpty()
        }
    }
    // Pending-only Room groups have no decoded row in either map, but still need clearing.
    for (uid in resetBundles + resetOptionPatches.keys) if (uid in byUid) visible.putIfAbsent(uid, emptyMap())
    return visible
}
