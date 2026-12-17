package app.universal.patch.manager.data.room.selection

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.MapColumn
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
abstract class SelectionDao {
    @Transaction
    @Query(
        "SELECT patch_bundle, patch_name FROM patch_selections" +
                " LEFT JOIN selected_patches ON uid = selected_patches.selection" +
                " WHERE package_name = :packageName"
    )
    abstract suspend fun getSelectedPatches(packageName: String): Map<@MapColumn("patch_bundle") Int, List<@MapColumn(
        "patch_name"
    ) String>>

    @Transaction
    @Query(
        "SELECT package_name, patch_name FROM patch_selections" +
                " LEFT JOIN selected_patches ON uid = selected_patches.selection" +
                " WHERE patch_bundle = :bundleUid"
    )
    abstract suspend fun exportSelection(bundleUid: Int): Map<@MapColumn("package_name") String, List<@MapColumn(
        "patch_name"
    ) String>>

    @Query("SELECT * FROM patch_selections WHERE patch_bundle = :bundleUid AND package_name = :packageName")
    abstract suspend fun getSelection(bundleUid: Int, packageName: String): PatchSelection?

    @Query("SELECT * FROM patch_selections WHERE package_name = :packageName AND edited_builds != '[]'")
    abstract suspend fun getScopedSelections(packageName: String): List<PatchSelection>

    @Query("SELECT * FROM patch_selections WHERE patch_bundle = :bundleUid AND edited_builds != '[]'")
    abstract suspend fun getScopedSelectionsForBundle(bundleUid: Int): List<PatchSelection>

    @Insert
    abstract suspend fun createSelection(selection: PatchSelection)

    @Update
    abstract suspend fun updateSelection(selection: PatchSelection)

    @Query("SELECT package_name FROM patch_selections")
    abstract fun getPackagesWithSelection(): Flow<List<String>>

    @Query("DELETE FROM patch_selections WHERE patch_bundle = :uid")
    abstract suspend fun resetForPatchBundle(uid: Int)

    @Query("DELETE FROM patch_selections WHERE package_name = :packageName")
    abstract suspend fun resetForPackage(packageName: String)

    @Query(
        "DELETE FROM patch_selections " +
                "WHERE package_name = :packageName AND patch_bundle IN (:bundleUids)"
    )
    abstract suspend fun clearSelectionsForBundles(packageName: String, bundleUids: Set<Int>)

    @Query("DELETE FROM patch_selections")
    abstract suspend fun reset()

    @Insert
    protected abstract suspend fun selectPatches(patches: List<SelectedPatch>)

    @Query("DELETE FROM selected_patches WHERE selection = :selectionId")
    protected abstract suspend fun clearSelection(selectionId: Int)

    @Transaction
    open suspend fun updateSelections(selections: Map<Int, Set<String>>) =
        selections.forEach { (selectionUid, patches) ->
            clearSelection(selectionUid)
            selectPatches(patches.map { SelectedPatch(selectionUid, it) })
        }

    @Query("SELECT patch_name FROM seen_patches WHERE patch_bundle = :bundleUid AND package_name = :packageName")
    abstract suspend fun getSeenPatches(packageName: String, bundleUid: Int): List<String>

    @Query("DELETE FROM seen_patches WHERE patch_bundle = :bundleUid AND package_name = :packageName")
    protected abstract suspend fun clearSeenPatches(packageName: String, bundleUid: Int)

    @Insert
    protected abstract suspend fun insertSeenPatches(patches: List<SeenPatch>)

    @Transaction
    open suspend fun updateSeenPatches(packageName: String, bundleUid: Int, patchNames: Set<String>) {
        clearSeenPatches(packageName, bundleUid)
        if (patchNames.isNotEmpty()) {
            insertSeenPatches(patchNames.map { SeenPatch(bundleUid, packageName, it) })
        }
    }
}
