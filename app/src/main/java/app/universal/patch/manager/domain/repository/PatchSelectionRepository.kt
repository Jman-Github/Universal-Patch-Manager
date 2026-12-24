package app.universal.patch.manager.domain.repository

import androidx.room.withTransaction
import app.universal.patch.manager.data.room.AppDatabase
import app.universal.patch.manager.data.room.AppDatabase.Companion.generateUid
import app.universal.patch.manager.data.room.selection.PatchSelection
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map

class PatchSelectionRepository(private val db: AppDatabase) {
    private val dao = db.selectionDao()
    private val resetEventsFlow = MutableSharedFlow<ResetEvent>(extraBufferCapacity = 4)
    val resetEvents: SharedFlow<ResetEvent> = resetEventsFlow.asSharedFlow()

    private suspend fun getOrCreateSelection(
        bundleUid: Int, packageName: String, editedBuild: String?, recommendationBuilds: Set<String> = emptySet(),
    ): Int {
        val previous = dao.getSelection(bundleUid, packageName)
        val group = previous ?: PatchSelection(generateUid(), bundleUid, packageName)
        // An APK edit adds one build. A whole-request save replaces ownership along with the IDs.
        val builds = if (editedBuild == null) recommendationBuilds else group.editedBuilds + editedBuild
        val updated = group.copy(editedBuilds = builds)
        if (previous == null) dao.createSelection(updated) else if (updated != previous) dao.updateSelection(updated)
        return group.uid
    }

    internal suspend fun getPickerSelection(packageName: String) = db.withTransaction {
        val builds = dao.getScopedSelections(packageName).associate { it.patchBundle to it.editedBuilds }
        getSelection(packageName) to builds
    }

    suspend fun getSelection(packageName: String): Map<Int, Set<String>> =
        dao.getSelectedPatches(packageName)
            .mapValues { it.value.toSet() }
            .filterValues { it.isNotEmpty() }

    suspend fun updateSelectionWithSeenPatches(
        packageName: String,
        selection: Map<Int, Set<String>>,
        patchesByBundle: Map<Int, Set<String>>,
        preserve: Map<Int, Set<String>> = emptyMap(),
        editedBuilds: Map<Int, String> = emptyMap(),
        recommendationBuilds: Map<Int, Set<String>> = emptyMap(),
    ) = db.withTransaction {
        // The caller only owns bundles in its snapshot; disabled sources are not deletions.
        val selected = selection.filterKeys(patchesByBundle::containsKey).toMutableMap()
        val seen = patchesByBundle.toMutableMap()
        if (preserve.isNotEmpty()) {
            val previous = getSelection(packageName)
            preserve.filterKeys(patchesByBundle::containsKey).forEach { (uid, hidden) ->
                val kept = previous[uid].orEmpty().intersect(hidden)
                if (kept.isNotEmpty()) selected[uid] = selected[uid].orEmpty() + kept
                seen[uid] = seen[uid].orEmpty() + getSeenPatches(packageName, uid).orEmpty().intersect(hidden)
            }
        }
        val nonEmpty = selected.filterValues { it.isNotEmpty() }
        val cleared = patchesByBundle.keys - nonEmpty.keys
        if (cleared.isNotEmpty()) dao.clearSelectionsForBundles(packageName, cleared)
        dao.updateSelections(nonEmpty.mapKeys { (uid, _) ->
            getOrCreateSelection(uid, packageName, editedBuilds[uid], recommendationBuilds[uid].orEmpty())
        })
        seen.forEach { (bundleUid, patchNames) ->
            dao.updateSeenPatches(packageName, bundleUid, patchNames)
        }
    }

    // Reviewing new patches must not replace the selection or its per-build ownership.
    internal suspend fun markPickerPatchesSeen(
        packageName: String, visible: Map<Int, Set<String>>, preserve: Map<Int, Set<String>>,
    ) = db.withTransaction {
        for ((uid, names) in visible) {
            val hidden = preserve[uid].orEmpty()
            val retained = if (hidden.isEmpty()) emptySet()
                else getSeenPatches(packageName, uid).orEmpty().intersect(hidden)
            dao.updateSeenPatches(packageName, uid, names + retained)
        }
    }

    suspend fun getSeenPatches(packageName: String, bundleUid: Int): Set<String>? {
        val patches = dao.getSeenPatches(packageName, bundleUid)
        return patches.takeIf { it.isNotEmpty() }?.toSet()
    }

    fun getPackagesWithSavedSelection() =
        dao.getPackagesWithSelection().map(Iterable<String>::toSet).distinctUntilChanged()

    suspend fun resetSelectionForPackage(
        packageName: String,
        preserve: Map<Int, Set<String>> = emptyMap(),
        editedBuilds: Map<Int, String> = emptyMap(),
    ) {
        val cleared = db.withTransaction {
            // Reset every source, including disabled ones. Only Room knows which other builds were saved.
            val previous = if (preserve.isEmpty()) emptyMap() else dao.getSelectedPatches(packageName)
            val kept = previous.mapValues { (uid, keys) -> keys.intersect(preserve[uid].orEmpty()) }
                .filterValues { it.isNotEmpty() }
            if (kept.isEmpty()) {
                dao.resetForPackage(packageName)
            } else {
                (previous.keys - kept.keys).chunked(900).forEach {
                    dao.clearSelectionsForBundles(packageName, it.toSet())
                }
                dao.updateSelections(kept.mapKeys { (uid, _) -> getOrCreateSelection(uid, packageName, editedBuilds[uid]) })
            }
            kept.isEmpty()
        }
        if (cleared) resetEventsFlow.emit(ResetEvent.Package(packageName))
    }

    suspend fun resetSelectionForPatchBundle(uid: Int) {
        dao.resetForPatchBundle(uid)
        resetEventsFlow.emit(ResetEvent.Bundle(uid))
    }

    suspend fun reset() {
        dao.reset()
        resetEventsFlow.emit(ResetEvent.All)
    }

    suspend fun export(bundleUid: Int) = db.withTransaction {
        val selection = dao.exportSelection(bundleUid)
        val editedBuilds = dao.getScopedSelectionsForBundle(bundleUid)
            .filter { !selection[it.packageName].isNullOrEmpty() }
            .associate { it.packageName to it.editedBuilds }
        selection to editedBuilds
    }

    suspend fun import(
        bundleUid: Int,
        selection: SerializedSelection,
        editedBuilds: Map<String, Set<String>> = emptyMap(),
    ) {
        db.withTransaction {
            dao.resetForPatchBundle(bundleUid)
            dao.updateSelections(selection.entries.associate { (packageName, patches) ->
                val uid = generateUid()
                val builds = if (patches.isEmpty()) emptySet() else editedBuilds[packageName].orEmpty()
                dao.createSelection(PatchSelection(uid, bundleUid, packageName, builds))
                uid to patches.toSet()
            })
        }
        resetEventsFlow.emit(ResetEvent.Bundle(bundleUid))
    }

    sealed interface ResetEvent {
        data object All : ResetEvent
        data class Package(val packageName: String) : ResetEvent
        data class Bundle(val bundleUid: Int) : ResetEvent
    }
}

/**
 * A [Map] of package name -> selected patches.
 */
typealias SerializedSelection = Map<String, List<String>>
