package app.universal.patch.manager.data.room.apps.installed

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.MapColumn
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.util.PatchSelection
import kotlinx.coroutines.flow.Flow

@Dao
interface InstalledAppDao {
    @Query("SELECT * FROM installed_app ORDER BY sort_order ASC, current_package_name ASC")
    fun getAll(): Flow<List<InstalledApp>>

    @Query("SELECT * FROM applied_patch ORDER BY package_name, bundle, patch_name")
    fun observeAppliedPatches(): Flow<List<AppliedPatch>>

    @Query("SELECT * FROM installed_app")
    suspend fun getAllSnapshot(): List<InstalledApp>

    @Query("SELECT * FROM installed_app WHERE current_package_name = :packageName")
    suspend fun get(packageName: String): InstalledApp?

    @Query("SELECT * FROM installed_app WHERE install_type = :installType")
    suspend fun getByInstallType(installType: InstallType): List<InstalledApp>

    @Query("SELECT sort_order FROM installed_app WHERE current_package_name = :packageName")
    suspend fun getSortOrder(packageName: String): Int?

    @Query("SELECT MAX(sort_order) FROM installed_app")
    suspend fun getMaxSortOrder(): Int?

    @Query("UPDATE installed_app SET sort_order = :sortOrder WHERE current_package_name = :packageName")
    suspend fun updateSortOrder(packageName: String, sortOrder: Int)

    @Query("UPDATE installed_app SET selection_payload = :payload WHERE current_package_name = :packageName")
    suspend fun updateSelectionPayload(packageName: String, payload: PatchProfilePayload)

    // A repair may change only applied_patch while the archive is being read.
    // Check the parent and write only archive metadata in the same transaction.
    @Transaction
    suspend fun reconcileSavedArchive(expected: InstalledApp, version: String, versionCode: Long?): Boolean {
        if (expected.installType != InstallType.SAVED && expected.installType != InstallType.MOUNT) return false
        val key = expected.currentPackageName
        if (get(key)?.copy(sortOrder = expected.sortOrder) != expected) return false
        return updateSavedArchive(key, version, versionCode) == 1
    }

    @Query(
        """UPDATE installed_app SET version = :version, version_code = :versionCode,
            install_type = 'SAVED',
            custom_installer_package_name = CASE WHEN install_type = 'MOUNT' THEN NULL ELSE custom_installer_package_name END
            WHERE current_package_name = :packageName"""
    )
    suspend fun updateSavedArchive(packageName: String, version: String, versionCode: Long?): Int

    @Query("UPDATE installed_app SET version_code = :versionCode WHERE current_package_name = :packageName AND version = :version AND version_code IS NULL")
    suspend fun rememberVersionCode(packageName: String, version: String, versionCode: Long)

    @Query("UPDATE installed_app SET repatch_source_path = NULL WHERE repatch_source_path IS NOT NULL")
    suspend fun clearRepatchSourcePaths()

    @Query(
        "SELECT bundle, patch_name FROM applied_patch" +
                " WHERE package_name = :packageName"
    )
    suspend fun getPatchesSelection(packageName: String): Map<@MapColumn("bundle") Int, List<@MapColumn(
        "patch_name"
    ) String>>

    @Transaction
    suspend fun upsertApp(installedApp: InstalledApp, appliedPatches: List<AppliedPatch>) {
        upsertApp(installedApp)
        deleteAppliedPatches(installedApp.currentPackageName)
        if (appliedPatches.isEmpty()) return

        // Missing sources stay in the payload for repair. Check foreign keys in the same transaction.
        val liveBundleIds = getBundleUids().toHashSet()
        insertAppliedPatches(appliedPatches.filter { it.bundle in liveBundleIds })
    }

    // A repair edits source identities only. Do not recreate a removed app or replace newer edits.
    @Transaction
    suspend fun repairSavedSelection(
        expectedApp: InstalledApp,
        expectedSelection: PatchSelection,
        payload: PatchProfilePayload,
        selection: PatchSelection,
    ): Boolean {
        val key = expectedApp.currentPackageName
        if (expectedApp.installType != InstallType.SAVED || get(key) != expectedApp) return false
        if (getPatchesSelection(key).mapValues { it.value.toSet() } != expectedSelection) return false
        if (!getBundleUids().containsAll(selection.keys)) return false

        val patches = selection.flatMap { (uid, names) -> names.map { AppliedPatch(key, uid, it) } }
        updateSelectionPayload(key, payload)
        deleteAppliedPatches(key)
        if (patches.isNotEmpty()) insertAppliedPatches(patches)
        return true
    }

    @Query("SELECT uid FROM patch_bundles")
    suspend fun getBundleUids(): List<Int>

    @Upsert
    suspend fun upsertApp(installedApp: InstalledApp)

    @Insert
    suspend fun insertAppliedPatches(appliedPatches: List<AppliedPatch>)

    @Query("DELETE FROM applied_patch WHERE package_name = :packageName")
    suspend fun deleteAppliedPatches(packageName: String)

    @Query("DELETE FROM installed_app WHERE install_type = :installType")
    suspend fun deleteByInstallType(installType: InstallType)

    @Delete
    suspend fun delete(installedApp: InstalledApp)
}
