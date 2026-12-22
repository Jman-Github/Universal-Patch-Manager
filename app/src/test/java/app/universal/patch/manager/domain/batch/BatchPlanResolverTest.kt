package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.data.room.options.Option.SerializedValue
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.repository.displacedRepairs
import app.universal.patch.manager.domain.repository.repairSavedBundle
import app.universal.patch.manager.domain.repository.resolveBatchSourceRows
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.restoreVisibleOptions
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.domain.repository.toPayload
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInstallerType
import app.universal.patch.manager.patcher.patch.applyAvailability
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.forPreflight
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatchPlanResolverTest {
    @Test
    fun pickerChangesDoNotApproveProfileInputAndSurviveMissingApk() {
        val pkg = "test.app"
        val input = SelectedApp.Local(pkg, "1", File("profile.apk"), false, versionCode = 17L)
        val defaults = mapOf(7 to setOf("Default"))
        val chosen = mapOf(7 to setOf("Chosen"))
        val options = mapOf(7 to mapOf("Chosen" to mapOf("choice" to "custom")))
        val initial = BatchPatchItem(pkg, pkg, "1", 17L, input, defaults, emptyMap(),
            bundles = listOf(BatchBundleRef(7, "Bundle", null, setOf("Default", "Chosen"))),
            state = BatchItemState.READY)
        val edited = initial.withPickerConfiguration(chosen, options)
        val reset = edited.withPickerConfiguration(defaults, emptyMap(), followsDefaults = true)
        val replacementDefaults = mapOf(7 to setOf("Replacement"))
        for (item in listOf(edited, reset)) {
            assertEquals(input, item.input)
            assertFalse(item.hasExplicitInput)
            val request = requireNotNull(item.heldBatchConfiguration())
            val waiting = initial.copy(input = null, state = BatchItemState.NEEDS_APK)
                .retainBatchRequest(request, item.useMount)
            assertFalse(waiting.hasExplicitInput)
            assertEquals(request, waiting.heldBatchConfiguration())
            assertEquals(if (item === reset) replacementDefaults else chosen,
                waiting.heldBatchConfiguration().selectionForInput { replacementDefaults })
            assertEquals(if (item === reset) emptyMap() else options, waiting.requestOptions)
        }
        assertTrue(initial.copy(hasExplicitInput = true).withPickerConfiguration(chosen, options).hasExplicitInput)
    }

    @Test
    fun plannedUnresolvedDefaultsFollowReplacementApk() {
        val pkg = "test.app"
        val rows = listOf("Phone" to "MOBILE", "TV" to "TV").map { (name, factor) ->
            mapOf("name" to name, "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to factor)))
        }
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        fun attach(item: BatchPatchItem, factor: String?, saved: BatchConfiguration? = null): BatchPatchItem {
            val requested = item.heldBatchConfiguration()
            val chosen = requested ?: saved
            val scoped = bundle.forPackage(pkg, "1", apkFormFactor = factor)
            val patches = scoped.forPreflight(false, null).patchSequence(false).associateBy { it.name }
            val refs = listOf(BatchBundleRef(1, "Bundle", null, patches.keys))
            val selection = chosen.selectionForInput(mapOf(1 to scoped)) {
                mapOf(1 to patches.filterValues { it.defaultSelected(PatchInstallerType.STANDARD) }.keys)
            }
            val plan = resolveBatchApkConfiguration(pkg, mapOf(1 to scoped), refs, selection,
                chosen?.options.orEmpty(), null, chosen?.preserveOnAttach == true)
            return item.copy(selection = plan.selection, bundles = refs, apkRequiredPatchKeys = plan.apkRequiredKeys,
                preserveOnAttach = plan.preserveOnAttach(requested, chosen), hasExplicitInput = true,
                state = plan.stateForInput(true, false))
        }
        val initial = BatchPatchItem(pkg, pkg, "1", null, SelectedApp.Search(pkg, "1"), emptyMap(), emptyMap(),
            bundles = emptyList(), state = BatchItemState.NEEDS_APK)
        val waiting = attach(initial, null)
        assertEquals(BatchItemState.NEEDS_APK, waiting.state)
        assertEquals(mapOf(1 to setOf("Phone", "TV")), waiting.selection)
        val tv = mapOf(1 to setOf("TV"))
        val saved = attach(initial, null, BatchConfiguration(tv))
        val edited = waiting.withPickerConfiguration(tv, emptyMap())
        for (held in listOf(saved, edited)) {
            val wrong = attach(held, "MOBILE")
            assertEquals(BatchItemState.NEEDS_APK, wrong.state)
            assertEquals(tv, wrong.selection)
            assertEquals(BatchItemState.READY, attach(wrong, "TV").state)
        }
        val phone = attach(waiting, "MOBILE")
        assertEquals(BatchItemState.READY, phone.state)
        assertEquals(mapOf(1 to setOf("Phone")), phone.selection)
        assertNull(waiting.heldBatchConfiguration())
    }

    @Test
    fun plannedAttachmentIdentitySurvivesWithoutPinningPatches() {
        val failed = restoredFailure(10 to "original")
        val row = BatchResultItemSnapshot(
            packageName = "pkg", appName = "App", version = "1", versionCode = null,
            selectionPayload = failed.selectionPayload, state = BatchItemState.FAILED.name,
            message = null, patchedFilePath = null, installOutcome = null, installMessage = null,
            installedPackageName = null, hasExplicitInput = true,
        )
        fun reopen(item: BatchResultItemSnapshot): BatchPatchItem {
            val snapshot = BatchResultSnapshot(1L, "SAVE_ONLY", false, listOf(item))
            val decoded = Json.decodeFromString<BatchResultSnapshot>(Json.encodeToString(snapshot))
            return restoreBatchRunState(decoded, false) { error("missing output") }.items.single()
        }
        val attached = reopen(row)
        assertTrue(attached.hasExplicitInput)
        assertNull(attached.input) // A result never owns the original file.
        assertEquals(mapOf(10 to setOf("Ads")), attached.selection)
        assertNull(attached.heldBatchConfiguration())
        val defaults = mapOf(10 to setOf("Core", "Extra"))
        assertEquals(defaults, attached.heldBatchConfiguration().selectionForInput { defaults })
        val edited = reopen(row.copy(preserveOnAttach = true))
        assertTrue(edited.hasExplicitInput)
        assertEquals(edited.selection, edited.heldBatchConfiguration().selectionForInput { defaults })
        assertFalse(reopen(row.copy(hasExplicitInput = false)).hasExplicitInput)
    }

    @Test
    fun `editor publishes the matching engine in the same row update`() {
        val refs = listOf(false, true, true).mapIndexed { uid, v22 ->
            BatchBundleRef(uid, "Bundle", null, setOf("Patch"), PatchBundleType.REVANCED, v22)
        }
        val item = BatchPatchItem("pkg", "App", "1", null, null, emptyMap(), emptyMap(), bundles = refs, state = BatchItemState.READY)
        fun edit(vararg uids: Int) = item.withPickerConfiguration(uids.associateWith { setOf("Patch") }, emptyMap())
        assertEquals("ReVanced v22", edit(1, 2).patcherEngine)
        assertNull(edit(0, 1).patcherEngine)
        assertNull(edit(1, 9).patcherEngine)
        assertNull(edit().patcherEngine)
    }

    @Test
    fun `new APK defaults cannot mix engines or ReVanced versions on reset or retry`() {
        val first = BatchBundleRef(1, "First", null, setOf("Patch"), PatchBundleType.REVANCED)
        val one = mapOf(1 to setOf("Patch"))
        val both = one + (2 to setOf("Patch"))
        val reset = BatchPatchItem("pkg", "App", "1", null, SelectedApp.Installed("pkg", "1"), one, emptyMap(),
            bundles = listOf(first), state = BatchItemState.READY)
            .withPickerConfiguration(one, emptyMap(), followsDefaults = true)
        for ((second, issue) in listOf(
            first.copy(uid = 2, bundleType = PatchBundleType.MORPHE) to BatchSelectionIssue.MixedBundles,
            first.copy(uid = 2, usesRevancedPatcher22 = true) to BatchSelectionIssue.MixedRevancedVersions,
        )) {
            val refs = listOf(first, second)
            val scoped = refs.associate { ref ->
                val type = requireNotNull(ref.bundleType)
                ref.uid to PatchBundleInfo.Global("Bundle", null, ref.uid, type, true,
                    BundleMetadata(type, listOf(mapOf("name" to "Patch"))).patches).forPackage("pkg", "2")
            }
            fun attach(request: BatchConfiguration) = resolveBatchApkConfiguration(
                "pkg", scoped, refs, request.selectionForInput(scoped) { both }, request.options.orEmpty(),
                request.pendingOptions, request.preserveOnAttach,
            )
            val plan = attach(requireNotNull(reset.heldBatchConfiguration()))
            assertFalse(plan.needsApk)
            assertEquals(BatchItemState.MISSING_PATCHES, plan.stateForInput(true, false))
            val review = requireNotNull(plan.review)
            assertEquals(issue, review.issue)
            assertTrue(review.missing.isEmpty())
            val blocked = reset.copy(input = SelectedApp.Installed("pkg", "2"), version = "2", bundles = refs,
                selection = plan.selection, state = plan.stateForInput(true, true), patchReview = review.copy(versionMismatch = true))
            assertTrue(blocked.canEditPatches && blocked.canReplaceInput)
            assertEquals(blocked, blocked.withVersionOverride())
            val forced = blocked.copy(state = BatchItemState.VERSION_MISMATCH, patchReview = null).withVersionOverride()
            assertEquals(BatchItemState.MISSING_PATCHES, forced.state)
            assertFalse(forced.forceVersionMismatch)
            val saved = blocked.withPickerConfiguration(both, emptyMap(), followsDefaults = true)
            assertNull(saved.pickerSelection)
            assertFalse(saved.state.isRunnable)
            val retry = requireNotNull(saved.toManualRetryEntry()).requestedConfiguration()
            assertEquals(issue, attach(retry).review?.issue)
            val corrected = saved.withPickerConfiguration(one, emptyMap())
            assertEquals(BatchItemState.VERSION_MISMATCH, corrected.state)
            assertEquals(BatchItemState.READY, corrected.withVersionOverride().state)
            // Removing a bundle during availability filtering must also remove its conflict.
            val filtered = resolveBatchApkConfiguration("pkg", scoped, refs, both, emptyMap(), null) { it - 2 }
            assertEquals(BatchItemState.READY, filtered.stateForInput(true, false))
        }
    }

    @Test
    fun `required options are checked after installer rules and deferred decoding and on every edit`() {
        val overlay = mapOf("name" to "Overlay", "selectionId" to "overlay-id",
            "availability" to mapOf("STANDARD" to "REQUIRED"),
            "options" to listOf(mapOf("key" to "path", "required" to true, "type" to "kotlin.String",
                "explicitKind" to "FilePath")))
        val type = PatchBundleType.MORPHE
        val metadata = BundleMetadata(type, listOf(mapOf("name" to "Default"), overlay))
        val scope = PatchBundleInfo.Global("Bundle", null, 1, type, true, metadata.patches).forPackage("pkg", "1")
        val scoped = mapOf(1 to scope)
        val patches = scope.patchSequence(false).associateBy { it.name }
        val refs = listOf(BatchBundleRef(1, "Bundle", null, patches.keys, type))
        fun resolve(pending: PatchProfilePayload? = null) = resolveBatchApkConfiguration(
            "pkg", scoped, refs, mapOf(1 to setOf("Default")), emptyMap(), pending,
        ) { it.applyAvailability(PatchInstallerType.STANDARD, mapOf(1 to patches)) }
        val plan = resolve()
        val issue = BatchSelectionIssue.RequiredOptions(listOf("Overlay"))
        assertEquals(issue, plan.review?.issue)
        assertFalse(plan.needsApk)
        val row = BatchPatchItem("pkg", "App", "1", null, SelectedApp.Installed("pkg", "1"), plan.selection,
            plan.options, bundles = refs, state = plan.stateForInput(true, false), patchReview = plan.review,
            optionBundles = scoped, followsPickerDefaults = true)
        assertTrue(row.canEditPatches && !row.state.isRunnable)
        fun options(path: String) = mapOf(1 to mapOf("overlay-id" to mapOf("path" to path)))
        val blank = row.withPickerConfiguration(plan.selection, options("  "))
        assertEquals(issue, blank.patchReview?.issue)
        assertFalse(blank.copy(state = BatchItemState.VERSION_MISMATCH, patchReview = null).withVersionOverride().state.isRunnable)
        val fixed = blank.withPickerConfiguration(plan.selection, options("overlay.png"))
        assertEquals(BatchItemState.READY, fixed.state)
        assertNull(fixed.patchReview)
        assertEquals(issue, fixed.withPickerConfiguration(plan.selection, emptyMap(), followsDefaults = true).patchReview?.issue)
        val stored = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(),
            mapOf("Overlay" to mapOf("path" to SerializedValue.fromValue("overlay.png"))))))
        assertEquals(BatchItemState.READY, resolve(stored).stateForInput(true, false))
    }

    @Test
    fun `unchecked picker options survive reopening review and retry without running the patch`() {
        val type = PatchBundleType.MORPHE
        val metadata = BundleMetadata(type, listOf("A", "B").map { id -> mapOf(
            "name" to id, "options" to listOf(mapOf("key" to "path", "type" to "kotlin.String", "required" to true)),
        ) })
        val scope = PatchBundleInfo.Global("Bundle", null, 7, type, true, metadata.patches).forPackage("pkg", "1")
        val scoped = mapOf(7 to scope)
        val both = mapOf(7 to setOf("A", "B"))
        val onlyB = mapOf(7 to setOf("B"))
        val refs = listOf(BatchBundleRef(7, "Bundle", null, both.getValue(7), type))
        val draft = mapOf(7 to mapOf("A" to mapOf("path" to "a.png"), "B" to mapOf("path" to "b.png")))
        val worker = mapOf(7 to mapOf("B" to mapOf("path" to "b.png")))
        val initial = BatchPatchItem("pkg", "App", "1", null, SelectedApp.Installed("pkg", "1"), both,
            emptyMap(), bundles = refs, state = BatchItemState.READY, optionBundles = scoped)
        val saved = initial.withPickerConfiguration(onlyB, draft)
        assertEquals(BatchItemState.READY, saved.state)
        assertEquals(onlyB, saved.pickerSelection)
        assertEquals(worker, saved.options)
        assertEquals(draft, saved.pickerOptions)
        val reopened = saved.withPickerConfiguration(onlyB, saved.pickerOptions)
        assertEquals(draft, reopened.withPickerConfiguration(both, reopened.pickerOptions).options)
        val reset = reopened.withPickerConfiguration(onlyB, worker)
        assertEquals(worker, reset.pickerOptions)
        assertEquals(BatchSelectionIssue.RequiredOptions(listOf("A")),
            reset.withPickerConfiguration(both, reset.pickerOptions).patchReview?.issue)

        val retry = requireNotNull(saved.copy(state = BatchItemState.FAILED).heldBatchConfiguration())
        assertEquals(retry, requireNotNull(saved.toManualRetryEntry()).requestedConfiguration())
        val attached = resolveBatchApkConfiguration("pkg", scoped, refs, retry.selection,
            retry.options.orEmpty(), retry.pendingOptions, retry.preserveOnAttach)
        assertEquals(draft, attached.requestOptions)
        assertEquals(worker, attached.options)
        val review = requireNotNull(resolveBatchApkConfiguration("pkg", scoped, refs,
            mapOf(7 to setOf("B", "Missing")), retry.options.orEmpty(), null, preserveOnAttach = true).review)
        assertEquals(onlyB, review.selection)
        assertEquals(draft, review.options)
        val snapshot = requireNotNull(saved.preflightSelection.toPayload(emptyList(), emptyMap(), saved.options))
            .withBatchPreflightOptions(saved)
        val restored = resolveBatchApkConfiguration("pkg", scoped, refs, restoreBatchSelection(snapshot),
            emptyMap(), snapshot, preserveOnAttach = true)
        assertEquals(attached, restored)
    }

    @Test
    fun `planned retry and reattachment distinguish a picker request from untouched defaults`() {
        val pkg = "test.app"
        val uid = 7
        val scope = PatchBundleInfo.Global("Bundle", null, uid, PatchBundleType.REVANCED, true,
            BundleMetadata(PatchBundleType.REVANCED, listOf(mapOf("name" to "Default"), mapOf("name" to "Chosen"))).patches)
            .forPackage(pkg, "1")
        val refs = listOf(BatchBundleRef(uid, "Bundle", null, setOf("Default", "Chosen")))
        val defaults = mapOf(uid to setOf("Default"))
        val options = mapOf(uid to mapOf("Chosen" to mapOf("choice" to "custom")))
        val initial = BatchPatchItem(pkg, pkg, "1", null, null, defaults, emptyMap(), bundles = refs,
            state = BatchItemState.READY)
        assertNull(initial.heldBatchConfiguration())

        val chosen = mapOf(uid to setOf("Chosen"))
        val edited = initial.withPickerConfiguration(chosen, options)
        val request = requireNotNull(edited.copy(state = BatchItemState.FAILED).heldBatchConfiguration())
        assertEquals(chosen, request.selection)
        assertEquals(options, request.options)
        fun attach(r: BatchConfiguration, available: List<BatchBundleRef> = refs) = resolveBatchApkConfiguration(
            pkg, mapOf(uid to scope), available, r.selection, r.options.orEmpty(), r.pendingOptions, r.preserveOnAttach)
        val ready = attach(request)
        assertFalse(ready.needsApk)
        assertEquals(chosen, ready.selection)
        assertEquals(options, ready.options)
        val wrong = attach(request, listOf(refs.single().copy(patchNames = setOf("Default"))))
        assertTrue(wrong.needsApk)
        assertEquals(chosen, wrong.selection)

        val clear = edited.withPickerConfiguration(emptyMap(), options)
        assertEquals(BatchItemState.NO_PATCHES, clear.state)
        val empty = attach(requireNotNull(clear.heldBatchConfiguration()))
        assertFalse(empty.needsApk)
        assertTrue(empty.selection.isEmpty() && empty.options.isEmpty())
        val reset = edited.withPickerConfiguration(defaults, emptyMap(), followsDefaults = true)
        assertEquals(defaults, reset.selection)
        assertEquals(BatchItemState.READY, reset.state)
        // A reset is not a fresh plan: neither a saved selection nor Room options may return.
        val inputDefaults = mapOf(uid to setOf("New APK default"))
        val saved = BatchConfiguration(chosen, options)
        // Reopening and saving without changing a patch must preserve the same mode.
        fun reopen(item: BatchPatchItem): BatchConfiguration {
            val custom = item.pickerSelection
            return requireNotNull(item.withPickerConfiguration(custom ?: item.selection, item.pickerOptions,
                followsDefaults = custom == null).heldBatchConfiguration())
        }
        assertEquals(inputDefaults, reopen(reset).selectionForInput { inputDefaults })
        assertEquals(chosen, reopen(edited).selectionForInput { inputDefaults })
        assertEquals(emptyMap(), reopen(clear).selectionForInput { inputDefaults })
        val afterReset = reset.heldBatchConfiguration() ?: saved
        assertEquals(inputDefaults, afterReset.selectionForInput { inputDefaults })
        assertEquals(emptyMap(), afterReset.options)
        assertEquals(chosen, (initial.heldBatchConfiguration() ?: saved).selectionForInput { inputDefaults })
        val manualRetry = requireNotNull(reset.copy(input = app.universal.patch.manager.ui.model.SelectedApp.Search(pkg, "2"))
            .toManualRetryEntry()).requestedConfiguration()
        assertEquals(inputDefaults, manualRetry.selectionForInput { inputDefaults })
        assertEquals(emptyMap(), manualRetry.options)

        val defaultOptions = mapOf(uid to mapOf("Default" to mapOf("choice" to "custom")))
        val customized = edited.withPickerConfiguration(defaults, defaultOptions, followsDefaults = true)
        assertEquals(defaultOptions, requireNotNull(customized.heldBatchConfiguration()).options)
        val waiting = edited.copy(apkRequiredPatchKeys = defaults).withPickerConfiguration(
            defaults, emptyMap(), followsDefaults = true)
        assertEquals(BatchItemState.NEEDS_APK, waiting.state)
        assertEquals(defaults, requireNotNull(waiting.heldBatchConfiguration()).selection)
    }

    @Test
    fun `a same-version sibling install cannot become the failed row's patch input`() {
        val queued = SelectedApp.Installed("pkg", "1.0", 42L)
        val failed = ManualBatchPatchEntry(queued, mapOf(2 to setOf("Second")), emptyMap(), false, key = "pkg#2")
            .failedPlanItem("failed")
        val sibling = failed.copy(key = "pkg", state = BatchItemState.SUCCEEDED,
            selection = mapOf(1 to setOf("First")), installOutcome = BatchInstallOutcome.INSTALLED,
            installedPackageName = "pkg")
        val result = BatchRunState(listOf(sibling, failed), BatchPhase.FINISHED, BatchInstallPolicy.SAVE_ONLY,
            queueOrigin = BatchQueueOrigin.LIVE_MANUAL)
        // The install outcome is still authoritative if saving the installed-app metadata failed.
        assertNull(result.installedInputForRetry(queued, queued, false, null))
        val original = SelectedApp.Local("pkg", "1.0", File("original.apk"), false, versionCode = 42L)
        assertEquals(original, result.installedInputForRetry(queued, queued, false, original))
        val stale = failed.copy(state = BatchItemState.READY)
        val retry = result.copy(phase = BatchPhase.PREFLIGHT, resultBeforeRetry = result, items = listOf(sibling, stale))
        assertFalse(retry.canStartBatchPatch())
        val safe = requireNotNull(retry.withResolvedAttachment(stale, stale.copy(input = original)))
        assertTrue(safe.canStartBatchPatch())
        assertTrue(safe.items.first() === sibling)
        assertEquals(listOf(failed.key), safe.runnable.map { it.key })

        for (other in listOf(sibling.copy(installedPackageName = "renamed"),
            sibling.copy(installOutcome = BatchInstallOutcome.FAILED))) {
            val unchanged = result.copy(items = listOf(other, failed))
            assertEquals(queued, unchanged.installedInputForRetry(queued, queued, false, null))
        }
        val unrelated = queued.copy(packageName = "another.app")
        assertEquals(unrelated, result.installedInputForRetry(unrelated, unrelated, false, null))
    }

    @Test
    fun `edited dashboard retries keep the request but need the exact original after an update or uninstall`() {
        val queued = SelectedApp.Installed("pkg", "1.0", 42L)
        val chosen = mapOf(7 to setOf("Chosen"))
        val options = mapOf(7 to mapOf("Chosen" to mapOf("choice" to "custom")))
        val initial = BatchPatchItem("pkg", "App", "1.0", 42L, queued, mapOf(7 to setOf("Default")), emptyMap(),
            bundles = listOf(BatchBundleRef(7, "Bundle", null, setOf("Default", "Chosen"))),
            state = BatchItemState.READY, useMount = true)
        val failed = initial.withPickerConfiguration(chosen, options).copy(state = BatchItemState.FAILED)
        val result = BatchRunState(listOf(failed), BatchPhase.FINISHED, BatchInstallPolicy.SAVE_ONLY)
        val request = requireNotNull(failed.heldBatchConfiguration())
        val original = SelectedApp.Local("pkg", "1.0", File("original.apk"), false, versionCode = 42L)
        assertEquals(queued, result.installedInputForRetry(queued, queued, false, null))
        for (current in listOf(null, queued.copy(version = "2.0"), queued.copy(versionCode = 43L))) {
            assertNull(result.installedInputForRetry(queued, current, false, null))
            assertNull(result.installedInputForRetry(queued, current, false, original.copy(versionCode = 43L)))
            assertEquals(original, result.installedInputForRetry(queued, current, false, original))
        }
        val waiting = BatchPatchItem("pkg", "App", null, null, null, emptyMap(), emptyMap(),
            bundles = emptyList(), state = BatchItemState.NEEDS_APK).retainBatchRequest(request, failed.useMount)
        assertEquals(chosen, waiting.selection)
        assertEquals(options, waiting.options)
        assertEquals(request, waiting.heldBatchConfiguration())
        assertTrue(waiting.useMount && waiting.canAttachInput && !waiting.state.isRunnable)
        assertNull(result.installedInputForRetry(queued, queued, true, null))
        for (wrong in listOf(original.copy(version = "2.0"), original.copy(versionCode = 43L),
            original.copy(packageName = "other"), original.copy(versionCode = null))) {
            assertNull(result.installedInputForRetry(queued, queued, true, wrong))
        }
        val unknown = queued.copy(versionCode = null)
        assertNull(result.installedInputForRetry(unknown, unknown, false, original))
    }

    @Test
    fun `a consumed saved variant never becomes the attachment package or borrows a sibling's record`() {
        val saved = record("renamed__bundle_old", InstallType.SAVED, 1L, "pkg")
        val records = listOf(record("pkg", InstallType.DEFAULT, 2L), record("pkg__bundle_other", InstallType.SAVED, 3L, "pkg"))
        val failed = restoredFailure(10 to "original").copy(key = "pkg#2", sourceEntryKey = saved.currentPackageName,
            useMount = true, signatureWorkflow = PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true))
        val retry = requireNotNull(failed.forRestoredManualRetry())
        assertEquals(saved, resolveBatchTarget(records + saved, retry.sourceEntryKey, retry.packageName).record)
        val target = resolveBatchTarget(records, retry.sourceEntryKey, retry.packageName)
        assertEquals(BatchTarget("pkg", null), target)
        val request = requireNotNull(retry.heldBatchConfiguration())
        val bad = retry.copy(packageName = target.packageName, sourceEntryKey = target.record?.currentPackageName,
            message = "wrong.app", selectionPayload = null, selection = emptyMap(), pendingMorpheOptions = null)
            .retainBatchRequest(request, retry.useMount)
        assertEquals(BatchItemState.NEEDS_APK, bad.state)
        assertEquals(target, resolveBatchTarget(records, bad.sourceEntryKey, bad.packageName))
        assertEquals(request, bad.heldBatchConfiguration())
        val ready = requireNotNull(bad.heldBatchConfiguration()).withRetrySources(20 to "original").attachRetry(20)
            .copy(key = bad.key, signatureWorkflow = bad.signatureWorkflow, useMount = bad.useMount)
        assertEquals(BatchItemState.READY, ready.state)
        val entry = requireNotNull(ready.toManualRetryEntry())
        assertEquals("pkg#2", entry.key)
        assertNull(entry.sourceEntryKey)
        assertEquals(failed.signatureWorkflow, entry.signatureWorkflow)
        assertTrue(entry.useMount)
        val failedPlan = entry.copy(sourceEntryKey = saved.currentPackageName).failedPlanItem("unavailable")
        assertEquals(target, resolveBatchTarget(records, failedPlan.sourceEntryKey, failedPlan.packageName))
        val next = requireNotNull(failedPlan.toManualRetryEntry()).requestedConfiguration()
        assertEquals(request.restoredRequest, next.restoredRequest)
        assertEquals(ready.options[20], next.withRetrySources(30 to "original").attachRetry(30).options[30])
    }

    @Test
    fun `restored requests follow their endpoint across bad attachments and repeated retries`() {
        val failed = restoredFailure(10 to "original")
        val retry = requireNotNull(failed.forRestoredManualRetry())
        val manual = requireNotNull(retry.heldBatchConfiguration())
        val planned = requireNotNull(failed.copy(preserveOnAttach = true).heldBatchConfiguration())
        assertEquals(manual, planned)
        val bad = retry.copy(selectionPayload = null, pendingMorpheOptions = null, selection = emptyMap())
            .retainBatchRequest(manual, null)
        val retained = requireNotNull(bad.heldBatchConfiguration())
        assertEquals(manual, retained)
        val current = retained.withRetrySources(10 to "unrelated", 20 to "original")
        assertEquals(20, current.pendingOptions?.bundles?.single()?.bundleUid)
        val attached = current.attachRetry(10, 20)
        assertEquals(BatchItemState.READY, attached.state)
        assertEquals(mapOf(20 to setOf("Ads")), attached.selection)
        assertEquals(mapOf(20 to mapOf("Ads" to mapOf("color" to "original"))), attached.options)
        assertNull(attached.selectionPayload)

        val again = requireNotNull(attached.toManualRetryEntry()).requestedConfiguration()
        assertEquals(again, attached.heldBatchConfiguration())
        val moved = again.withRetrySources(20 to "other", 30 to "original").attachRetry(20, 30)
        assertEquals(mapOf(30 to setOf("Ads")), moved.selection)
        assertEquals(attached.options[20], moved.options[30])
        val edit = attached.withPickerConfiguration(mapOf(10 to setOf("Ads")),
            mapOf(10 to mapOf("Ads" to mapOf("color" to "custom"))))
        val live = requireNotNull(edit.heldBatchConfiguration()).withRetrySources(10 to "unrelated", 30 to "original")
        assertEquals(edit.selection, live.selection)
        assertEquals(edit.options, live.options)
    }

    @Test
    fun `a restored download keeps only the resolved phone request across APK edits and source moves`() {
        val builds = mapOf("Phone" to "MOBILE", "TV" to "TV")
        val metadata = BundleMetadata(PatchBundleType.MORPHE, builds.map { (name, factor) -> mapOf(
            "name" to name, "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to factor)),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String", "required" to true)),
        ) })
        val options = builds.keys.associateWith { mapOf("color" to SerializedValue.fromValue(it)) }
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(10, builds.keys.toList(), options,
            sourceEndpoint = "https://example.test/original")))
        val failed = BatchPatchItem("pkg", "App", "1", null, null, restoreBatchSelection(payload), emptyMap(),
            selectionPayload = payload, bundles = emptyList(), state = BatchItemState.FAILED,
            downloadScope = DownloadPatchScope(followsDefaults = true, allowUniversal = false))
        val retry = requireNotNull(failed.forRestoredManualRetry())

        fun attach(item: BatchPatchItem, build: String?, version: String, vararg origins: Pair<Int, String>) =
            withRetryBundles(*origins) { sources ->
                val request = requireNotNull(item.heldBatchConfiguration())
                val chosen = request.forCurrentSources(sources.associateBy { it.uid })
                val scoped = sources.associate { source ->
                    source.uid to PatchBundleInfo.Global("Bundle", null, source.uid, PatchBundleType.MORPHE, true,
                        metadata.patches).forPackage("pkg", version, apkFormFactor = build)
                }
                val refs = scoped.values.map { bundle ->
                    BatchBundleRef(bundle.uid, "Bundle", null, bundle.patchSequence(false).map { it.name }.toSet())
                }
                val selected = chosen.selectionForInput(scoped) { error("The queue did not reset to picker defaults") }
                val plan = resolveBatchApkConfiguration("pkg", scoped, refs, selected, chosen.options.orEmpty(),
                    chosen.pendingOptions, chosen.preserveOnAttach, chosen.missingSources)
                BatchPatchItem("pkg", "App", version, null, SelectedApp.Installed("pkg", version), plan.selection,
                    plan.options, bundles = refs, state = plan.stateForInput(true, false), preserveOnAttach = true,
                    patchReview = plan.review, optionBundles = scoped,
                    pendingMorpheOptions = if (plan.needsApk) chosen.pendingOptions else
                        chosen.pendingOptions?.restoreVisibleOptions(scoped)?.pendingOptions,
                    downloadScope = request.scopeForRetry(plan.needsApk)).retainBatchRequest(chosen, null, sources)
            }

        val waiting = attach(retry, null, "1", 10 to "original")
        assertEquals(BatchItemState.NEEDS_APK, waiting.state)
        assertEquals(payload, waiting.selectionPayload)
        assertEquals(retry.downloadScope, waiting.downloadScope)
        val phone = attach(waiting, "MOBILE", "1", 10 to "reused", 20 to "original")
        assertEquals(BatchItemState.READY, phone.state)
        assertEquals(mapOf(20 to setOf("Phone")), phone.selection)
        assertEquals(DownloadPatchScope(allowUniversal = false), phone.downloadScope)
        assertNull(phone.pendingMorpheOptions)
        assertNull(phone.selectionPayload)
        val pinned = requireNotNull(phone.restoredRequest).bundles.single()
        assertEquals(listOf("Phone"), pinned.patches)
        assertEquals(mapOf("Phone" to options.getValue("Phone")), pinned.options)

        val edited = attach(phone, "MOBILE", "2", 20 to "reused", 30 to "original")
        assertEquals(BatchItemState.READY, edited.state)
        assertEquals(mapOf(30 to setOf("Phone")), edited.selection)
        assertEquals(mapOf(30 to mapOf("Phone" to mapOf("color" to "Phone"))), edited.options)
        assertEquals(BatchItemState.NEEDS_APK, attach(edited, "TV", "2", 30 to "original").state)

        // An option review consumes the download scope too. Reattaching must not bring back the phone patch.
        val incomplete = payload.copy(bundles = payload.bundles.map { it.copy(options = it.options - "TV") })
        val restored = requireNotNull(failed.copy(selectionPayload = incomplete).forRestoredManualRetry())
        val tv = attach(restored, "TV", "1", 20 to "original")
        assertEquals(BatchItemState.MISSING_PATCHES, tv.state)
        assertEquals(BatchSelectionIssue.RequiredOptions(listOf("TV")), tv.patchReview?.issue)
        assertEquals(listOf("TV"), requireNotNull(tv.restoredRequest).bundles.single().patches)
        assertEquals(BatchItemState.MISSING_PATCHES, attach(tv, "TV", "2", 30 to "original").state)
        assertEquals(BatchItemState.NEEDS_APK, attach(tv, "MOBILE", "2", 30 to "original").state)
    }

    @Test
    fun `displaced sources block identical patches and keep only matched options in the review`() {
        val failed = restoredFailure(10 to "missing", 20 to "kept")
        val retry = requireNotNull(failed.forRestoredManualRetry())
        val request = requireNotNull(retry.heldBatchConfiguration())
        val missing = request.withRetrySources(10 to "unrelated")
        assertTrue(missing.selection.isEmpty())
        assertNull(missing.pendingOptions)
        val rejected = missing.attachRetry(10)
        assertEquals(BatchItemState.MISSING_PATCHES, rejected.state)
        assertEquals(failed.selection, rejected.patchReview?.missing)
        assertTrue(requireNotNull(rejected.patchReview).selection.isEmpty())
        assertEquals(BatchItemState.NEEDS_APK, request.withRetrySources().attachRetry().state)

        // The surviving source moved into the missing source's old slot.
        val partial = request.withRetrySources(10 to "kept").attachRetry(10)
        assertEquals(BatchItemState.MISSING_PATCHES, partial.state)
        val review = requireNotNull(partial.patchReview)
        assertEquals(mapOf(10 to setOf("Ads")), review.missing)
        assertEquals(mapOf(10 to setOf("Ads")), review.selection)
        assertEquals(mapOf(10 to mapOf("Ads" to mapOf("color" to "kept"))), review.options)
        assertEquals(failed.selectionPayload, requireNotNull(partial.selectionPayload).withBatchPreflightOptions(partial))
        val repaired = requireNotNull(partial.heldBatchConfiguration())
            .withRetrySources(10 to "kept", 30 to "missing").attachRetry(10, 30)
        assertEquals(BatchItemState.READY, repaired.state)
        assertEquals("missing", repaired.options[30]?.get("Ads")?.get("color"))
        assertEquals("kept", repaired.options[10]?.get("Ads")?.get("color"))
        val accepted = partial.withPickerConfiguration(review.selection, review.options)
        assertEquals(BatchItemState.READY, accepted.state)
        assertNull(requireNotNull(accepted.heldBatchConfiguration()).restoredRequest)

        val reset = requireNotNull(failed.copy(followsPickerDefaults = true).forRestoredManualRetry())
        val defaults = requireNotNull(reset.heldBatchConfiguration()).withRetrySources(10 to "unrelated").attachRetry(10)
        assertEquals(BatchItemState.READY, defaults.state)
        assertEquals(mapOf(10 to setOf("Default")), defaults.selection)
        assertTrue(defaults.options.isEmpty())
    }

    @Test
    fun `a saved batch with no surviving sources never runs unrelated defaults`() {
        val payload = requireNotNull(restoredFailure(10 to "original").selectionPayload)
        val request = requireNotNull(payload.unavailableBatchRequest(emptyMap()))
        val blocked = request.attachRetry(10)
        assertEquals(BatchItemState.MISSING_PATCHES, blocked.state)
        assertEquals(emptyMap(), blocked.pickerSelection)
        assertEquals(payload, blocked.selectionPayload)
        // The picker opened empty. Choosing the new source is not an implicit match by UID.
        val review = requireNotNull(blocked.patchReview)
        val chosen = mapOf(10 to setOf("Ads"))
        assertEquals(blocked, blocked.withPickerConfiguration(chosen, emptyMap()))
        assertEquals(blocked, blocked.withPickerConfiguration(chosen, emptyMap(), reviewed = review.copy()))
        assertEquals(blocked, blocked.withPickerConfiguration(mapOf(10 to setOf("Removed")), emptyMap(), reviewed = review))
        val replacement = blocked.withPickerConfiguration(chosen, emptyMap(), reviewed = review)
        assertEquals(BatchItemState.READY, replacement.state)
        assertNull(replacement.restoredRequest)
        assertTrue(replacement.options.isEmpty())
        val held = requireNotNull(blocked.heldBatchConfiguration())
        assertEquals(BatchItemState.MISSING_PATCHES, held.withRetrySources(10 to "other").attachRetry(10).state)
        val repaired = held.withRetrySources(10 to "other", 20 to "original").attachRetry(10, 20)
        assertEquals(mapOf(20 to setOf("Ads")), repaired.selection)
        assertEquals("original", repaired.options[20]?.get("Ads")?.get("color"))
        assertNull(payload.unavailableBatchRequest(repaired.selection))
        assertNull(PatchProfilePayload(emptyList()).unavailableBatchRequest(emptyMap()))
    }

    private fun restoredFailure(vararg rows: Pair<Int, String>): BatchPatchItem {
        val payload = PatchProfilePayload(rows.map { (uid, origin) ->
            PatchProfilePayload.Bundle(uid, listOf("Ads"), mapOf("Ads" to mapOf("color" to SerializedValue.fromValue(origin))),
                sourceEndpoint = "https://example.test/$origin")
        })
        return BatchPatchItem("pkg", "App", "1", null, null, restoreBatchSelection(payload), emptyMap(),
            selectionPayload = payload, pendingMorpheOptions = payload, bundles = emptyList(), state = BatchItemState.FAILED)
    }

    private fun BatchConfiguration.withRetrySources(vararg sources: Pair<Int, String>): BatchConfiguration =
        withRetryBundles(*sources) { bundles -> forCurrentSources(bundles.associateBy { it.uid }) }

    private fun <T> withRetryBundles(vararg sources: Pair<Int, String>, block: (List<JsonPatchBundle>) -> T): T {
        val dir = Files.createTempDirectory("batch-retry").toFile()
        return try {
            block(sources.map { (uid, origin) ->
                JsonPatchBundle("Remote", uid, null, null, null, null, null,
                    dir, "https://example.test/$origin/", false, true, null, true)
            })
        } finally { dir.deleteRecursively() }
    }

    private fun BatchConfiguration.attachRetry(vararg ids: Int): BatchPatchItem {
        val metadata = BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "Default"),
            mapOf("name" to "Ads", "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")))))
        val scoped = ids.associateWith { uid ->
            PatchBundleInfo.Global("Bundle", null, uid, PatchBundleType.MORPHE, true, metadata.patches).forPackage("pkg", "1")
        }
        val refs = ids.map { BatchBundleRef(it, "Bundle", null, setOf("Default", "Ads")) }
        val plan = resolveBatchApkConfiguration("pkg", scoped, refs, selectionForInput { ids.associateWith { setOf("Default") } },
            options.orEmpty(), pendingOptions, preserveOnAttach, missingSources)
        return BatchPatchItem("pkg", "App", "1", null, SelectedApp.Installed("pkg", "1"), plan.selection, plan.options,
            bundles = refs, state = plan.stateForInput(refs.isNotEmpty(), false), patchReview = plan.review,
            pendingMorpheOptions = pendingOptions.takeIf { plan.needsApk }, preserveOnAttach = preserveOnAttach,
            followsPickerDefaults = followsPickerDefaults).retainBatchRequest(this, null)
    }

    @Test
    fun `manual submissions cannot lose half their patches before first preflight`() {
        val selection = mapOf(7 to setOf("Kept", "Removed"))
        val options = mapOf(7 to mapOf("Kept" to mapOf("color" to "blue"), "Removed" to mapOf("size" to "large")))
        val entry = ManualBatchPatchEntry(app.universal.patch.manager.ui.model.SelectedApp.Search("pkg", "1"),
            selection, options, useMount = false)
        val scope = PatchBundleInfo.Global("Bundle", null, 7, PatchBundleType.REVANCED, true,
            BundleMetadata(PatchBundleType.REVANCED, listOf(mapOf("name" to "Kept"))).patches).forPackage("pkg", "1")
        val refs = listOf(BatchBundleRef(7, "Bundle", null, setOf("Kept")))
        val plan = resolveBatchApkConfiguration("pkg", mapOf(7 to scope), refs, entry.selection, entry.options,
            entry.pendingMorpheOptions, preserveOnAttach = entry.preserveOnAttach)
        assertTrue(plan.needsApk)
        assertEquals(selection, plan.selection)
        assertEquals(options, plan.options)
        val review = requireNotNull(plan.review)
        val item = BatchPatchItem("pkg", "App", "1", null, entry.input, plan.selection, plan.options,
            bundles = refs, state = plan.stateForInput(hasBundles = true, versionMismatch = false),
            patchReview = review, preserveOnAttach = true)
        assertEquals(BatchItemState.MISSING_PATCHES, item.state)
        assertFalse(item.state.isRunnable)
        assertTrue(item.canEditPatches && item.canAttachInput)
        assertEquals(mapOf(7 to setOf("Removed")), review.missing)
        assertEquals(mapOf(7 to setOf("Kept")), item.pickerSelection)
        assertEquals(mapOf(7 to mapOf("Kept" to mapOf("color" to "blue"))), review.options)
        assertEquals(entry.requestedConfiguration(), item.heldBatchConfiguration())
        assertEquals(item, item.withVersionOverride())
        assertEquals(item, item.withPickerConfiguration(selection, options))

        val replacement = requireNotNull(item.pickerSelection)
        val saved = item.withPickerConfiguration(replacement, review.options)
        assertEquals(BatchItemState.READY, saved.state)
        assertNull(saved.patchReview)
        assertEquals(replacement, saved.selection)
        assertEquals(review.options, saved.options)
        assertEquals(replacement, saved.toManualRetryEntry()?.selection)
        val mismatch = item.copy(patchReview = review.copy(versionMismatch = true))
            .withPickerConfiguration(replacement, review.options)
        assertEquals(BatchItemState.VERSION_MISMATCH, mismatch.state)
        assertEquals(BatchItemState.READY, mismatch.withVersionOverride().state)
    }

    @Test
    fun `reset follows the attached Morphe build without restoring hidden universal patches`() {
        val pkg = "test.app"
        fun patch(name: String, factor: String) = mapOf("name" to name, "compatiblePackages" to
            listOf(mapOf("packageName" to pkg, "formFactor" to factor)))
        val rows = listOf(patch("Phone", "MOBILE"), patch("TV", "TV"),
            mapOf("name" to "Universal", "availability" to mapOf("STANDARD" to "REQUIRED")))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        val both = mapOf(1 to setOf("Phone", "TV"))
        val row = BatchPatchItem(pkg, pkg, "1", null, SelectedApp.Search(pkg, "1"), emptyMap(), emptyMap(),
            bundles = listOf(BatchBundleRef(1, "Bundle", null, both.getValue(1) + "Universal")),
            state = BatchItemState.NO_PATCHES, apkRequiredPatchKeys = both)
        fun attach(request: BatchConfiguration, build: String?): BatchApkConfiguration {
            val scoped = bundle.forPackage(pkg, "1", apkFormFactor = build)
            val visible = scoped.forPreflight(allowUniversal = true, downloadScope = request.downloadScope)
            val patches = visible.patchSequence(false).associateBy { it.name }
            val refs = if (patches.isEmpty()) emptyList() else listOf(BatchBundleRef(1, "Bundle", null, patches.keys))
            val installer = PatchInstallerType.STANDARD
            val requested = request.selectionForInput(mapOf(1 to scoped)) {
                mapOf(1 to patches.filterValues { it.defaultSelected(installer) }.keys)
            }
            return resolveBatchApkConfiguration(pkg, mapOf(1 to scoped), refs, requested,
                request.options.orEmpty(), request.pendingOptions, request.preserveOnAttach) {
                it.applyAvailability(installer, mapOf(1 to patches))
            }
        }
        val reset = row.withPickerConfiguration(both, emptyMap(), followsDefaults = true, allowUniversal = false)
        assertEquals(BatchItemState.NEEDS_APK, reset.state)
        assertNull(reset.pickerSelection)
        val request = requireNotNull(reset.heldBatchConfiguration())
        assertTrue(attach(request, null).needsApk)
        assertFalse(reset.canReplaceInput) // The separate Attach APK action is already visible.
        val unsupported = attach(request, "WEARABLE")
        assertTrue(unsupported.selection.isEmpty())
        val empty = reset.copy(input = SelectedApp.Installed(pkg, "1"), bundles = emptyList(),
            selection = unsupported.selection, patchReview = unsupported.review, apkRequiredPatchKeys = unsupported.apkRequiredKeys,
            state = unsupported.stateForInput(hasBundles = false, versionMismatch = false))
        assertEquals(BatchItemState.NO_PATCHES, empty.state)
        assertFalse(empty.canEditPatches)
        assertTrue(empty.canReplaceInput)
        assertFalse(empty.copy(state = BatchItemState.EXCLUDED).canReplaceInput)
        assertFalse(empty.copy(state = BatchItemState.SUCCEEDED).canReplaceInput)
        val replacement = attach(requireNotNull(empty.heldBatchConfiguration()), "MOBILE")
        assertEquals(mapOf(1 to setOf("Phone")), replacement.selection)
        assertEquals(BatchItemState.READY, replacement.stateForInput(true, false))

        val retry = requireNotNull(reset.toManualRetryEntry()).requestedConfiguration()
        for ((factor, name) in listOf("MOBILE" to "Phone", "TV" to "TV")) {
            val attached = attach(retry, factor)
            assertFalse(attached.needsApk)
            assertEquals(mapOf(1 to setOf(name)), attached.selection)
            assertEquals(false, retry.scopeForRetry(attached.needsApk)?.allowUniversal)
        }
        val custom = row.withPickerConfiguration(both, emptyMap(), allowUniversal = false)
        assertTrue(attach(requireNotNull(custom.heldBatchConfiguration()), "TV").needsApk)
        // A queued download can narrow its original defaults once, not on every retry.
        val queued = request.copy(followsPickerDefaults = false, preserveOnAttach = true)
        val phone = attach(queued, "MOBILE")
        assertEquals(mapOf(1 to setOf("Phone")), phone.selection)
        val pinned = queued.copy(selection = phone.selection, downloadScope = queued.scopeForRetry(phone.needsApk))
        assertTrue(attach(pinned, "TV").needsApk)
        assertEquals(phone.selection, attach(pinned, "MOBILE").selection)

        val enabled = reset.withPickerConfiguration(both, emptyMap(), followsDefaults = true, allowUniversal = true)
        val mobile = attach(requireNotNull(enabled.heldBatchConfiguration()), "MOBILE")
        assertEquals(setOf("Phone", "Universal"), mobile.selection[1])
    }

    @Test fun batchDefaultsAndExplicitTvRequestsHonorThePreferenceWithoutADownloadScope() {
        val pkg = "test.app"
        val rows = listOf(
            mapOf("name" to "Visible", "use" to true, "compatiblePackages" to listOf(mapOf("packageName" to pkg))),
            mapOf("name" to "Mixed", "availability" to mapOf("STANDARD" to "REQUIRED"),
                "compatiblePackages" to listOf(
                    mapOf("packageName" to pkg, "formFactor" to "MOBILE"),
                    mapOf("packageName" to null, "formFactor" to "TV"),
                )),
        )
        val source = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        val tv = source.forPackage(pkg, "1", apkFormFactor = "TV")
        val scoped = mapOf(1 to tv)
        val installer = PatchInstallerType.STANDARD
        fun attach(request: BatchConfiguration?, allowUniversal: Boolean): BatchApkConfiguration {
            val visible = tv.forPreflight(allowUniversal, request?.downloadScope)
            val patches = visible.patchSequence(false).associateBy { it.name }
            val refs = listOf(BatchBundleRef(1, "Bundle", null, patches.keys))
            val selection = request.selectionForInput(scoped) {
                mapOf(1 to patches.filterValues { it.defaultSelected(installer) }.keys)
            }
            return resolveBatchApkConfiguration(pkg, scoped, refs, selection, emptyMap(), null,
                preserveOnAttach = request?.preserveOnAttach == true) {
                it.applyAvailability(installer, mapOf(1 to patches))
            }
        }
        val visible = mapOf(1 to setOf("Visible"))
        val explicit = BatchConfiguration(visible, preserveOnAttach = true)
        for (request in listOf(null, explicit, explicit.copy(downloadScope = DownloadPatchScope()))) {
            val plan = attach(request, allowUniversal = false)
            assertEquals(visible, plan.selection)
            assertFalse(plan.needsApk)
            assertNull(plan.review)
        }
        assertEquals(setOf("Visible", "Mixed"), attach(explicit, allowUniversal = true).selection[1])
        val stale = explicit.copy(selection = mapOf(1 to setOf("Visible", "Mixed")))
        val review = requireNotNull(attach(stale, allowUniversal = false).review)
        assertEquals(visible, review.selection)
        assertEquals(mapOf(1 to setOf("Mixed")), review.missing)
    }

    @Test fun wildcardBuildRestrictionsSurviveUntilAnApkIsAttached() {
        val pkg = "test.app"
        fun target(name: String?, factor: String?) = mapOf("packageName" to name, "formFactor" to factor)
        fun row(name: String, vararg targets: Map<String, String?>) = mapOf(
            "name" to name, "compatiblePackages" to targets.toList())
        val rows = listOf(row("TV only", target(null, "TV")), row("Phone", target(pkg, "MOBILE")),
            row("TV and phone", target(null, "TV"), target(pkg, "MOBILE")),
            row("Any build", target(null, null)))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        fun plan(name: String, factor: String? = null): BatchApkConfiguration {
            val scoped = bundle.forPackage(pkg, "1", apkFormFactor = factor)
            val refs = listOf(BatchBundleRef(1, "Bundle", null, scoped.patches.map { it.name }.toSet()))
            return resolveBatchApkConfiguration(pkg, mapOf(1 to scoped), refs, mapOf(1 to setOf(name)),
                emptyMap(), null, preserveOnAttach = true)
        }
        assertTrue(plan("TV only").needsApk)
        assertTrue(plan("Phone").needsApk)
        assertFalse(plan("Any build").needsApk)
        assertFalse(plan("TV only", "TV").needsApk)
        assertTrue(plan("TV only", "MOBILE").needsApk)
        assertTrue(plan("TV and phone").needsApk) // The actual APK could also be a watch.
        assertTrue(plan("TV and phone", "WEARABLE").needsApk)
        assertFalse(plan("TV and phone", "MOBILE").needsApk)
    }

    @Test
    fun `batch waits for the APK before choosing a build or decoding legacy options`() {
        val pkg = "test.app"
        fun variant(id: String, build: String) = mapOf(
            "name" to "Ads", "selectionId" to id,
            "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to build)),
            "options" to listOf("color", "size").map { mapOf("key" to it, "type" to "kotlin.String") },
        )
        val rows = listOf(variant("phone", "MOBILE"), variant("tv", "TV"), mapOf("name" to "Common"))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches)
        val pending = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(), mapOf(
            "Ads" to mapOf("color" to SerializedValue.fromValue("legacy"), "size" to SerializedValue.fromValue("large"))
        ))))
        val explicit = mapOf(1 to mapOf("tv" to mapOf("color" to null), "phone" to mapOf("color" to "mobile")))
        fun plan(keys: Set<String>, build: String? = null): BatchApkConfiguration {
            val scope = bundle.forPackage(pkg, "1", apkFormFactor = build)
            val refs = listOf(BatchBundleRef(1, "Bundle", null, scope.patches.map { it.name }.toSet()))
            return resolveBatchApkConfiguration(pkg, mapOf(1 to scope), refs, mapOf(1 to keys), explicit, pending)
        }

        val both = setOf("tv", "phone", "Common")
        val remote = plan(both)
        assertTrue(remote.needsApk)
        assertEquals(mapOf(1 to both), remote.selection)
        assertEquals(explicit, remote.options)
        assertEquals(BatchItemState.NEEDS_APK, resolveManualBatchItemState(
            BatchItemState.VERSION_MISMATCH, true, true, true, needsBuildApk = remote.needsApk))

        val attached = plan(remote.selection.getValue(1), "TV")
        assertFalse(attached.needsApk)
        assertEquals(setOf("tv", "Common"), attached.selection[1])
        assertEquals(mapOf("tv" to mapOf("color" to null, "size" to "large")), attached.options[1])
        val wrong = plan(setOf("phone", "Common"), "TV")
        assertTrue(wrong.needsApk)
        assertEquals(setOf("phone", "Common"), wrong.selection[1])
        assertTrue(plan(setOf("Ads", "Common")).needsApk)
        assertEquals(setOf("phone", "Common"), plan(setOf("Ads", "Common"), "MOBILE").selection[1])

        val tvScope = bundle.forPackage(pkg, "1", apkFormFactor = "TV")
        val wrongBuild = mapOf(1 to setOf("phone", "Common", "Removed"))
        val blocked = resolveBatchApkConfiguration(pkg, mapOf(1 to tvScope),
            listOf(BatchBundleRef(1, "Bundle", null, setOf("Common", "tv"))), wrongBuild, explicit,
            pending, preserveOnAttach = true)
        assertNull(blocked.review)
        assertEquals(wrongBuild, blocked.selection)
        assertEquals(explicit, blocked.options)
        assertEquals(BatchItemState.NEEDS_APK, blocked.stateForInput(hasBundles = true, versionMismatch = true))
        val wrongVersion = resolveBatchApkConfiguration(pkg, mapOf(1 to tvScope),
            listOf(BatchBundleRef(1, "Bundle", null, setOf("Common"))), mapOf(1 to both), explicit,
            pending, preserveOnAttach = true)
        assertTrue(wrongVersion.needsApk)
        assertEquals(remote.selection, wrongVersion.selection)

        val common = plan(setOf("Common"))
        assertFalse(common.needsApk) // A deferred option on an unselected patch does not block downloads.
        assertTrue(common.options.isEmpty())
        assertTrue(mapOf(1 to setOf("tv")).requiresBatchApk(common.apkRequiredKeys)) // preflight editor

        val visible = bundle.forPackage(pkg, "1").patches.mapTo(mutableSetOf()) { it.name }
        val row = BatchPatchItem(pkg, pkg, "1", null, app.universal.patch.manager.ui.model.SelectedApp.Search(pkg, "1"),
            common.selection, emptyMap(), bundles = listOf(BatchBundleRef(1, "Bundle", null, visible)),
            state = BatchItemState.READY, apkRequiredPatchKeys = common.apkRequiredKeys)
        assertTrue(row.canAttachDownloader)
        val waitingForInput = row.copy(state = BatchItemState.NEEDS_APK)
        assertFalse(waitingForInput.canAttachDownloader)
        assertTrue(waitingForInput.copy(input = null).canAttachDownloader)
        val local = SelectedApp.Local(pkg, "1", File("television.apk"), temporary = true)
        val ready = row.copy(input = local, selection = attached.selection, options = attached.options,
            preserveOnAttach = true, apkRequiredPatchKeys = attached.apkRequiredKeys,
            downloadBuildPatchKeys = mapOf(1 to tvScope.batchApkRequiredKeys(pkg, pending, explicit.getValue(1).keys,
                forDownload = true)))
        assertTrue(ready.canReplaceInput)
        assertFalse(ready.canAttachDownloader)
        assertTrue(ready.withPickerConfiguration(common.selection, emptyMap()).canAttachDownloader)
        val metadata = requireNotNull(row.input)
        val blockedDownload = row.copy(selection = remote.selection, state = remote.stateForInput(true, false))
        assertFalse(blockedDownload.canAttachDownloader)
        assertFalse(blockedDownload.acceptsAttachment(metadata))
        assertTrue(blockedDownload.acceptsAttachment(local))
        for (fixable in listOf(BatchItemState.READY, BatchItemState.VERSION_MISMATCH,
            BatchItemState.MISSING_PATCHES, BatchItemState.NO_PATCHES)) {
            assertTrue(row.copy(state = fixable).acceptsAttachment(metadata))
        }
        for (prior in listOf(BatchItemState.READY, BatchItemState.VERSION_MISMATCH)) {
            val waiting = row.copy(state = prior).withPickerConfiguration(mapOf(1 to setOf("tv", "Common")), emptyMap())
            assertEquals(BatchItemState.NEEDS_APK, waiting.state)
            assertFalse(waiting.state.isRunnable)
            assertFalse(waiting.canAttachDownloader)
            assertTrue(waiting.canEditPatches)
            assertEquals(waiting.selection, waiting.pickerSelection)
            assertEquals(waiting, waiting.withPickerConfiguration(wrongBuild, emptyMap()))
            val revised = waiting.withPickerConfiguration(mapOf(1 to setOf("phone")), emptyMap())
            assertEquals(BatchItemState.NEEDS_APK, revised.state)
            assertEquals(prior, revised.withPickerConfiguration(common.selection, emptyMap()).state)
        }
        // A wrong-build attachment is not a reversible edit from this picker.
        assertFalse(row.copy(state = BatchItemState.NEEDS_APK, selection = wrongBuild).canEditPatches)
    }

    @Test
    fun `held queue options survive a result restore and match live reattachment`() {
        val pkg = "test.app"
        val metadata = listOf("MOBILE" to "phone", "TV" to "tv").map { (build, id) -> mapOf(
            "name" to "Ads", "selectionId" to id,
            "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to build)),
            "options" to listOf("size", "color", "mode").map { mapOf("key" to it, "type" to "kotlin.String") },
        ) }
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, metadata).patches)
        val ids = mapOf(1 to setOf("phone", "tv"))
        val typed = mapOf(1 to mapOf("Ads" to mapOf("size" to "large", "color" to "red", "mode" to "old"),
            "tv" to mapOf("mode" to null)))
        val deferred = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, emptyList(), mapOf(
            "tv" to mapOf("color" to SerializedValue.fromValue(null)),
            "Ads" to mapOf("size" to SerializedValue.fromValue("old")),
        ))))
        val held = BatchPatchItem(pkg, pkg, "1", null, null, ids, typed, bundles = emptyList(),
            state = BatchItemState.NEEDS_APK, pendingMorpheOptions = deferred, preserveOnAttach = true)
        val attached = bundle.forPackage(pkg, "1", apkFormFactor = "TV")
        val refs = listOf(BatchBundleRef(1, "Bundle", null, setOf("tv")))
        val live = resolveBatchApkConfiguration(pkg, mapOf(1 to attached), refs, held.selection,
            held.options, held.pendingMorpheOptions, preserveOnAttach = true)
        val metadataOnly = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, ids.getValue(1).toList(), emptyMap())))
        val saved = metadataOnly.withBatchPreflightOptions(held)
        val restored = resolveBatchApkConfiguration(pkg, mapOf(1 to attached), refs, restoreBatchSelection(saved),
            emptyMap(), saved, preserveOnAttach = true)
        assertFalse(live.needsApk)
        assertEquals(mapOf(1 to setOf("tv")), live.selection)
        assertEquals(mapOf(1 to mapOf("tv" to mapOf("size" to "large", "color" to null, "mode" to null))), live.options)
        assertEquals(live, restored)
        assertEquals(BatchItemState.NEEDS_APK, held.copy(state = BatchItemState.VERSION_MISMATCH).forRetryPreflight().state)
        assertEquals(BatchItemState.NEEDS_APK, held.copy(state = BatchItemState.EXCLUDED).forRetryPreflight().restoreState)
        val missingInput = held.copy(state = BatchItemState.VERSION_MISMATCH).withVersionOverride()
        assertEquals(BatchItemState.NEEDS_APK, missingInput.state)
        assertFalse(missingInput.forceVersionMismatch)
        val mismatched = held.copy(input = app.universal.patch.manager.ui.model.SelectedApp.Installed(pkg, "1"),
            state = BatchItemState.VERSION_MISMATCH)
        assertEquals(BatchItemState.NEEDS_APK, mismatched.copy(apkRequiredPatchKeys = ids).withVersionOverride().state)
        assertEquals(BatchItemState.READY, mismatched.withVersionOverride().state)
    }

    @Test
    fun `other engines retain name keyed selection and opaque option values`() {
        for (engine in listOf(PatchBundleType.REVANCED, PatchBundleType.AMPLE, PatchBundleType.RESEAM)) {
            val rows = listOf(mapOf("name" to "Keep", "selectionId" to "not-a-patch"), mapOf("name" to "Other"))
            val scope = PatchBundleInfo.Global("Source", null, 7, engine, true, BundleMetadata(engine, rows).patches)
                .forPackage("test.app", "1")
            val refs = listOf(BatchBundleRef(7, "Source", null, setOf("Keep", "Other")))
            val choice = mapOf(7 to setOf("Keep", "Removed"))
            val options = mapOf(7 to mapOf("Keep" to mapOf("opaque" to null), "Other" to mapOf("unused" to 5)))
            val actual = resolveBatchApkConfiguration("test.app", mapOf(7 to scope), refs, choice, options, null)
            assertFalse(actual.needsApk)
            assertEquals(options, actual.requestOptions)
            assertEquals(mapOf(7 to mapOf("Keep" to mapOf("opaque" to null))), actual.options)
            assertEquals(setOf("Keep"), actual.selection[7])
        }
    }

    @Test
    fun `preferred record matches the newest update target`() {
        val olderInstalled = record(
            currentPackageName = "com.example.app",
            installType = InstallType.SHIZUKU,
            createdAt = 100L
        )
        val newerSaved = record(
            currentPackageName = "com.example.app__saved",
            installType = InstallType.SAVED,
            createdAt = 200L
        )

        assertEquals(
            newerSaved,
            preferredBatchRecord(listOf(olderInstalled, newerSaved), "com.example.app")
        )
    }

    @Test
    fun `preferred record ignores unrelated packages`() {
        val unrelated = record("com.other.app", InstallType.SAVED, 300L)

        assertNull(preferredBatchRecord(listOf(unrelated), "com.example.app"))
    }

    @Test
    fun `dashboard batch selection preserves the exact selected saved entry`() {
        val older = record(
            currentPackageName = "com.example.app__bundle_old",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = "com.example.app"
        )
        val newer = record(
            currentPackageName = "com.example.app__bundle_new",
            installType = InstallType.SAVED,
            createdAt = 200L,
            originalPackageName = "com.example.app"
        )
        val other = record(
            currentPackageName = "com.other.app",
            installType = InstallType.SAVED,
            createdAt = 300L
        )

        assertEquals(
            listOf(older.currentPackageName, other.currentPackageName),
            selectedBatchTargetIdentifiers(
                records = listOf(newer, older, other),
                selectedEntryKeys = setOf(older.currentPackageName, other.currentPackageName)
            )
        )
    }

    @Test
    fun `automatic patching selects the exact saved entry`() {
        val older = record(
            currentPackageName = "com.example.app__bundle_old",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = "com.example.app"
        )
        val newer = record(
            currentPackageName = "com.example.app__bundle_new",
            installType = InstallType.SAVED,
            createdAt = 200L,
            originalPackageName = "com.example.app"
        )

        assertEquals(
            listOf(older),
            resolveAutoPatchRecords(
                records = listOf(older, newer),
                enabledTargets = setOf(older.currentPackageName)
            )
        )
    }

    @Test
    fun `legacy automatic patch target resolves to the newest matching record`() {
        val older = record(
            currentPackageName = "com.example.app__bundle_old",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = "com.example.app"
        )
        val newer = record(
            currentPackageName = "com.example.app__bundle_new",
            installType = InstallType.SAVED,
            createdAt = 200L,
            originalPackageName = "com.example.app"
        )

        assertEquals(
            listOf(newer),
            resolveAutoPatchRecords(
                records = listOf(older, newer),
                enabledTargets = setOf("com.example.app")
            )
        )
    }

    @Test
    fun `multiple selected variants normalize to one newest target per app`() {
        val older = record(
            currentPackageName = "com.example.app__bundle_old",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = "com.example.app"
        )
        val newer = record(
            currentPackageName = "com.example.app__bundle_new",
            installType = InstallType.SAVED,
            createdAt = 200L,
            originalPackageName = "com.example.app"
        )

        val result = resolveAutoPatchRecords(
            records = listOf(older, newer),
            enabledTargets = setOf(older.currentPackageName, newer.currentPackageName)
        )

        assertEquals(listOf(newer), result)
        assertTrue(result.map { it.originalPackageName }.distinct().size == result.size)
    }

    @Test
    fun `exact legacy saved entry resolves its real package name`() {
        val legacy = record(
            currentPackageName = "com.example.app__bundle_variant",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = ""
        )

        assertEquals(
            "com.example.app",
            resolveBatchPackageName(legacy, legacy.currentPackageName)
        )
    }

    @Test
    fun `saved batch target only accepts an automatically discovered source for the exact build`() {
        val saved = record(
            currentPackageName = "com.example.app__bundle_saved",
            installType = InstallType.SAVED,
            createdAt = 100L,
            originalPackageName = "com.example.app"
        )

        assertTrue(
            automaticBatchSourceMatchesTarget(
                selectedRecord = saved,
                targetVersion = "1.0",
                targetVersionCode = 100L,
                sourceVersion = "1.0",
                sourceVersionCode = 100L
            )
        )
        assertFalse(
            automaticBatchSourceMatchesTarget(
                selectedRecord = saved,
                targetVersion = "1.0",
                targetVersionCode = 100L,
                sourceVersion = "1.0",
                sourceVersionCode = 101L
            )
        )
        assertFalse(
            automaticBatchSourceMatchesTarget(
                selectedRecord = saved,
                targetVersion = "1.0",
                targetVersionCode = null,
                sourceVersion = "1.0",
                sourceVersionCode = 100L
            )
        )
    }

    private fun defaultProfileMatches(version: String?, code: Long?, sourceCode: Long? = 17L) =
        automaticBatchSourceMatchesTarget(
            selectedRecord = record("com.example.app", InstallType.DEFAULT, 100L),
            targetVersion = version,
            targetVersionCode = code,
            sourceVersion = "1.0",
            sourceVersionCode = sourceCode
        )

    @Test fun defaultProfileRejectsChangedVersion() = assertFalse(defaultProfileMatches("2.0", 17L))
    @Test fun defaultProfileRejectsChangedCode() = assertFalse(defaultProfileMatches("1.0", 18L))
    @Test fun defaultProfileRejectsMissingSourceCode() = assertFalse(defaultProfileMatches("1.0", 17L, null))
    @Test fun defaultProfileAllowsUnknownTargetCode() = assertTrue(defaultProfileMatches("1.0", null))
    @Test fun defaultProfileAllowsUnspecifiedTarget() = assertTrue(defaultProfileMatches(null, null))

    @Test
    fun `stale installed record uses the currently installed version`() {
        val staleRecord = record(
            currentPackageName = "com.example.app",
            installType = InstallType.DEFAULT,
            createdAt = 100L
        )

        assertEquals(
            "2.0",
            resolveBatchTargetVersion(
                selectedRecord = staleRecord,
                currentInstalledRecord = null,
                installedVersion = "2.0"
            )
        )
        assertEquals(
            "1.0",
            resolveBatchTargetVersion(
                selectedRecord = staleRecord,
                currentInstalledRecord = staleRecord,
                installedVersion = "2.0"
            )
        )
    }

    @Test
    fun `batch save key reuses matching entry only when overwrite is allowed`() {
        val matching = "com.example.app__bundle_existing"
        assertEquals(
            matching,
            selectBatchSavedEntryKey(
                packageName = "com.example.app",
                variantIdentity = "variant",
                overwriteDisabled = false,
                matchingEntryKey = matching,
                uniqueSuffix = "12345678"
            )
        )

        val protectedKey = selectBatchSavedEntryKey(
            packageName = "com.example.app",
            variantIdentity = "variant",
            overwriteDisabled = true,
            matchingEntryKey = matching,
            uniqueSuffix = "12345678"
        )
        assertTrue(protectedKey.endsWith("__12345678"))
        assertTrue(protectedKey != matching)
    }

    @Test
    fun `manual batch preserves version mismatch until user approves it`() {
        assertEquals(
            BatchItemState.VERSION_MISMATCH,
            resolveManualBatchItemState(
                resolvedState = BatchItemState.VERSION_MISMATCH,
                hasInput = true,
                hasBundles = true,
                hasSelection = true
            )
        )
        assertEquals(
            BatchItemState.READY,
            resolveManualBatchItemState(
                resolvedState = BatchItemState.READY,
                hasInput = true,
                hasBundles = true,
                hasSelection = true
            )
        )
    }

    @Test
    fun missingMarkerSourceBlocksDefaults() = withRetryBundles(9 to "b") { sources ->
        val (saved, applied) = requireNotNull(PatchProfilePayload(emptyList()).repairSavedBundle(
            mapOf(7 to setOf("Extra")), 7, sources.single(), sources, emptyMap(), null, allowIncompatible = true
        ))
        val (live, rows) = saved.resolveBatchSourceRows(applied, emptyList(), emptyMap())
        val chosen = requireNotNull(saved.installedBatchConfiguration(
            live, rows, emptyMap(), "pkg", emptyMap(), emptyMap()
        ))
        assertEquals(mapOf(9 to setOf("Extra")), chosen.missingSources)
        assertTrue(chosen.selection.isEmpty())
    }

    @Test
    fun reopenedDisplacedLegacyRepairPlan() = withRetryBundles(9 to "old") { old ->
        val stored = mapOf(7 to setOf("Extra"), 9 to setOf("Regular"))
        val saved = requireNotNull(null.repairSavedBundle(stored, 7, old.single(), old, emptyMap(), null, allowIncompatible = true)).first
        val reopened = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(saved))
        withRetryBundles(9 to "unrelated", 19 to "target") { sources ->
            val (payload, selection) = reopened.resolveSavedSelection(emptyMap(), sources, emptyMap())
            val action = payload.bundles.displacedRepairs().single()
            val type = PatchBundleType.MORPHE
            val metadata = BundleMetadata(type, listOf("Regular", "Extra").map { name ->
                mapOf("name" to name, "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")))
            })
            val info = PatchBundleInfo.Global("Target", null, 19, type, true, metadata.patches)
            val (fixed, applied) = requireNotNull(payload.repairSavedBundle(
                selection, 9, sources.last(), sources, mapOf(19 to info), action, "pkg"
            ))
            val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(fixed))
            val (live, rows) = loaded.resolveBatchSourceRows(applied, sources, emptyMap())
            val scoped = mapOf(19 to info.forPackage("pkg", "1"))
            val keys = setOf("Regular", "Extra")
            val chosen = requireNotNull(loaded.installedBatchConfiguration(
                live, rows, sources.associateBy { it.uid }, "pkg", scoped, mapOf(19 to keys)
            ))
            val colors = mapOf("Regular" to mapOf("color" to "blue"), "Extra" to mapOf("color" to "green"))
            val room = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(19, emptyList(), colors.mapValues {
                mapOf("color" to SerializedValue.fromValue(it.value.getValue("color")))
            }))).toConfiguration(scoped, emptyMap())
            val plan = resolveBatchApkConfiguration(
                "pkg", scoped, listOf(BatchBundleRef(19, "Target", null, keys, type)),
                chosen.selectionForInput(scoped) { error("Unexpected defaults") }, chosen.options ?: room.options,
                chosen.pendingOptions ?: room.pendingOptions, chosen.preserveOnAttach, chosen.missingSources,
            )
            assertEquals(mapOf(19 to keys), plan.selection)
            assertEquals(mapOf(19 to colors), plan.options)
            assertEquals(BatchItemState.READY, plan.stateForInput(true, false))
        }
    }

    @Test
    fun legacyRepairPlan() = checkMarkerPlan(legacy = true)

    @Test
    fun reopenedLegacyRepairPlan() = checkMarkerPlan(legacy = true, reopen = true)

    @Test
    fun reopenedGenuinePayloadKeepsItsOwnSelectionAndOptions() = checkMarkerPlan(genuine = true, reopen = true)

    @Test
    fun markerRepairPlan() = checkMarkerPlan()

    @Test
    fun reopenedMarkerRepairPlan() = checkMarkerPlan(reopen = true)

    @Test
    fun aliasRepairPlan() = checkMarkerPlan(regularId = "regular-id")

    @Test
    fun markerRepairOptions() = checkMarkerPlan(onlyExtra = true)

    @Test
    fun genuinePayloadKeepsItsOwnSelectionAndOptions() = checkMarkerPlan(genuine = true)

    @Test
    fun mixedMarkerRepairPlan() = checkMarkerPlan(removedPatches = true)

    @Test
    fun reopenedMixedMarkerRepairPlan() = checkMarkerPlan(removedPatches = true, reopen = true)

    private fun checkMarkerPlan(
        reopen: Boolean = false, regularId: String = "Regular", onlyExtra: Boolean = false, genuine: Boolean = false,
        removedPatches: Boolean = false, legacy: Boolean = false,
    ) = withRetryBundles(9 to "b") { sources ->
        val stored = when {
            removedPatches -> mapOf(7 to setOf("GoneA", "Extra"), 9 to setOf("GoneB", "Regular"))
            onlyExtra -> mapOf(7 to setOf("Extra"))
            else -> mapOf(7 to setOf("Extra"), 9 to setOf("Regular"))
        }
        fun color(value: String) = mapOf("color" to SerializedValue.fromValue(value))
        val original = if (legacy) null else PatchProfilePayload(when {
            removedPatches -> listOf(
                PatchProfilePayload.Bundle(7, listOf("GoneA"), emptyMap()),
                PatchProfilePayload.Bundle(9, listOf("GoneB"), emptyMap()),
            )
            genuine -> listOf(PatchProfilePayload.Bundle(9, listOf("Recorded"), mapOf("Recorded" to color("saved"))))
            else -> emptyList()
        })
        val (saved, applied) = requireNotNull(original.repairSavedBundle(stored, 7, sources.single(), sources, emptyMap(), null, allowIncompatible = true))
        assertEquals(listOf("Extra"), saved.bundles.single { it.repatchOnly }.patches)
        val loaded = if (reopen) Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(saved)) else saved
        val (live, rows) = loaded.resolveBatchSourceRows(applied, sources, emptyMap())
        assertEquals(mapOf(9 to stored.values.flatten().toSet()), rows)
        val type = PatchBundleType.MORPHE
        val metadata = BundleMetadata(type, listOf("Regular", "Extra", "Recorded").map { name ->
            mapOf("name" to name, "selectionId" to if (name == "Regular") regularId else name,
                "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")))
        })
        val scope = PatchBundleInfo.Global("Bundle", null, 9, type, true, metadata.patches).forPackage("pkg", "1")
        val scoped = mapOf(9 to scope)
        val available = scope.patchSequence(false).mapTo(mutableSetOf()) { it.name }
        val chosen = requireNotNull(loaded.installedBatchConfiguration(
            live, rows, sources.associateBy { it.uid }, "pkg", scoped, mapOf(9 to available)
        ))
        val room = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(9, emptyList(), mapOf(
            "Regular" to color("blue"), "Extra" to color("green"), "Recorded" to color("room")
        )))).toConfiguration(scoped, emptyMap())
        val plan = resolveBatchApkConfiguration(
            "pkg", scoped, listOf(BatchBundleRef(9, "Bundle", null, available, type)),
            chosen.selectionForInput(scoped) { error("Unexpected defaults") }, chosen.options ?: room.options,
            chosen.pendingOptions ?: room.pendingOptions, chosen.preserveOnAttach, chosen.missingSources,
        )
        val key = if (genuine) "Recorded" else regularId
        val expected = when {
            genuine -> mapOf("Recorded" to mapOf("color" to "saved"))
            onlyExtra -> mapOf("Extra" to mapOf("color" to "green"))
            else -> mapOf(key to mapOf("color" to "blue"), "Extra" to mapOf("color" to "green"))
        }
        assertEquals(mapOf(9 to if (onlyExtra) setOf("Extra") else setOf(key, "Extra")), plan.selection)
        assertEquals(mapOf(9 to expected), plan.options)
        assertEquals(BatchItemState.READY, plan.stateForInput(true, false))
    }

    @Test
    fun sameVersionRepair() = checkRepairEligibility(reopen = false)

    @Test
    fun reopenedSameVersionRepair() = checkRepairEligibility(reopen = true)

    private fun checkRepairEligibility(reopen: Boolean) = withRetryBundles(7 to "a", 9 to "b") { sources ->
        val stored = mapOf(7 to setOf("Patch", "Extra"))
        val (saved, selection) = payload("1").resolveSavedSelection(stored, sources, emptyMap())
        val (repaired, applied) = requireNotNull(
            saved.repairSavedBundle(selection, 7, sources.last(), sources, emptyMap(), null, allowIncompatible = true)
        )
        val loaded = if (reopen) Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired)) else repaired
        val (live, rows) = loaded.resolveBatchSourceRows(applied, sources, emptyMap())
        assertEquals(mapOf(9 to setOf("Patch", "Extra")), rows)
        assertEquals(listOf("Extra"), live.bundles.single { it.repatchOnly }.patches)
        val tracked = live.bundles.single { !it.repatchOnly }
        assertEquals("1", tracked.version)
        assertTrue(isAutoPatchTargetOutdated(live, rows, mapOf(9 to "2")))
        val legacy = live.copy(bundles = live.bundles + tracked.copy(version = null))
        assertTrue(isAutoPatchTargetOutdated(legacy, rows, mapOf(9 to "1")))
        assertFalse(isAutoPatchTargetOutdated(live, rows, mapOf(9 to "1")))
    }

    @Test
    fun markerWithoutAppliedSelection() = withRetryBundles(9 to "b") { sources ->
        val (repaired, applied) = requireNotNull(
            PatchProfilePayload(emptyList()).repairSavedBundle(
                mapOf(7 to setOf("Extra")), 7, sources.single(), sources, emptyMap(), null, allowIncompatible = true
            )
        )
        assertTrue(repaired.bundles.single().repatchOnly)
        assertTrue(isAutoPatchTargetOutdated(repaired, applied, mapOf(9 to "1")))
        assertFalse(isAutoPatchTargetOutdated(repaired, emptyMap(), mapOf(9 to "1")))
    }

    @Test
    fun `automatic patching upgrades legacy records without bundle versions`() {
        assertTrue(
            isAutoPatchTargetOutdated(
                payload = null,
                storedSelection = mapOf(7 to setOf("Patch")),
                currentVersions = mapOf(7 to "2.0")
            )
        )
        assertTrue(
            isAutoPatchTargetOutdated(
                payload = payload(version = null),
                storedSelection = mapOf(7 to setOf("Patch")),
                currentVersions = mapOf(7 to "2.0")
            )
        )
    }

    @Test
    fun `automatic patching compares tracked bundle versions`() {
        assertFalse(
            isAutoPatchTargetOutdated(
                payload = payload(version = "2.0"),
                storedSelection = mapOf(7 to setOf("Patch")),
                currentVersions = mapOf(7 to "2.0")
            )
        )
        assertTrue(
            isAutoPatchTargetOutdated(
                payload = payload(version = "1.0"),
                storedSelection = mapOf(7 to setOf("Patch")),
                currentVersions = mapOf(7 to "2.0")
            )
        )
    }

    private fun payload(version: String?) = PatchProfilePayload(
        bundles = listOf(
            PatchProfilePayload.Bundle(
                bundleUid = 7,
                patches = listOf("Patch"),
                options = emptyMap(),
                version = version
            )
        )
    )

    private fun record(
        currentPackageName: String,
        installType: InstallType,
        createdAt: Long,
        originalPackageName: String = currentPackageName.substringBefore("__saved")
    ) = InstalledApp(
        currentPackageName = currentPackageName,
        originalPackageName = originalPackageName,
        version = "1.0",
        installType = installType,
        sortOrder = 0,
        createdAt = createdAt
    )
}
