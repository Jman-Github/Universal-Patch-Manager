package app.universal.patch.manager.data.room

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.universal.patch.manager.data.room.apps.installed.AppliedPatch
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.bundles.PatchBundleEntity
import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.LocalPatchBundle
import app.universal.patch.manager.domain.repository.remapAndExtractSelection
import app.universal.patch.manager.domain.repository.repairAppliedSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledAppDaoTest {
    @Test fun archiveReconciliationKeepsOverlapRepairAndReorderButRejectsReplacements() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.installedAppDao()
            val pkg = "saved.app"
            val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(9, listOf("X"), emptyMap())))
            val app = InstalledApp(pkg, pkg, "1", InstallType.SAVED, 0, payload, versionCode = 100L)
            val stored = mapOf(7 to setOf("X"), 9 to setOf("X"))
            for (uid in stored.keys) {
                db.patchBundleDao().upsert(PatchBundleEntity(
                    uid = uid, name = "Source $uid", source = Source.Local, autoUpdate = false, sortOrder = uid
                ))
            }
            dao.upsertApp(app, stored.keys.map { AppliedPatch(pkg, it, "X") })
            assertTrue(dao.repairSavedSelection(app, stored, payload, mapOf(9 to setOf("X"))))
            dao.updateSortOrder(pkg, 3)
            assertTrue(dao.reconcileSavedArchive(app, "1", 200L))
            val corrected = app.copy(sortOrder = 3, versionCode = 200L)
            assertEquals(corrected, dao.get(pkg))
            assertEquals(mapOf(9 to listOf("X")), dao.getPatchesSelection(pkg))

            assertFalse(dao.reconcileSavedArchive(app, "2", null))
            val replacement = corrected.copy(createdAt = corrected.createdAt + 1)
            dao.upsertApp(replacement)
            assertFalse(dao.reconcileSavedArchive(corrected, "2", null))
            assertEquals(replacement, dao.get(pkg))
            val mount = replacement.copy(installType = InstallType.MOUNT, customInstallerPackageName = "installer")
            dao.upsertApp(mount)
            assertTrue(dao.reconcileSavedArchive(mount, "2", null))
            assertEquals(replacement.copy(version = "2", versionCode = null), dao.get(pkg))
            assertEquals(mapOf(9 to listOf("X")), dao.getPatchesSelection(pkg))
        } finally {
            db.close()
        }
    }

    @Test fun repairAfterInputCleanupOnlyUpdatesAnUnchangedSavedSelection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.installedAppDao()
            val pkg = "saved.app"
            val row = PatchProfilePayload.Bundle(7, listOf("Applied"), emptyMap(), sourceName = "Old")
            val original = PatchProfilePayload(listOf(row),
                PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true), patchedAt = 123L)
            val app = InstalledApp(pkg, "original.app", "1", InstallType.SAVED, 3, original,
                createdAt = 456L, customInstallerPackageName = "custom.installer", repatchSourcePath = null,
                useMount = true, versionCode = 42L)
            for (uid in listOf(7, 8)) {
                db.patchBundleDao().upsert(PatchBundleEntity(
                    uid = uid, name = "Source $uid", source = Source.Local, autoUpdate = false, sortOrder = uid
                ))
            }
            val stored = mapOf(7 to setOf("Extra"))
            dao.upsertApp(app, listOf(AppliedPatch(pkg, 7, "Extra")))
            val repaired = original.copy(bundles = listOf(row.copy(bundleUid = 8, sourceName = "Source 8")))
            val updated = mapOf(8 to setOf("Applied", "Extra"))

            assertFalse(dao.repairSavedSelection(app.copy(versionCode = 41L), stored, repaired, updated))
            assertFalse(dao.repairSavedSelection(app, emptyMap(), repaired, updated))
            assertFalse(dao.repairSavedSelection(app, stored, repaired, mapOf(9 to setOf("Extra"))))
            assertEquals(app, dao.get(pkg))
            assertEquals(stored, dao.getPatchesSelection(pkg).mapValues { it.value.toSet() })

            assertTrue(dao.repairSavedSelection(app, stored, repaired, updated))
            assertFalse(dao.repairSavedSelection(app, stored, original, stored))
            assertEquals(app.copy(selectionPayload = repaired), dao.get(pkg))
            assertEquals(updated, dao.getPatchesSelection(pkg).mapValues { it.value.toSet() })
        } finally {
            db.close()
        }
    }

    @Test fun repairingOneMissingSourceKeepsTheOtherInThePayloadOnly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.installedAppDao()
            val pkg = "test.app"
            val original = PatchProfilePayload(listOf(
                PatchProfilePayload.Bundle(10, listOf("First"), emptyMap(), sourceEndpoint = "https://example.test/first"),
                PatchProfilePayload.Bundle(20, listOf("Second"), emptyMap(), sourceEndpoint = "https://example.test/second"),
            ))
            val app = InstalledApp(pkg, pkg, "1", InstallType.SAVED, 0, selectionPayload = original)
            dao.upsertApp(app)

            val target = LocalPatchBundle("Replacement", 30, null, null, null, null,
                context.cacheDir.resolve("saved-app-repair"), true)
            val sources = listOf(target)
            db.patchBundleDao().upsert(PatchBundleEntity(
                uid = target.uid, name = target.name, source = Source.Local, autoUpdate = false, sortOrder = 0
            ))
            val repaired = original.repairAppliedSource(10, target, sources)
            val selection = repaired.remapAndExtractSelection(sources, emptyMap()).second
            val rows = selection.flatMap { (uid, patches) -> patches.map { AppliedPatch(pkg, uid, it) } }
            dao.upsertApp(app.copy(selectionPayload = repaired), rows)

            assertEquals(mapOf(30 to listOf("First")), dao.getPatchesSelection(pkg))
            val restored = requireNotNull(dao.get(pkg)?.selectionPayload)
            assertEquals(repaired, restored)
            assertEquals(mapOf(30 to setOf("First"), 20 to setOf("Second")),
                restored.remapAndExtractSelection(sources, emptyMap()).second)
        } finally {
            db.close()
        }
    }
}
