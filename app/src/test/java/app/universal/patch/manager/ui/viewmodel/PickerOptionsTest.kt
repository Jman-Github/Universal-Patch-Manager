package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.room.options.Option.SerializedValue
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.ManualBatchPatchEntry
import app.universal.patch.manager.domain.batch.requestedConfiguration
import app.universal.patch.manager.domain.batch.selectionForInput
import app.universal.patch.manager.patcher.patch.resolveForPreflight
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.domain.batch.BatchBundleRef
import app.universal.patch.manager.domain.batch.resolveBatchApkConfiguration
import app.universal.patch.manager.patcher.patch.forEditedBuilds
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import java.nio.file.Files
import app.universal.patch.manager.domain.repository.optionKeysToPreserveAfterRun
import app.universal.patch.manager.domain.repository.resolveWorkerOptions
import app.universal.patch.manager.domain.repository.restoreVisibleOptions
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.util.Options
import kotlin.test.Test
import kotlin.test.assertEquals

class PickerOptionsTest {
    private fun forBuild(factor: String?): List<PatchBundleInfo.Scoped> {
        val rows = listOf("MOBILE", "TV").map { variant -> mapOf(
            "name" to "Ads", "selectionId" to variant, "formerSelectionIds" to listOf("old-ads"),
            "compatiblePackages" to listOf(mapOf("packageName" to "test.app", "formFactor" to variant)),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        ) } + mapOf(
            "name" to "Common",
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        )
        return listOf(PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches).forPackage("test.app", null, apkFormFactor = factor))
    }

    @Test fun successfulRunKeepsDeselectedOptionsWithoutSendingThemToTheWorker() {
        val tv = forBuild("TV").single()
        val saved = mapOf("TV" to mapOf("color" to "red"), "Common" to mapOf("color" to "blue"))
        val selection = setOf("Common")
        val worker = null.resolveWorkerOptions(mapOf(1 to saved), mapOf(1 to selection), mapOf(1 to tv))
        assertEquals(mapOf(1 to mapOf("Common" to saved.getValue("Common"))), worker)
        val keep = tv.optionKeysToPreserveAfterRun(selection)
        assertEquals(setOf("MOBILE", "TV", "Ads", "old-ads"), keep)
        assertEquals(saved, saved.filterKeys(keep::contains) + worker.getValue(1))
        assertEquals(setOf("MOBILE"), tv.optionKeysToPreserveAfterRun(setOf("TV", "Common")))
    }

    @Test fun deferredRenamePersistsDeselectedEditsOnlyToThePickerStore() {
        val scoped = mapOf(1 to forBuild("TV").single())
        val picker: Options = mapOf(1 to mapOf(
            "Common" to mapOf("color" to "blue"), "TV" to mapOf("color" to "new"),
            "MOBILE" to mapOf("color" to "wrong build")
        ))
        val selection = mapOf(1 to setOf("Common"))
        val worker = null.resolveWorkerOptions(picker, selection, scoped)
        val write = worker.forPostRunSave(selection, scoped, picker)
        assertEquals(setOf("Common"), worker.getValue(1).keys)
        assertEquals(setOf("Common", "TV"), write.rows.getValue(1).keys)
        assertEquals("new", write.rows[1]?.get("TV")?.get("color"))
        assertEquals(setOf("MOBILE"), write.preserve[1])
        val normal = worker.forPostRunSave(selection, scoped)
        assertEquals(worker, normal.rows)
        assertEquals(true, "TV" in normal.preserve.getValue(1))
    }

    @Test fun deferredRenameDistinguishesAnExplicitResetFromOnlyHiddenEdits() {
        val scoped = mapOf(1 to forBuild("TV").single())
        val worker: Options = emptyMap()
        val selection = mapOf(1 to setOf("Common"))
        val reset = worker.forPostRunSave(selection, scoped, mapOf(1 to emptyMap()))
        assertEquals(mapOf(1 to emptyMap()), reset.rows)
        assertEquals(setOf("MOBILE"), reset.preserve[1])
        val phone: Options = mapOf(1 to mapOf("MOBILE" to mapOf("color" to "red")))
        assertEquals(emptyMap(), worker.forPostRunSave(selection, scoped, phone).rows)
        val filtered = phone.visiblePickerOptions(scoped.values.toList())
        val hidden = worker.forPostRunSave(selection, scoped, filtered)
        assertEquals(emptyMap(), hidden.rows)
        assertEquals(true, "TV" in hidden.preserve.getValue(1))
    }

    @Test fun savingOnlyCommonOnTvKeepsMobileForThePhoneWithoutRequestingItOnTv() {
        val tv = forBuild("TV")
        val phone = forBuild("MOBILE")
        val previous = mapOf(1 to setOf("TV", "MOBILE", "Common"))
        val edit = PickerSelectionEdit(mapOf(1 to setOf("Common")), tv)
        val merged = requireNotNull(edit.applyTo(previous))
        assertEquals(mapOf(1 to setOf("MOBILE", "Common")), merged)
        assertEquals(true, merged.needsMatchingMorpheBuild(tv)) // The same IDs in an explicit request are wrong.
        assertEquals(true, merged.needsMatchingMorpheBuild(tv, mapOf(1 to setOf("MOBILE"))))
        val builds = edit.updatedBuilds(mapOf(2 to setOf("MOBILE")))
        assertEquals(mapOf(1 to setOf("TV"), 2 to setOf("MOBILE")), builds)
        assertEquals(false, merged.needsMatchingMorpheBuild(tv, builds))
        val both = PickerSelectionEdit(merged, phone).updatedBuilds(builds)
        assertEquals(setOf("TV", "MOBILE"), both[1])
        val unscoped = PickerSelectionEdit(merged, forBuild(null)).updatedBuilds(both)
        assertEquals(true, merged.needsMatchingMorpheBuild(tv, unscoped))
        assertEquals(true, merged.needsMatchingMorpheBuild(tv, PickerSelectionEdit(merged, tv).updatedBuilds(builds)))
        assertEquals(setOf("Common"), tv.single().resolveStoredSelection(merged.getValue(1)))
        assertEquals(merged.getValue(1), phone.single().resolveStoredSelection(merged.getValue(1)))
    }

    @Test fun batchReviewResetClearsResolvedAliasesBeforeReattachingTheApk() {
        val tv = forBuild("TV").single()
        val refs = listOf(BatchBundleRef(1, "bundle", null, setOf("TV", "Common"), PatchBundleType.MORPHE))
        val old = mapOf("color" to SerializedValue.fromValue("old"))
        val pending = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(), mapOf(
            "Ads" to old, "old-ads" to old, "MOBILE" to old
        ))))
        val review = requireNotNull(resolveBatchApkConfiguration(
            "test.app", mapOf(1 to tv), refs, mapOf(1 to setOf("TV", "removed")), emptyMap(), pending,
            preserveOnAttach = true,
        ).review)
        assertEquals("old", review.options[1]?.get("TV")?.get("color"))
        val edit = PickerSelectionEdit(review.selection, listOf(tv), resetOptionPatches = mapOf(1 to setOf("TV")))
        val remaining = requireNotNull(edit.remainingPendingOptions(pending))
        val attached = resolveBatchApkConfiguration(
            "test.app", mapOf(1 to tv), refs, review.selection, emptyMap(), remaining, preserveOnAttach = true,
        )
        assertEquals(emptyMap(), attached.options)
        assertEquals(setOf("MOBILE"), remaining.bundles.single().options.keys)
    }

    @Test fun resettingMobileBeforeAttachmentDoesNotRestoreItsDeferredAliases() {
        val unknown = forBuild(null)
        val alias = mapOf("color" to SerializedValue.fromValue("old"))
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(), mapOf(
            "MOBILE" to alias, "Ads" to alias, "old-ads" to alias,
            "TV" to mapOf("color" to SerializedValue.fromValue("blue")))),
            PatchProfilePayload.Bundle(2, emptyList(), mapOf("Ads" to alias))))
        val loaded = payload.restoreVisibleOptions(mapOf(1 to unknown.single()))
        val edit = PickerSelectionEdit(null, unknown, resetOptionPatches = mapOf(1 to setOf("MOBILE")))
        val remaining = requireNotNull(edit.remainingPendingOptions(loaded.pendingOptions))
        assertEquals(listOf(2), remaining.bundles.map { it.bundleUid })
        assertEquals(emptySet(), edit.preserveOptionKeys[1])
        val tvOnly = mapOf(1 to mapOf("TV" to mapOf("color" to "blue")))
        val resets = mapOf(1 to setOf("MOBILE"))
        val saved = loaded.options.mergePickerEdits(tvOnly, unknown, resetOptionPatches = resets)
        val resetOnly = emptyMap<Int, Map<String, Map<String, Any?>>>().mergePickerEdits(
            emptyMap(), unknown, resetOptionPatches = resets)
        assertEquals(mapOf(1 to emptyMap()), resetOnly)
        assertEquals(tvOnly, saved.visiblePickerOptions(forBuild("TV")))
        assertEquals(emptyMap(), saved.visiblePickerOptions(forBuild("MOBILE"))[1].orEmpty())
        assertEquals(emptyMap(), remaining.restoreVisibleOptions(mapOf(1 to forBuild("MOBILE").single())).options)
        val common = PickerSelectionEdit(null, unknown, resetOptionPatches = mapOf(1 to setOf("Common")))
        assertEquals(loaded.pendingOptions, common.remainingPendingOptions(loaded.pendingOptions))
    }

    @Test fun downloadAndManualAttachmentUseTheEditedBuildWithoutRelaxingExplicitRequests() {
        val tv = mapOf(1 to forBuild("TV").single())
        val phone = mapOf(1 to forBuild("MOBILE").single())
        val rows = mapOf(1 to setOf("MOBILE", "Common"))
        val edited = DownloadPatchScope(mapOf(1 to setOf("TV")))
        val desired = mapOf(1 to setOf("Common"))
        val active = edited.resolve(rows, tv) { error("Not a reset") }
        assertEquals(desired, active)
        assertEquals(desired, active.resolveForPreflight(tv).available)
        assertEquals(rows, edited.resolve(rows, phone) { error("Not a reset") })
        assertEquals(false, rows.resolveForPreflight(tv).canProceed)
        val queued = ManualBatchPatchEntry(SelectedApp.Search("test.app", "1"), rows, emptyMap(), false,
            downloadScope = edited)
        assertEquals(rows, queued.requestedConfiguration().selectionForInput { error("No APK yet") })
        assertEquals(desired, queued.requestedConfiguration().selectionForInput(tv) { error("Not a reset") })
        assertEquals(rows, queued.copy(downloadScope = null).requestedConfiguration().selectionForInput(tv) {
            error("An explicit request cannot fall back to defaults")
        })
    }

    @Test fun downloadedResetFollowsActualDefaultsButEmptySelectionsStayEmpty() {
        val tv = mapOf(1 to forBuild("TV").single())
        val edited = DownloadPatchScope(mapOf(1 to setOf("TV")))
        val defaults = mapOf(1 to setOf("TV", "Common"))
        val inactive = mapOf(1 to setOf("MOBILE"))
        assertEquals(defaults, edited.resolve(inactive, tv) { defaults })
        assertEquals(emptyMap(), edited.resolve(emptyMap(), tv) { error("Explicit empty selection") })
        val unscoped = mapOf(1 to setOf("MOBILE", "TV", "Common"))
        assertEquals(defaults, DownloadPatchScope(followsDefaults = true).resolve(unscoped, tv) {
            error("Do not add new defaults while downloading")
        })
    }

    @Test fun batchUsesOnlyTheRequestForTheSavedBuild() {
        val tv = forBuild("TV")
        val rows = mapOf(1 to setOf("MOBILE", "Common"))
        val refs = listOf(BatchBundleRef(1, "bundle", null, setOf("TV", "Common"), PatchBundleType.MORPHE))
        fun plan(builds: Map<Int, Set<String>>) = resolveBatchApkConfiguration(
            "test.app", mapOf(1 to tv.single()), refs, requireNotNull(rows.forEditedBuilds(tv, builds)), emptyMap(), null)
        assertEquals(true, plan(emptyMap()).needsApk)
        assertEquals(true, plan(mapOf(1 to setOf("MOBILE"))).needsApk)
        val active = plan(mapOf(1 to setOf("TV")))
        assertEquals(false, active.needsApk)
        assertEquals(mapOf(1 to setOf("Common")), active.selection)
    }

    @Test fun allDefaultsOnTvRestoresDefaultsEvenWhenRoomKeptAPhoneRow() {
        val tv = forBuild("TV")
        val phone = forBuild("MOBILE")
        val reset = PickerSelectionEdit(null, tv, resetBundles = setOf(1))
        val builds = reset.updatedBuilds(emptyMap())
        val rows = mapOf(1 to setOf("MOBILE", "TV"))
        val kept = rows.mapValues { (uid, keys) -> keys.intersect(reset.preserveStoredKeys[uid].orEmpty()) }
        assertEquals(mapOf(1 to setOf("MOBILE")), kept)
        assertEquals(kept, reset.applyTo(rows))
        assertEquals(null, kept.forEditedBuilds(tv, builds))
        assertEquals(kept, kept.forEditedBuilds(phone, builds))
        val optionsOnly = PickerSelectionEdit(kept.forEditedBuilds(tv, builds), tv)
        val afterOptions = optionsOnly.applyTo(kept)
        assertEquals(kept, afterOptions)
        assertEquals(null, afterOptions?.forEditedBuilds(tv, builds))
        assertEquals(kept, afterOptions?.forEditedBuilds(phone, builds))
        assertEquals(builds, optionsOnly.updatedBuilds(builds))
        assertEquals(emptyMap(), optionsOnly.updatedBuilds(emptyMap()))
        assertEquals(null, optionsOnly.applyTo(emptyMap()))
        assertEquals(kept, kept.forEditedBuilds(tv, emptyMap()))
        assertEquals(mapOf(2 to setOf("other")), (kept + (2 to setOf("other"))).forEditedBuilds(tv, builds))
        assertEquals(emptyMap(), emptyMap<Int, Set<String>>().forEditedBuilds(tv, builds))
    }

    @Test fun editingOrClearingOneBundlePreservesDisabledSelections() {
        val original = mapOf(1 to setOf("old"), 2 to setOf("keep"))
        val first = forBuild(null).single()
        val edited = PickerSelectionEdit(mapOf(1 to setOf("new"), 2 to setOf("stale")), listOf(first)).applyTo(original)!!
        assertEquals(mapOf(1 to setOf("new"), 2 to setOf("keep")), edited)
        val cleared = PickerSelectionEdit(emptyMap(), listOf(first)).applyTo(edited)!!
        assertEquals(mapOf(2 to setOf("keep")), cleared)
        assertEquals(cleared, PickerSelectionEdit(emptyMap(), emptyList()).applyTo(cleared))
        assertEquals(emptyMap(), PickerSelectionEdit(emptyMap(), listOf(first, first.copy(uid = 2))).applyTo(cleared))
    }

    @Test fun uneditedLegacySelectionAndOptionsResolveAgainstEachApkWithoutPinningTheFirstBuild() {
        val stored = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("Ads"),
            mapOf("Ads" to mapOf("color" to SerializedValue.fromValue("blue"))))))
        for (build in listOf("MOBILE", "TV", "MOBILE")) {
            val scoped = forBuild(build)
            val resolved = stored.restoreVisibleOptions(scoped.associateBy { it.uid })
            assertEquals(mapOf(1 to setOf(build)), resolved.selection)
            assertEquals(mapOf(1 to mapOf(build to mapOf("color" to "blue"))), resolved.options)
            assertEquals(false, mapOf(1 to setOf("Ads")).needsMatchingMorpheBuild(scoped))
        }
        assertEquals(true, mapOf(1 to setOf("MOBILE")).needsMatchingMorpheBuild(forBuild("TV")))
    }

    @Test fun uneditedProfileOptionsFollowTheResolvedSourceAndApkUntilSave() {
        val directory = Files.createTempDirectory("profile-preview").toFile()
        try {
            val endpoint = "https://example.org/patches"
            val source = JsonPatchBundle(
                name = "Bundle", uid = 1, displayName = null, createdAt = null, updatedAt = null,
                installedVersionSignature = null, error = null, directory = directory, endpoint = endpoint,
                autoUpdate = false, searchUpdate = true, lastNotifiedVersion = null, enabled = true
            )
            fun color(value: String) = mapOf("color" to SerializedValue.fromValue(value))
            val old = PatchProfilePayload.Bundle(42, listOf("Ads"), mapOf("Ads" to color("blue")), sourceEndpoint = endpoint)
            val payload = PatchProfilePayload(listOf(
                old, old.copy(bundleUid = 43, options = mapOf("TV" to color("green"))),
                old.copy(bundleUid = 1, options = mapOf("MOBILE" to color("unrelated")), sourceEndpoint = "https://other.org/x"),
            ))
            val sources = mapOf(1 to source)
            fun open(build: String?) = payload.toConfiguration(mapOf(1 to forBuild(build).single()), sources, forPicker = true)
            assertEquals(true, open(null).pendingOptions != null)
            val phone = open("MOBILE")
            val preview = requireNotNull(phone.storedOptions)
            assertEquals(listOf(1), preview.bundles.map { it.bundleUid })
            assertEquals(null, payload.toConfiguration(emptyMap(), sources, forPicker = true).storedOptions)
            val requested = requireNotNull(phone.selectionForLaunch)
            assertEquals(mapOf(1 to setOf("Ads")), requested)
            for ((build, expected) in listOf("MOBILE" to "blue", "TV" to "green", "MOBILE" to "blue")) {
                val scoped = forBuild(build)
                assertEquals(false, requested.needsMatchingMorpheBuild(scoped))
                assertEquals(setOf(build), scoped.single().resolveStoredSelection(requested.getValue(1)))
                val resolved = preview.restoreVisibleOptions(mapOf(1 to scoped.single()))
                assertEquals(mapOf(1 to mapOf(build to mapOf("color" to expected))), resolved.options)
            }
            val scoped = mapOf(1 to forBuild("MOBILE").single())
            assertEquals(mapOf(1 to setOf("MOBILE")), payload.toConfiguration(scoped, sources).selection)
            val aliasOnly = PatchProfilePayload(listOf(old)).toConfiguration(scoped, sources, forPicker = true)
            val alias = requireNotNull(aliasOnly.storedOptions)
            for (build in listOf("MOBILE", "TV")) {
                val current = alias.restoreVisibleOptions(mapOf(1 to forBuild(build).single()))
                assertEquals("blue", current.options[1]?.get(build)?.get("color"))
            }
            val explicit = PatchProfilePayload(listOf(old.copy(patches = listOf("MOBILE"))))
                .toConfiguration(scoped, sources, forPicker = true)
            assertEquals(true, explicit.selection.needsMatchingMorpheBuild(forBuild("TV")))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun unchangedPickerCommitsAnUnsavedBundleRecommendationOnlyOnce() {
        val first = forBuild(null).single()
        val bundles = listOf(first, first.copy(uid = 2))
        val chosen = mapOf(2 to setOf("Common"))
        val save = PickerSelectionEdit(chosen, bundles, initialSelection = chosen,
            previousState = bundles.last().recommendationSelection(chosen.getValue(2), false))
        assertEquals(true, save.editsSelection)
        assertEquals(chosen, save.applyTo(mapOf(1 to setOf("Common"))))
        assertEquals(false, PickerSelectionEdit(chosen, bundles, initialSelection = chosen).editsSelection)
    }

    @Test fun recommendationOwnershipUsesNamedAndWildcardTargetsOfTheChosenPackageOnly() {
        val phone = mapOf("name" to "phone", "compatiblePackages" to listOf(
            mapOf("packageName" to "test.app", "formFactor" to "MOBILE"),
            mapOf("packageName" to "other.app", "formFactor" to "WATCH"),
        ))
        val tv = mapOf("name" to "tv", "compatiblePackages" to listOf(
            mapOf("packageName" to null, "formFactor" to "TV"),
        ))
        fun ownership(
            rows: List<Map<String, Any?>>, type: PatchBundleType = PatchBundleType.MORPHE,
        ): Map<Int, Set<String>> {
            val bundle = PatchBundleInfo.Global("Bundle", null, 1, type, true, BundleMetadata(type, rows).patches)
                .forPackage("test.app", null)
            val visible = mapOf(1 to bundle.patches.map { it.name }.toSet())
            return PickerSelectionEdit(visible, listOf(bundle), initialSelection = visible,
                previousState = bundle.recommendationSelection(emptySet(), false)).recommendationBuilds("test.app")
        }
        assertEquals(emptyMap(), ownership(listOf(phone)))
        assertEquals(mapOf(1 to setOf("MOBILE", "TV")), ownership(listOf(phone, tv)))
        assertEquals(emptyMap(), ownership(listOf(phone, tv), PatchBundleType.REVANCED))
    }

    @Test fun unchangedCustomSelectionKeepsScopesUntilAnExplicitReplacementOrReset() {
        val saved = mapOf(1 to setOf("MOBILE", "Common"))
        val builds = mapOf(1 to setOf("TV"))
        val unknown = forBuild(null)
        val edit = PickerSelectionEdit(saved.toMap(), unknown, initialSelection = saved)
        assertEquals(false, edit.editsSelection)
        assertEquals(saved, edit.applyTo(saved))
        assertEquals(builds, edit.updatedBuilds(builds))
        assertEquals(false, saved.needsMatchingMorpheBuild(forBuild("TV"), edit.updatedBuilds(builds)))
        val replacement = PickerSelectionEdit(mapOf(1 to setOf("MOBILE")), unknown, initialSelection = saved)
        assertEquals(true, replacement.editsSelection)
        assertEquals(emptyMap(), replacement.updatedBuilds(builds))
        val reset = PickerSelectionEdit(saved, unknown, resetBundles = setOf(1), initialSelection = saved)
        assertEquals(true, reset.editsSelection)
        assertEquals(emptyMap(), reset.updatedBuilds(builds))
    }

    @Test fun profileOverwriteKeepsOnlyPendingRowsFromTheSameSelectedSource() {
        val directory = Files.createTempDirectory("picker-profile").toFile()
        try {
            val endpoint = "https://example.org/bundle"
            val source = JsonPatchBundle(
                name = "Example", uid = 1, displayName = null, createdAt = null, updatedAt = null,
                installedVersionSignature = null, error = null, directory = directory, endpoint = endpoint,
                autoUpdate = false, searchUpdate = true, lastNotifiedVersion = null, enabled = true
            )
            val index = ProfileSourceIndex(mapOf(1 to source))
            val color = mapOf("color" to SerializedValue.fromValue("blue"))
            val old = PatchProfilePayload.Bundle(
                42, listOf("Common", "Ads"), mapOf("Ads" to color), sourceEndpoint = endpoint,
                patchDisplayInfo = mapOf("Ads" to PatchProfilePayload.PatchDisplayInfo("Legacy ads")),
                optionDisplayInfo = mapOf("Ads" to mapOf("color" to PatchProfilePayload.OptionDisplayInfo("Color")))
            )
            val previous = PatchProfilePayload(listOf(old, old.copy(bundleUid = 2, sourceEndpoint = "https://other.org/x")))
            val visible = PatchProfilePayload.Bundle(1, listOf("Common"), mapOf(
                "Common" to mapOf("color" to SerializedValue.fromValue("new"))
            ), sourceEndpoint = endpoint)
            val next = PatchProfilePayload(listOf(visible))
            val unknown = forBuild(null)
            val common = mapOf(1 to setOf("Common"))
            val edit = PickerSelectionEdit(common, unknown)
            val merged = edit.mergeProfile(previous, next, index).bundles.single()
            assertEquals(1, merged.bundleUid)
            assertEquals(listOf("Common", "Ads"), merged.patches)
            assertEquals(old.options + visible.options, merged.options)
            assertEquals(old.patchDisplayInfo, merged.patchDisplayInfo)
            assertEquals(old.optionDisplayInfo, merged.optionDisplayInfo)
            assertEquals(next, edit.mergeProfile(previous.copy(bundles = listOf(
                old.copy(bundleUid = 1, sourceEndpoint = "https://unrelated.org/x")
            )), next, index))
            val tv = forBuild("TV")
            val oldPhone = old.copy(patches = listOf("MOBILE", "Common"), options = mapOf("MOBILE" to color))
            val tvProfile = PickerSelectionEdit(common, tv).mergeProfile(
                previous.copy(bundles = listOf(oldPhone)), next, index
            )
            assertEquals(next, tvProfile)
            val reopened = tvProfile.bundles.associate { it.bundleUid to it.patches.toSet() }
            assertEquals(false, reopened.needsMatchingMorpheBuild(tv))
            val reset = PickerSelectionEdit(common, unknown, resetBundles = setOf(1))
            assertEquals(next, reset.mergeProfile(previous, next, index))
            val explicit = PickerSelectionEdit(mapOf(1 to setOf("MOBILE")), unknown)
            val phone = next.copy(bundles = listOf(visible.copy(patches = listOf("MOBILE"), options = emptyMap())))
            assertEquals(phone, explicit.mergeProfile(previous, phone, index))
            val optionReset = PickerSelectionEdit(common, unknown, resetOptionPatches = mapOf(1 to setOf("MOBILE")))
            val cleared = optionReset.mergeProfile(previous, next, index).bundles.single()
            assertEquals(merged.patches, cleared.patches)
            assertEquals(visible.options, cleared.options)
            assertEquals(null, cleared.optionDisplayInfo)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun optionOnlySaveKeepsLegacySelectionUntilTheTvApkIsAttached() {
        val unknown = forBuild(null)
        val saved = mapOf(1 to setOf("Common", "Ads"))
        val visible = unknown.single().resolveStoredSelection(saved.getValue(1))
        assertEquals(setOf("Common"), visible)
        val options: Options = mapOf(1 to mapOf("Common" to mapOf("color" to "blue")))
        assertEquals(options, emptyMap<Int, Map<String, Map<String, Any?>>>().mergePickerEdits(options, unknown))
        val edit = PickerSelectionEdit(mapOf(1 to visible), unknown)
        val merged = edit.applyTo(saved)!!
        assertEquals(saved, merged)
        assertEquals(setOf("Common", "TV"), forBuild("TV").single().resolveStoredSelection(merged.getValue(1)))
    }

    @Test fun explicitVariantOverridesBothLegacyKeysButOnlyForItsBundle() {
        val first = forBuild(null).single()
        val bundles = listOf(first, first.copy(uid = 2))
        val saved = mapOf(1 to setOf("Ads", "old-ads"), 2 to setOf("Ads"))
        val edit = PickerSelectionEdit(mapOf(1 to setOf("MOBILE")), bundles)
        assertEquals(mapOf(1 to setOf("MOBILE"), 2 to setOf("Ads")), edit.applyTo(saved))
        assertEquals(setOf("Ads", "old-ads"), edit.preserveStoredKeys[2])
        assertEquals(null, edit.preserveStoredKeys[1])
        assertEquals(emptySet(), forBuild("TV").single().resolveStoredSelection(edit.applyTo(saved)!!.getValue(1)))
    }

    @Test fun explicitResetCanReplaceIdenticalVisibleChoicesWithoutLosingOtherBundles() {
        val first = forBuild(null).single()
        val bundles = listOf(first, first.copy(uid = 2))
        val saved = mapOf(1 to setOf("Common", "Ads"), 2 to setOf("Ads"))
        val reset = PickerSelectionEdit(mapOf(1 to setOf("Common")), bundles, resetBundles = setOf(1))
        assertEquals(mapOf(1 to setOf("Common"), 2 to setOf("Ads")), reset.applyTo(saved))
        assertEquals(null, reset.preserveStoredKeys[1])
        val allDefaults = PickerSelectionEdit(null, bundles, resetBundles = setOf(1, 2))
        assertEquals(null, allDefaults.applyTo(saved))
        assertEquals(emptyMap(), allDefaults.preserveStoredKeys)
    }

    @Test fun resettingOnlyTheTvBuildKeepsThePhoneSelectionOutsideTheDatabase() {
        val tv = forBuild("TV")
        val previous = mapOf(1 to setOf("TV", "MOBILE", "Common"), 2 to setOf("disabled"))
        val reset = PickerSelectionEdit(mapOf(1 to setOf("Common")), tv, resetBundles = setOf(1))
        val merged = requireNotNull(reset.applyTo(previous))
        assertEquals(mapOf(1 to setOf("Common", "MOBILE"), 2 to setOf("disabled")), merged)
        assertEquals(setOf("Common"), tv.single().resolveStoredSelection(merged.getValue(1)))
        assertEquals(setOf("Common", "MOBILE"), forBuild("MOBILE").single().resolveStoredSelection(merged.getValue(1)))
    }

    @Test fun resettingBeforeAttachingAnApkDoesNotResurrectLegacyOptions() {
        val unknown = forBuild(null).single()
        val tv = forBuild("TV").single()
        val stored = mapOf("Ads" to mapOf("color" to SerializedValue.fromValue("old")))
        val payload = PatchProfilePayload(listOf(1, 2).map { uid -> PatchProfilePayload.Bundle(uid, emptyList(), stored) })
        val previous = payload.restoreVisibleOptions(mapOf(1 to unknown))
        assertEquals(emptyMap(), previous.options) // No visible group to clear in the usual write.
        val pending = requireNotNull(previous.pendingOptions)
        assertEquals(mapOf("TV" to mapOf("color" to "old")), pending.restoreVisibleOptions(mapOf(1 to tv)).options[1])

        val reset = PickerSelectionEdit(null, listOf(unknown), resetBundles = setOf(1))
        val remaining = requireNotNull(reset.remainingPendingOptions(pending))
        assertEquals(listOf(2), remaining.bundles.map { it.bundleUid })
        assertEquals(emptyMap(), remaining.restoreVisibleOptions(mapOf(1 to tv)).options)
        assertEquals(mapOf(1 to emptyMap()), previous.options.mergePickerEdits(emptyMap(), listOf(unknown), setOf(1)))
        assertEquals(emptySet(), reset.preserveOptionKeys[1]) // Room must delete the old alias, too.

        val otherBuild = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(),
            mapOf("MOBILE" to stored.getValue("Ads")))))
        val scopedReset = PickerSelectionEdit(null, listOf(tv), resetBundles = setOf(1))
        assertEquals(otherBuild, scopedReset.remainingPendingOptions(otherBuild))
        assertEquals(setOf("MOBILE"), scopedReset.preserveOptionKeys[1])
    }

    @Test fun switchingApkOrDisablingBundleDoesNotEraseOrForwardInactiveEdits() {
        val phone = forBuild("MOBILE")
        val tv = forBuild("TV")
        val phoneOnly: Options = mapOf(1 to mapOf("MOBILE" to mapOf("color" to "red")))
        val tvEdit: Options = mapOf(1 to mapOf("TV" to mapOf("color" to null)))
        val switched = phoneOnly.mergePickerEdits(phoneOnly, tv)
        assertEquals(emptyMap(), switched.visiblePickerOptions(tv)[1].orEmpty())
        val both = switched.mergePickerEdits(tvEdit, tv)
        assertEquals(tvEdit, both.visiblePickerOptions(tv))
        val other = tv.single().copy(uid = 2)
        val otherEdits: Options = mapOf(2 to mapOf("TV" to mapOf("color" to "blue")))
        val whileDisabled = both.mergePickerEdits(otherEdits, listOf(other))
        assertEquals(otherEdits, whileDisabled.visiblePickerOptions(listOf(other)))
        assertEquals(tvEdit + otherEdits, whileDisabled.visiblePickerOptions(tv + other))
        val disabled = both.mergePickerEdits(emptyMap(), emptyList())
        assertEquals(emptyMap(), disabled.visiblePickerOptions(emptyList()))
        assertEquals(phoneOnly, disabled.visiblePickerOptions(phone))
        val edit = PickerSelectionEdit(null, tv, resetBundles = setOf(1))
        val reset = disabled.mergePickerEdits(emptyMap(), tv, resetBundles = setOf(1))
        val cleared = reset.visiblePickerOptions(tv, edit.optionResetScopes)
        assertEquals(mapOf(1 to emptyMap()), cleared)
        assertEquals(cleared, emptyMap<Int, Map<String, Map<String, Any?>>>().forPostRunSave(
            mapOf(1 to setOf("Common")), mapOf(1 to tv.single()), cleared).rows)
        assertEquals(phoneOnly, reset.visiblePickerOptions(phone, edit.optionResetScopes))
        assertEquals(emptyMap(), cleared.visiblePickerOptions(phone, edit.optionResetScopes))
    }
}
