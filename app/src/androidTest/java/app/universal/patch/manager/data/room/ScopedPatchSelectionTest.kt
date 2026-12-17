package app.universal.patch.manager.data.room

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.universal.patch.manager.data.room.bundles.PatchBundleEntity
import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.options.OptionGroup
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.domain.repository.optionKeysToPreserveAfterRun
import app.universal.patch.manager.domain.repository.resolveWorkerOptions
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInstallerType
import app.universal.patch.manager.patcher.patch.forEditedBuilds
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.ui.viewmodel.PickerSelectionEdit
import app.universal.patch.manager.ui.viewmodel.recommendationSelection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScopedPatchSelectionTest {
    @Test fun pickerSavePreservesOrReplacesPendingMorpheNamesInRoom() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
        try {
            val pkg = "test.app"
            val repo = PatchSelectionRepository(db)
            db.patchBundleDao().upsert(PatchBundleEntity(uid = 1, name = "bundle", source = Source.Local,
                autoUpdate = false, sortOrder = 1))
            val rows = listOf("MOBILE", "TV").map { variant -> mapOf(
                "name" to "Ads", "selectionId" to variant,
                "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to variant)),
            ) } + mapOf("name" to "Common")
            val global = PatchBundleInfo.Global("bundle", null, 1, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, rows).patches)
            val unknown = listOf(global.forPackage(pkg, null))
            val saved = mapOf(1 to setOf("Common", "Ads"))
            val visible = mapOf(1 to setOf("Common"))
            repo.updateSelectionWithSeenPatches(pkg, saved, saved)

            // Even a pending key owned by Room but absent from the picker input must survive.
            val edit = PickerSelectionEdit(visible, unknown)
            edit.persist(repo, pkg, edit.applyTo(visible))
            assertEquals(saved, repo.getSelection(pkg))
            assertEquals(setOf("Common", "TV"), global.forPackage(pkg, null, apkFormFactor = "TV")
                .resolveStoredSelection(repo.getSelection(pkg).getValue(1)))

            val phone = PickerSelectionEdit(mapOf(1 to setOf("MOBILE")), unknown)
            phone.persist(repo, pkg, phone.applyTo(saved))
            assertEquals(mapOf(1 to setOf("MOBILE")), repo.getSelection(pkg))

            repo.updateSelectionWithSeenPatches(pkg, saved, saved)
            val reset = PickerSelectionEdit(visible, unknown, resetBundles = setOf(1))
            reset.persist(repo, pkg, reset.applyTo(saved))
            assertEquals(visible, repo.getSelection(pkg))

            val tv = listOf(global.forPackage(pkg, null, apkFormFactor = "TV"))
            val both = mapOf(1 to setOf("MOBILE", "TV", "Common"))
            repo.updateSelectionWithSeenPatches(pkg, both, both)
            val commonOnly = PickerSelectionEdit(visible, tv)
            commonOnly.persist(repo, pkg, commonOnly.applyTo(both))
            val (reopened, builds) = PatchSelectionRepository(db).getPickerSelection(pkg)
            assertEquals(mapOf(1 to setOf("MOBILE", "Common")), reopened)
            assertEquals(false, reopened.needsMatchingMorpheBuild(tv, builds))
            assertEquals(visible[1], tv.single().resolveStoredSelection(reopened.getValue(1)))
            val (backup, scopes) = repo.export(1)
            assertEquals(mapOf(pkg to setOf("TV")), scopes)
            db.selectionDao().updateSeenPatches(pkg, 1, setOf("Common", "MOBILE"))
            val reviewed = PickerSelectionEdit(visible, tv, initialSelection = visible)
            reviewed.persist(repo, pkg, reviewed.applyTo(reopened))
            assertEquals(setOf("TV", "MOBILE", "Common"), repo.getSeenPatches(pkg, 1))
            assertEquals(reopened to builds, repo.getPickerSelection(pkg))
            val optionsOnly = PickerSelectionEdit(reopened.toMap(), unknown, initialSelection = reopened)
            optionsOnly.persist(repo, pkg, optionsOnly.applyTo(reopened))
            assertEquals(reopened to builds, PatchSelectionRepository(db).getPickerSelection(pkg))
            val explicit = PickerSelectionEdit(reopened, unknown)
            explicit.persist(repo, pkg, reopened)
            assertEquals(true, reopened.needsMatchingMorpheBuild(tv, repo.getPickerSelection(pkg).second))

            repo.import(1, backup + ("empty.app" to emptyList()), scopes + mapOf(
                "empty.app" to setOf("TV"), "orphan.app" to setOf("TV")
            ))
            val (restored, restoredBuilds) = repo.getPickerSelection(pkg)
            assertEquals(reopened, restored)
            assertEquals(builds, restoredBuilds)
            assertEquals(false, restored.needsMatchingMorpheBuild(tv, restoredBuilds))
            assertNull(db.selectionDao().getSelection(1, "orphan.app"))
            assertEquals(emptySet<String>(), db.selectionDao().getSelection(1, "empty.app")?.editedBuilds.orEmpty())

            repo.import(1, backup)
            val (legacy, legacyBuilds) = repo.getPickerSelection(pkg)
            assertEquals(reopened, legacy)
            assertEquals(emptyMap<Int, Set<String>>(), legacyBuilds)
            assertEquals(true, legacy.needsMatchingMorpheBuild(tv, legacyBuilds))

            db.patchBundleDao().upsert(PatchBundleEntity(uid = 2, name = "second", source = Source.Local,
                autoUpdate = false, sortOrder = 2))
            val recommended = mapOf(2 to setOf("Common"))
            val second = unknown.single().copy(uid = 2)
            val switched = PickerSelectionEdit(recommended, unknown + second, initialSelection = recommended,
                previousState = second.recommendationSelection(recommended.getValue(2), false))
            switched.persist(repo, pkg, switched.applyTo(recommended))
            assertEquals(recommended, PatchSelectionRepository(db).getSelection(pkg))

            // Different names rule out the legacy sibling fallback. Bundle 2 is now inactive.
            val factors = setOf("MOBILE", "TV")
            val split = global.copy(patches = BundleMetadata(PatchBundleType.MORPHE, factors.map { build -> mapOf(
                "name" to "default-$build", "use" to true,
                "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to build)),
            ) }).patches)
            val picker = listOf(split.forPackage(pkg, null))
            val implicit = picker.single().recommendationSelection(emptySet(), false)
            val defaults = implicit.patches(picker, false, PatchInstallerType.STANDARD, true, false)
            assertEquals(mapOf(1 to setOf("default-MOBILE", "default-TV")), defaults)
            val save = PickerSelectionEdit(defaults, picker, initialSelection = defaults, previousState = implicit)
            save.persist(repo, pkg, save.applyTo(implicit.patchSelection))
            val (stored, owners) = PatchSelectionRepository(db).getPickerSelection(pkg)
            assertEquals(defaults + recommended, stored)
            assertEquals(mapOf(1 to factors), owners)
            assertEquals(defaults[1], repo.getSeenPatches(pkg, 1))
            for (build in factors) {
                val scope = listOf(split.forPackage(pkg, null, apkFormFactor = build))
                assertEquals(false, stored.needsMatchingMorpheBuild(scope, owners))
                assertEquals(recommended + (1 to setOf("default-$build")), stored.forEditedBuilds(scope, owners))
            }

            val replace = PickerSelectionEdit(defaults, picker, resetBundles = setOf(1), initialSelection = defaults,
                previousState = implicit, previousBuilds = owners)
            replace.persist(repo, pkg, replace.applyTo(stored))
            val (explicitIds, explicitOwners) = PatchSelectionRepository(db).getPickerSelection(pkg)
            assertEquals(stored, explicitIds)
            assertEquals(emptyMap<Int, Set<String>>(), explicitOwners)
            val tvScope = listOf(split.forPackage(pkg, null, apkFormFactor = "TV"))
            assertEquals(true, explicitIds.needsMatchingMorpheBuild(tvScope, explicitOwners))
        } finally {
            db.close()
        }
    }

    @Test fun savingWorkerOptionsRetainsTheDeselectedPatchInRoom() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.patchBundleDao().upsert(PatchBundleEntity(uid = 1, name = "bundle", source = Source.Local,
                autoUpdate = false, sortOrder = 1))
            val rows = listOf("A", "B").map { name -> mapOf("name" to name,
                "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String"))) }
            val bundle = PatchBundleInfo.Global("bundle", null, 1, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, rows).patches).forPackage("test.app", null)
            val dao = db.optionDao()
            dao.createOptionGroup(OptionGroup(7, 1, "test.app"))
            fun option(name: String, value: Any?) = Option(7, name, "color", Option.SerializedValue.fromValue(value))
            dao.updateOptions(mapOf(7 to listOf(option("A", "old"), option("B", "saved"))))
            val raw = mapOf(1 to mapOf("A" to mapOf("color" to "new"), "B" to mapOf("color" to "saved")))
            val selected = setOf("A")
            val worker = null.resolveWorkerOptions(raw, mapOf(1 to selected), mapOf(1 to bundle)).getValue(1)
            assertEquals(selected, worker.keys)
            dao.updateOptions(mapOf(7 to worker.map { (name, values) -> option(name, values["color"]) }),
                mapOf(7 to bundle.optionKeysToPreserveAfterRun(selected)))
            assertEquals(setOf(option("A", "new"), option("B", "saved")), dao.getOptions("test.app").getValue(1).toSet())

            val extra = List(1_200) { option("extra$it", "old") }
            dao.updateOptions(mapOf(7 to extra + option("B", "saved")))
            val keep = (1..1_200).mapTo(mutableSetOf()) { "alias$it" } + "B"
            dao.updateOptions(mapOf(7 to listOf(option("A", "new"))), mapOf(7 to keep))
            assertEquals(setOf(option("A", "new"), option("B", "saved")), dao.getOptions("test.app").getValue(1).toSet())
        } finally {
            db.close()
        }
    }

    @Test fun editingOneSourceDoesNotResetAnInactiveSource() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
        try {
            val repo = PatchSelectionRepository(db)
            for (uid in 1..2) db.patchBundleDao().upsert(PatchBundleEntity(
                uid = uid, name = "bundle$uid", source = Source.Local, autoUpdate = false, sortOrder = uid
            ))
            val pkg = "test.app"
            val both = mapOf(1 to setOf("a"), 2 to setOf("b"))
            repo.updateSelectionWithSeenPatches(pkg, both, both + (2 to setOf("b", "unselected")))
            val edit = mapOf(1 to setOf("new"))
            repo.updateSelectionWithSeenPatches(pkg, edit, edit)
            assertEquals(edit + (2 to setOf("b")), repo.getSelection(pkg))
            assertEquals(setOf("b", "unselected"), repo.getSeenPatches(pkg, 2))

            // Empty selections clear the visible group, not the whole package.
            repo.updateSelectionWithSeenPatches(pkg, emptyMap(), edit)
            repo.updateSelectionWithSeenPatches(pkg, emptyMap(), emptyMap())
            assertEquals(mapOf(2 to setOf("b")), repo.getSelection(pkg))
            assertEquals(setOf("new"), repo.getSeenPatches(pkg, 1))
            assertEquals(setOf("b", "unselected"), repo.getSeenPatches(pkg, 2))
            // Saving only options in default mode has no authority to clear the inactive source.
            val info = PatchBundleInfo.Global("visible", null, 1, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "new"))).patches)
            val visible = listOf(info.forPackage(pkg, null))
            val optionsOnly = PickerSelectionEdit(null, visible)
            optionsOnly.persist(repo, pkg, optionsOnly.applyTo(emptyMap()))
            assertEquals(mapOf(2 to setOf("b")), repo.getSelection(pkg))
            assertEquals(setOf("b", "unselected"), repo.getSeenPatches(pkg, 2))

            val variants = listOf("TV", "MOBILE").map { build -> mapOf(
                "name" to "Ads", "selectionId" to build,
                "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to build))
            ) }
            val tv = info.copy(patches = BundleMetadata(PatchBundleType.MORPHE, variants).patches)
                .forPackage(pkg, null, apkFormFactor = "TV")
            val allDefaults = PickerSelectionEdit(null, listOf(tv), resetBundles = setOf(1))
            // The metadata allows hidden choices, but none are actually saved on the first reset.
            allDefaults.persist(repo, pkg, allDefaults.applyTo(emptyMap()))
            assertEquals(emptyMap<Int, Set<String>>(), repo.getSelection(pkg))
            val mixed = mapOf(1 to setOf("MOBILE", "TV"), 2 to setOf("b"))
            repo.updateSelectionWithSeenPatches(pkg, mixed, mixed)
            val tvOptions = PickerSelectionEdit(null, listOf(tv))
            tvOptions.persist(repo, pkg, tvOptions.applyTo(mapOf(1 to setOf("MOBILE"))))
            assertEquals(mixed to emptyMap<Int, Set<String>>(), repo.getPickerSelection(pkg))
            // Room may hold a phone choice even when the picker was opened on a profile.
            allDefaults.persist(repo, pkg, allDefaults.applyTo(emptyMap()))
            val (kept, builds) = repo.getPickerSelection(pkg)
            assertEquals(mapOf(1 to setOf("MOBILE")), kept)
            assertEquals(setOf("TV"), builds[1])
            repo.updateSelectionWithSeenPatches(pkg, mixed, mixed, editedBuilds = mapOf(1 to "MOBILE"))
            allDefaults.persist(repo, pkg, allDefaults.applyTo(mixed))
            assertEquals(kept to mapOf(1 to setOf("MOBILE", "TV")), repo.getPickerSelection(pkg))
            repo.updateSelectionWithSeenPatches(pkg, both, both)

            // An explicit package-wide return to defaults is still a reset.
            val reset = PickerSelectionEdit(null, visible, resetBundles = setOf(1))
            reset.persist(repo, pkg, reset.applyTo(emptyMap()))
            assertEquals(emptyMap<Int, Set<String>>(), repo.getSelection(pkg))
        } finally {
            db.close()
        }
    }
}
