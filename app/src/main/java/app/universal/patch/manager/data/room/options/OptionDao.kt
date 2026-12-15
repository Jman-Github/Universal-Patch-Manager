package app.universal.patch.manager.data.room.options

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.MapColumn
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
abstract class OptionDao {
    @Transaction
    @Query(
        "SELECT patch_bundle, `group`, patch_name, `key`, value FROM option_groups" +
                " LEFT JOIN options ON uid = options.`group`" +
                " WHERE package_name = :packageName"
    )
    abstract suspend fun getOptions(packageName: String): Map<@MapColumn("patch_bundle") Int, List<Option>>

    @Transaction
    @Query(
        "SELECT package_name, `group`, patch_name, `key`, value FROM option_groups" +
                " LEFT JOIN options ON uid = options.`group`" +
                " WHERE patch_bundle = :bundleUid"
    )
    abstract suspend fun exportOptions(bundleUid: Int): Map<@MapColumn("package_name") String, List<Option>>

    @Query("SELECT uid FROM option_groups WHERE patch_bundle = :bundleUid AND package_name = :packageName")
    abstract suspend fun getGroupId(bundleUid: Int, packageName: String): Int?

    @Query("SELECT package_name FROM option_groups")
    abstract fun getPackagesWithOptions(): Flow<List<String>>

    @Query("SELECT value FROM options")
    abstract suspend fun getAllValues(): List<Option.SerializedValue>

    @Insert
    abstract suspend fun createOptionGroup(group: OptionGroup)

    @Query("DELETE FROM option_groups WHERE patch_bundle = :uid")
    abstract suspend fun resetOptionsForPatchBundle(uid: Int)

    @Query("DELETE FROM option_groups WHERE package_name = :packageName")
    abstract suspend fun resetOptionsForPackage(packageName: String)

    @Query(
        "DELETE FROM options WHERE `group` IN (" +
                "SELECT uid FROM option_groups WHERE patch_bundle = :bundleUid AND package_name = :packageName" +
                ") AND patch_name IN (:patchNames)"
    )
    abstract suspend fun removeOptionsForPatches(
        bundleUid: Int,
        packageName: String,
        patchNames: List<String>
    )

    @Query("DELETE FROM option_groups")
    abstract suspend fun reset()

    @Insert
    protected abstract suspend fun insertOptions(patches: List<Option>)

    @Query("DELETE FROM options WHERE `group` = :groupId")
    protected abstract suspend fun clearGroup(groupId: Int)

    @Query("SELECT DISTINCT patch_name FROM options WHERE `group` = :groupId")
    protected abstract suspend fun storedNames(groupId: Int): List<String>

    @Query("DELETE FROM options WHERE `group` = :groupId AND patch_name IN (:names)")
    protected abstract suspend fun clearPatches(groupId: Int, names: List<String>)

    @Transaction
    open suspend fun updateOptions(options: Map<Int, List<Option>>, preserve: Map<Int, Set<String>> = emptyMap()) =
        options.forEach { (groupId, options) ->
            val kept = preserve[groupId].orEmpty()
            if (kept.isEmpty()) {
                clearGroup(groupId)
            } else {
                // The preservation set includes aliases and can exceed SQLite's bind limit.
                // Chunk positive deletions, never a NOT IN list that could delete the next chunk.
                (storedNames(groupId) - kept).chunked(900).forEach { clearPatches(groupId, it) }
            }
            insertOptions(options.filter { it.patchName !in kept })
        }
}
