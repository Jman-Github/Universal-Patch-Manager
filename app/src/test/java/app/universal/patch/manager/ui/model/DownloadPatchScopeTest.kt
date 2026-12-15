package app.universal.patch.manager.ui.model

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.ManualBatchPatchEntry
import app.universal.patch.manager.domain.batch.requestedConfiguration
import app.universal.patch.manager.domain.batch.selectionForInput
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleInfo.Extensions.selectsPackageRename
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInstallerType
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.ui.viewmodel.PatcherRunConfigurationSnapshot
import app.universal.patch.manager.ui.viewmodel.PatcherRunOptionValue
import app.universal.patch.manager.ui.viewmodel.PickerSelectionEdit
import app.universal.patch.manager.ui.viewmodel.SelectionState
import app.universal.patch.manager.ui.viewmodel.afterRecommendationCleared
import app.universal.patch.manager.ui.viewmodel.downloadPatchScope
import app.universal.patch.manager.ui.viewmodel.forCurrentBuild
import app.universal.patch.manager.ui.viewmodel.mergePickerEdits
import app.universal.patch.manager.ui.viewmodel.recommendationSelection
import app.universal.patch.manager.ui.viewmodel.visiblePickerOptions
import app.universal.patch.manager.util.Options
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class DownloadPatchScopeTest {
    private val metadata = BundleMetadata(PatchBundleType.MORPHE, listOf("MOBILE", "TV").flatMap { build ->
        listOf(build to true, "custom-$build" to false).map { (name, use) ->
            mapOf(
                "name" to name, "use" to use,
                "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to build)),
            )
        }
    })

    private fun bundles(build: String?, source: BundleMetadata = metadata) = listOf(1, 2).associateWith { uid ->
        PatchBundleInfo.Global("Bundle $uid", null, uid, PatchBundleType.MORPHE, true, source.patches)
            .forPackage("pkg", "1", apkFormFactor = build)
    }

    private val tv = bundles("TV")
    private val reset = PickerSelectionEdit(null, tv.values.toList(), resetBundles = tv.keys)
    private val builds = reset.updatedBuilds(emptyMap())
    private val recommendation = DownloadPatchScope(editedBuilds = builds, limitDefaultsToRequestedBundles = true)
    private val phone = mapOf(1 to setOf("MOBILE"))
    private val tvDefaults = mapOf(1 to setOf("TV"), 2 to setOf("TV"))

    private fun SelectionState.active(scope: Map<Int, PatchBundleInfo.Scoped>, edits: Map<Int, Set<String>>) =
        scope.values.toList().let { bundles ->
            forCurrentBuild(bundles, edits).patches(bundles, false, PatchInstallerType.STANDARD, true, false)
        }

    @Test fun attachedRecommendationKeepsCustomChoicesInBothSwitchDirections() {
        val mobile = bundles("MOBILE")
        val onPhone = mapOf(1 to setOf("custom-MOBILE"))
        val onTv = mapOf(1 to setOf("custom-TV"))
        val firstEdit = PickerSelectionEdit(onPhone, mobile.values.toList())
        val secondEdit = PickerSelectionEdit(onTv, tv.values.toList())
        val choices = requireNotNull(secondEdit.applyTo(requireNotNull(firstEdit.applyTo(emptyMap()))))
        val edits = secondEdit.updatedBuilds(firstEdit.updatedBuilds(emptyMap()))
        assertEquals(setOf("MOBILE", "TV"), edits[1])
        for ((start, other) in listOf(mobile to tv, tv to mobile)) {
            val chosen = start.getValue(1).recommendationSelection(choices.getValue(1), false)
            assertEquals(choices, chosen.patchSelection)
            for (scope in listOf(start, other, start)) {
                assertEquals(if (scope == mobile) onPhone else onTv, chosen.active(scope, edits))
            }
            val visible = chosen.active(start, edits)
            val save = PickerSelectionEdit(visible, start.values.toList(), initialSelection = visible,
                previousState = chosen, previousBuilds = edits)
            assertEquals(emptyMap(), save.recommendationBuilds("pkg"))
            assertEquals(true, save.editsSelection)
            val merged = save.applyTo(chosen.patchSelection)
            assertEquals(choices, merged)
            assertEquals(chosen.copy(unsavedRecommendation = false), save.setupAfterSave(chosen, merged))
            assertEquals(edits, save.updatedBuilds(edits))
        }
    }

    @Test fun attachedScopedResetUsesOnlyTheRecommendedDefaultsAndKeepsTheOtherBuild() {
        val mobile = bundles("MOBILE")
        val retained = requireNotNull(reset.applyTo(mapOf(1 to setOf("custom-MOBILE", "custom-TV"))))
        val edits = reset.updatedBuilds(mapOf(1 to setOf("MOBILE")))
        assertEquals(tvDefaults, SelectionState.Customized(retained).active(tv, edits))
        for (start in listOf(mobile, tv)) {
            val chosen = start.getValue(1).recommendationSelection(retained.getValue(1), false)
            assertEquals(mapOf(1 to setOf("TV")), chosen.active(tv, edits))
            assertEquals(mapOf(1 to setOf("custom-MOBILE")), chosen.active(mobile, edits))
            assertEquals(mapOf(1 to setOf("TV")), chosen.active(tv, edits))
        }
    }

    @Test fun clearingAnImplicitRecommendationRestoresOtherBundlesOnTheAttachedBuild() {
        val recommended = bundles(null).getValue(1)
        val chosen = recommended.recommendationSelection(emptySet(), false)
        val watch = BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf(
            "name" to "Watch", "use" to true,
            "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to "WEARABLE")),
        )))
        val attached = mapOf(1 to bundles("WEARABLE").getValue(1), 2 to bundles("WEARABLE", watch).getValue(2))
        assertEquals(setOf("Watch"), SelectionState.Default.active(attached, emptyMap())[2])
        val cleared = chosen.afterRecommendationCleared()
        assertEquals(setOf("Watch"), cleared.active(attached, emptyMap())[2])
        assertEquals(SelectionState.Default, cleared)
        val explicit = recommended.recommendationSelection(setOf("custom-MOBILE"), false)
        assertEquals(explicit, explicit.afterRecommendationCleared())
        val profile = SelectionState.Customized(emptyMap(), fromRecord = true)
        assertEquals(profile, profile.afterRecommendationCleared())
    }

    @Test fun attachedRecommendationDefaultsFollowTheBuildWithoutCreatingCustomRows() {
        val mobile = bundles("MOBILE")
        val chosen = mobile.getValue(1).recommendationSelection(emptySet(), false)
        assertEquals(phone, chosen.active(mobile, emptyMap()))
        assertEquals(mapOf(1 to setOf("TV")), chosen.active(tv, emptyMap()))
        assertEquals(emptyMap(), chosen.patchSelection)
    }

    @Test fun unchangedPickerSaveKeepsTheRecommendationImplicit() {
        checkUnchangedRecommendation(metadata, emptyMap())
    }

    @Test fun requiredOptionsContinueKeepsTheRecommendationImplicit() {
        val variants = listOf("MOBILE", "TV")
        val required = BundleMetadata(PatchBundleType.MORPHE, variants.map { build -> mapOf(
            "name" to build, "use" to true,
            "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to build)),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String", "required" to true)),
        ) })
        checkUnchangedRecommendation(required, mapOf(1 to variants.associateWith { mapOf("color" to "blue") }))
    }

    private fun checkUnchangedRecommendation(source: BundleMetadata, options: Options) {
        val unknown = bundles(null, source)
        val chosen = unknown.getValue(1).recommendationSelection(emptySet(), false)
        val owners = mapOf(1 to setOf("MOBILE"), 2 to setOf("TV"))
        val visible = chosen.active(unknown, owners)
        assertEquals(mapOf(1 to setOf("MOBILE", "TV")), visible)
        val save = PickerSelectionEdit(visible.toMap(), unknown.values.toList(), initialSelection = visible,
            previousState = chosen, previousBuilds = owners)
        val merged = save.applyTo(chosen.patchSelection)
        assertEquals(true, save.editsSelection)
        assertEquals(visible, merged)
        assertEquals(false, save.replacesSetupSelection)
        val saved = save.setupAfterSave(chosen, merged) as SelectionState.Customized
        assertEquals(chosen.copy(unsavedRecommendation = false), saved)
        val retained = save.updatedBuilds(owners)
        assertEquals(owners, retained)
        val request = saved.active(unknown, retained)
        assertEquals(visible, request)
        val again = PickerSelectionEdit(request, unknown.values.toList(), initialSelection = request,
            previousState = saved, previousBuilds = retained)
        assertEquals(false, again.editsSelection)
        assertEquals(saved, again.setupAfterSave(saved, again.applyTo(saved.patchSelection)))

        val storedBuilds = save.recommendationBuilds("pkg")
        assertEquals(mapOf(1 to setOf("MOBILE", "TV")), storedBuilds)
        val reopened = SelectionState.Customized(requireNotNull(merged))
        val reopenedScope = requireNotNull(reopened.downloadPatchScope(storedBuilds, true, null))
        val previous: Options = emptyMap()
        if (options.isNotEmpty()) assertEquals(2, request.missingDownloadOptions(unknown, previous).size)
        val updated = previous.mergePickerEdits(options, unknown.values.toList())
        assertEquals(options, updated)
        val scope = requireNotNull(saved.downloadPatchScope(retained, true, null))
        assertEquals(true, scope.followsDefaults)
        assertEquals(true, scope.limitDefaultsToRequestedBundles)
        for (build in listOf("TV", "MOBILE")) {
            val actual = bundles(build, source)
            val expected = mapOf(1 to setOf(build))
            assertEquals(false, saved.patchSelection.needsMatchingMorpheBuild(actual.values, retained))
            assertEquals(expected, saved.active(actual, retained))
            assertEquals(false, reopened.patchSelection.needsMatchingMorpheBuild(actual.values, storedBuilds))
            assertEquals(expected, reopened.active(actual, storedBuilds))
            val afterReload = reopenedScope.resolve(reopened.patchSelection, actual) { error("Lost recommendation") }
            assertEquals(expected, afterReload)
            val downloaded = scope.resolve(request, actual) { error("Do not add unrelated defaults") }
            assertEquals(expected, downloaded)
            val activeOptions = updated.visiblePickerOptions(actual.values.toList())
            assertEquals(emptyList(), downloaded.missingDownloadOptions(actual, activeOptions))
        }
    }

    @Test fun rememberedRecommendationDoesNotAcquireOwnershipFromMatchingDefaultIds() {
        val unknown = bundles(null)
        val ids = mapOf(1 to setOf("MOBILE", "TV"))
        val chosen = unknown.getValue(1).recommendationSelection(ids.getValue(1), false)
        fun ownership(previous: Map<Int, Set<String>>) = PickerSelectionEdit(
            ids, unknown.values.toList(), initialSelection = ids, previousState = chosen, previousBuilds = previous,
        ).recommendationBuilds("pkg")

        val explicit = ownership(emptyMap())
        assertEquals(emptyMap(), explicit)
        assertEquals(true, ids.needsMatchingMorpheBuild(tv.values, explicit))
        val scoped = ownership(mapOf(1 to setOf("TV"), 2 to setOf("MOBILE")))
        assertEquals(mapOf(1 to setOf("TV")), scoped)
        assertEquals(false, ids.needsMatchingMorpheBuild(tv.values, scoped))
        assertEquals(true, ids.needsMatchingMorpheBuild(bundles("MOBILE").values, scoped))
    }

    @Test fun explicitEditsAndResetsReplaceTheImplicitRecommendation() {
        val unknown = bundles(null)
        val chosen = unknown.getValue(1).recommendationSelection(emptySet(), false)
        val visible = chosen.active(unknown, emptyMap())
        fun edit(ids: Map<Int, Set<String>>?, resets: Set<Int> = emptySet()) = PickerSelectionEdit(
            ids, unknown.values.toList(), resetBundles = resets, initialSelection = visible,
            previousState = chosen, previousBuilds = builds,
        )
        for (save in listOf(edit(phone), edit(visible, setOf(1)))) {
            assertEquals(emptyMap(), save.recommendationBuilds("pkg"))
            val merged = requireNotNull(save.applyTo(chosen.patchSelection))
            val saved = save.setupAfterSave(chosen, merged)
            assertEquals(true, save.replacesSetupSelection)
            assertEquals(SelectionState.Customized(merged), saved)
            assertEquals(true, merged.needsMatchingMorpheBuild(tv.values))
            assertEquals(null, saved.downloadPatchScope(save.updatedBuilds(builds), true, 1))
        }
        val reset = edit(null, unknown.keys)
        assertEquals(SelectionState.Default, reset.setupAfterSave(chosen, reset.applyTo(chosen.patchSelection)))
    }

    @Test fun downloadedRecommendationNarrowsImplicitDefaultsButNotExplicitSelections() {
        val unknown = bundles(null)
        val chosen = unknown.getValue(1).recommendationSelection(emptySet(), false)
        val request = chosen.active(unknown, emptyMap())
        assertEquals(mapOf(1 to setOf("MOBILE", "TV")), request)
        for (allowUniversal in listOf(true, false)) {
            val scope = requireNotNull(chosen.downloadPatchScope(emptyMap(), allowUniversal, 1))
            assertEquals(true, scope.limitDefaultsToRequestedBundles)
            assertEquals(allowUniversal, scope.allowUniversal)
            for (build in listOf("MOBILE", "TV")) {
                val actual = scope.resolve(request, bundles(build)) { error("Do not add unrelated defaults") }
                assertEquals(mapOf(1 to setOf(build)), actual)
            }
        }
        val explicit = unknown.getValue(1).recommendationSelection(setOf("custom-MOBILE"), false)
        assertEquals(null, explicit.downloadPatchScope(emptyMap(), true, 1))
        val limited = requireNotNull(explicit.downloadPatchScope(emptyMap(), false, 1))
        assertEquals(false, limited.followsDefaults)
        val edits = explicit.active(unknown, emptyMap())
        assertEquals(edits, limited.resolve(edits, tv) { error("Explicit choice changed") })
        assertEquals(null, SelectionState.Customized(emptyMap()).downloadPatchScope(emptyMap(), true, null))
    }

    @Test fun downloadedResetUsesOnlyTheRecommendedBundleAndRetriesFromTheOriginalRequest() {
        val retained = requireNotNull(reset.applyTo(mapOf(1 to setOf("MOBILE", "TV"))))
        val unknown = bundles(null)
        val chosen = unknown.getValue(1).recommendationSelection(retained.getValue(1), false)
        val request = chosen.active(unknown, builds)
        assertEquals(phone, request)
        assertEquals(mapOf(1 to setOf("TV")), recommendation.resolve(request, tv) { tvDefaults })
        assertEquals(phone, recommendation.resolve(request, bundles("MOBILE")) { error("Phone choice lost") })
        assertEquals(emptyMap(), recommendation.resolve(request, tv) { tvDefaults - 1 })
    }

    @Test fun unrestrictedResetsAndExplicitEditsKeepTheirOriginalScope() {
        val unrestricted = DownloadPatchScope(editedBuilds = builds)
        assertEquals(tvDefaults, unrestricted.resolve(phone, tv) { tvDefaults })
        val edited = mapOf(2 to setOf("TV"))
        assertEquals(edited, recommendation.resolve(phone + edited, tv) { error("Explicit edit lost") })
        assertEquals(emptyMap(), recommendation.resolve(emptyMap(), tv) { error("Explicit empty selection") })
    }

    @Test fun resetTvDoesNotWriteDefaultRenamesAfterDownloadRetryOrRestore() {
        fun row(name: String, build: String, rename: Boolean) = mapOf(
            "name" to name, "use" to (build == "TV" && rename),
            "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to build)),
            "options" to if (rename) listOf(mapOf("key" to "packageName", "type" to "kotlin.String")) else emptyList(),
        )
        val rows = listOf(row("Mobile rename", "MOBILE", true), row("TV rename", "TV", true), row("Other", "TV", false))
        val source = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        fun scoped(build: String?) = mapOf(1 to source.forPackage("pkg", "1", apkFormFactor = build))
        val tv = scoped("TV")
        val reset = PickerSelectionEdit(null, tv.values.toList(), resetBundles = tv.keys)
        val edits = reset.updatedBuilds(mapOf(1 to setOf("MOBILE")))
        val retained = requireNotNull(reset.applyTo(mapOf(1 to setOf("Mobile rename", "TV rename"))))
        val state = SelectionState.Customized(retained)
        val request = state.active(scoped(null), edits)
        assertEquals(mapOf(1 to setOf("Mobile rename")), request)
        val requested = scoped(null).values.selectsPackageRename(request)
        assertEquals(true, requested)
        val scope = requireNotNull(state.downloadPatchScope(edits, true, null))
        fun restore(build: String): PatcherRunConfigurationSnapshot {
            val bundles = scoped(build)
            val result = scope.resolveForRun(request, bundles) { SelectionState.Default.active(bundles, edits) }
            assertEquals(build == "TV", result.usedDefaults)
            val name = result.selection.getValue(1).single()
            val snapshot = PatcherRunConfigurationSnapshot(
                selectedPatches = mapOf(1 to listOf(name)),
                options = mapOf(1 to mapOf(name to mapOf("packageName" to PatcherRunOptionValue.fromValue("new.pkg")))),
                deferredRenameSelection = result.selection.shouldDeferRenameSelection(requested, result.usedDefaults, bundles),
            )
            return Json.decodeFromString<PatcherRunConfigurationSnapshot>(Json.encodeToString(snapshot))
        }
        for (build in listOf("TV", "MOBILE", "TV")) {
            val restored = restore(build)
            val name = if (build == "TV") "TV rename" else "Mobile rename"
            assertEquals(mapOf(1 to setOf(name)), restored.selection())
            assertEquals(build == "MOBILE", restored.deferredRenameSelection)
            assertEquals("new.pkg", restored.options[1]?.get(name)?.get("packageName")?.toValue())
        }
        val other = scope.resolveForRun(mapOf(1 to setOf("Mobile rename", "Other")), tv) { error("Explicit TV edit") }
        assertEquals(false, other.usedDefaults)
        assertEquals(false, other.selection.shouldDeferRenameSelection(requested, other.usedDefaults, tv))
        val explicit = mapOf(1 to setOf("TV rename"))
        assertEquals(true, explicit.shouldDeferRenameSelection(requested, false, tv))
        assertEquals(false, explicit.shouldDeferRenameSelection(false, false, tv))
        val defaults = DownloadPatchScope(followsDefaults = true).resolveForRun(explicit, tv) { error("Already selected") }
        assertEquals(true, defaults.usedDefaults)
        assertEquals(false, defaults.selection.shouldDeferRenameSelection(requested, defaults.usedDefaults, tv))
        val old = Json.decodeFromString<PatcherRunConfigurationSnapshot>("""{"selectedPatches":{},"options":{}}""")
        assertEquals(false, old.deferredRenameSelection)
    }

    @Test fun restoredBatchFollowsTheRecommendedSourceInsteadOfItsReusedId() {
        val queued = ManualBatchPatchEntry(SelectedApp.Search("pkg", "1"), phone, emptyMap(), false,
            downloadScope = recommendation)
        val request = queued.requestedConfiguration()
        assertEquals(phone, request.selectionForInput(bundles(null)) { error("No manifest yet") })
        val scope = requireNotNull(request.scopeForRetry(needsApk = true))
        val recorded = PatchProfilePayload.Bundle(1, listOf("MOBILE"), emptyMap(),
            sourceEndpoint = "https://example.test/original")
        val restored = queued.copy(
            restoredRequest = PatchProfilePayload(listOf(recorded)),
            downloadScope = Json.decodeFromString<DownloadPatchScope>(Json.encodeToString(scope)),
        ).requestedConfiguration()
        val dir = Files.createTempDirectory("download-scope").toFile()
        try {
            fun source(uid: Int, name: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir, "https://example.test/$name/", false, true, null, true)
            val live = restored.forCurrentSources(mapOf(1 to source(1, "replacement"), 2 to source(2, "original")))
            assertEquals(mapOf(2 to setOf("TV")), live.selectionForInput(tv) { tvDefaults })
        } finally {
            dir.deleteRecursively()
        }
    }
}
