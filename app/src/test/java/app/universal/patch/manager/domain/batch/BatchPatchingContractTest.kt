package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.options.Option.SerializedValue
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.PendingPatchOptionInputOwnership
import app.universal.patch.manager.domain.repository.collectStringValues
import app.universal.patch.manager.domain.repository.toPayload
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchPatchingContractTest {
    @Test
    fun `user batch selection requires at least two apps`() {
        assertFalse(isUserBatchSelectionAllowed(0))
        assertFalse(isUserBatchSelectionAllowed(1))
        assertTrue(isUserBatchSelectionAllowed(2))
        assertTrue(isUserBatchSelectionAllowed(8))
    }

    @Test
    fun `user batch keeps patched output temporary until the user acts`() {
        assertFalse(shouldPersistBatchOutputImmediately(scheduled = false))
        assertTrue(shouldPersistBatchOutputImmediately(scheduled = true))
    }

    @Test
    fun `only temporary uninstalled outputs require save before leaving`() {
        val output = File.createTempFile("batch-output", ".apk")
        try {
            val temporary = batchItem("temporary").copy(patchedFile = output)
            val saved = temporary.copy(savedForLater = true)
            val installed = temporary.copy(
                installOutcome = BatchInstallOutcome.INSTALLED,
                installedPackageName = "temporary"
            )

            assertTrue(temporary.needsSaveBeforeLeaving)
            assertFalse(saved.needsSaveBeforeLeaving)
            assertFalse(installed.needsSaveBeforeLeaving)
        } finally {
            output.delete()
        }
    }

    @Test
    fun `user batch requires two runnable apps after exclusions`() {
        val oneRunnable = BatchRunState(
            items = listOf(
                batchItem("ready", state = BatchItemState.READY),
                batchItem("excluded", state = BatchItemState.EXCLUDED)
            ),
            phase = BatchPhase.PREFLIGHT,
            policy = BatchInstallPolicy.SAVE_ONLY
        )
        val twoRunnable = oneRunnable.copy(
            items = listOf(
                batchItem("first", state = BatchItemState.READY),
                batchItem("second", state = BatchItemState.READY)
            )
        )
        val scheduled = oneRunnable.copy(scheduled = true)

        assertFalse(oneRunnable.canStartBatchPatch())
        assertTrue(twoRunnable.canStartBatchPatch())
        assertTrue(scheduled.canStartBatchPatch())
    }

    @Test
    fun `a missing download does not strand the other app in a two item plan`() {
        val ready = batchItem("ready", state = BatchItemState.READY)
        val missing = batchItem("missing", state = BatchItemState.NEEDS_APK)
        val plan = BatchRunState(listOf(ready, missing), BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY)
        assertFalse(plan.canStartBatchPatch())
        assertTrue(plan.copy(items = listOf(ready, missing.copy(batchDownloadHandled = true))).canStartBatchPatch())
        assertFalse(plan.copy(items = listOf(missing.copy(batchDownloadHandled = true))).canStartBatchPatch())
    }

    @Test
    fun `a retry can run the one remaining item without requeueing successful siblings`() {
        val ready = batchItem("retry", state = BatchItemState.READY)
        val finished = BatchRunState(
            items = listOf(batchItem("succeeded"), ready.copy(state = BatchItemState.CANCELLED)),
            phase = BatchPhase.FINISHED, policy = BatchInstallPolicy.SAVE_ONLY,
        )
        val retry = finished.copy(
            items = listOf(finished.items.first(), ready), phase = BatchPhase.PREFLIGHT, resultBeforeRetry = finished,
        )

        assertTrue(retry.canStartBatchPatch())
        assertEquals(listOf(ready), retry.runnable)
        assertFalse(retry.copy(items = listOf(ready)).canStartBatchPatch())
        assertFalse(retry.copy(items = listOf(batchItem("one"), batchItem("two"))).canStartBatchPatch())
        assertFalse(retry.copy(phase = BatchPhase.FINISHED).canStartBatchPatch())
    }

    @Test
    fun `save and leave in retry preflight keeps the successful output and the original cancelled result`() {
        val output = File.createTempFile("batch-retry", ".apk")
        try {
            val success = batchItem("done").copy(patchedFile = output)
            val cancelled = batchItem("pending", state = BatchItemState.CANCELLED)
            val finished = BatchRunState(listOf(success, cancelled), BatchPhase.FINISHED, BatchInstallPolicy.SAVE_ONLY)
            val retry = finished.copy(items = listOf(success, cancelled.copy(state = BatchItemState.READY)),
                phase = BatchPhase.PREFLIGHT, resultBeforeRetry = finished)

            val result = retry.resultForSaveAndLeave()
            assertEquals(finished, result)
            assertEquals(listOf(success), result.unsavedPatchedItems)
            val state = kotlinx.coroutines.flow.MutableStateFlow<BatchRunState?>(retry)
            state.claimBatchStart()
            assertEquals(BatchPhase.RUNNING, state.value?.resultForSaveAndLeave()?.phase)
            assertEquals(null, state.value?.resultBeforeRetry)
        } finally {
            output.delete()
        }
    }

    @Test
    fun `old saved entry is kept when target migration fails`() {
        assertTrue(canDeleteReplacedSavedEntry(true))
        assertFalse(canDeleteReplacedSavedEntry(false))
    }

    @Test
    fun `pending external installer blocks another external installer`() {
        assertTrue(canLaunchExternalBatchInstaller(false))
        assertFalse(canLaunchExternalBatchInstaller(true))
    }

    @Test
    fun `timed out external installer is waited on before the next installer`() {
        assertFalse(shouldWaitForExternalBatchInstaller(false, timedOut = false))
        assertFalse(shouldWaitForExternalBatchInstaller(true, timedOut = false))
        assertTrue(shouldWaitForExternalBatchInstaller(true, timedOut = true))
    }

    @Test
    fun `reordered batch follows requested execution order`() {
        val items = listOf(
            batchItem("one"),
            batchItem("two"),
            batchItem("three"),
            batchItem("unlisted")
        )

        assertEquals(
            listOf("three", "one", "two", "unlisted"),
            reorderBatchItems(items, listOf("three", "one", "two"))
                .map { it.packageName }
        )
    }

    @Test
    fun `planned batch owns unchecked files and snapshots their source without selecting it`() {
        val active = mutableSetOf<String>()
        val owner = PendingPatchOptionInputOwnership(onAcquire = { active.addAll(it) }, onRelease = { active.removeAll(it) })
        val path = "/managed/a.png"
        val selection = mapOf(2 to setOf("B"))
        val saved = batchItem("pkg", state = BatchItemState.READY).withPickerConfiguration(
            selection, mapOf(1 to mapOf("A" to mapOf("path" to path))))
        val plan = BatchRunState(listOf(saved), BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY)
        owner.reconcileBatchInputs(plan, ::collectStringValues)
        assertEquals(setOf(path), active)
        assertTrue(saved.options.isEmpty())
        val snapshot = requireNotNull(saved.preflightSelection.toPayload(emptyList(), emptyMap(), saved.options))
            .withBatchPreflightOptions(saved)
        assertEquals(selection, restoreBatchSelection(snapshot))
        assertEquals(setOf(path), collectStringValues(snapshot))
        val reset = saved.withPickerConfiguration(selection, emptyMap(), followsDefaults = true)
        owner.reconcileBatchInputs(plan.copy(items = listOf(reset)), ::collectStringValues)
        assertTrue(active.isEmpty())
        assertTrue(reset.pickerOptions.isEmpty())
    }

    @Test
    fun `detached retry owns picker files across edits and releases only its own references`() {
        val active = mutableSetOf<String>()
        val owner = PendingPatchOptionInputOwnership(onAcquire = { active.addAll(it) }, onRelease = { active.removeAll(it) })
        fun row(key: String, file: String) = batchItem(key, state = BatchItemState.READY).copy(
            options = mapOf(1 to mapOf("Patch" to mapOf("file" to file)))
        )
        val first = row("one", "old")
        val second = row("two", "shared")
        val plan = BatchRunState(listOf(first, second), BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY,
            queueOrigin = BatchQueueOrigin.RESTORED_MANUAL)
        owner.reconcileBatchInputs(plan, ::collectStringValues)
        assertEquals(setOf("old", "shared"), active)
        val edited = plan.copy(items = listOf(row("one", "new"), second))
        owner.reconcileBatchInputs(edited, ::collectStringValues)
        assertEquals(setOf("new", "shared"), active)
        owner.reconcileBatchInputs(edited.copy(items = listOf(second), resultBeforeRetry = plan), ::collectStringValues)
        assertEquals(setOf("old", "shared"), active)
        owner.reconcileBatchInputs(null, ::collectStringValues)
        assertTrue(active.isEmpty())
        owner.reconcileBatchInputs(plan.copy(queueOrigin = BatchQueueOrigin.LIVE_MANUAL), ::collectStringValues)
        assertTrue(active.isEmpty())
    }

    @Test
    fun `an attachment follows its item across reorder but cannot replace a changed or running row`() {
        val waiting = batchItem("pkg", state = BatchItemState.NEEDS_APK).copy(key = "pkg#2")
        val ready = waiting.copy(state = BatchItemState.READY,
            input = SelectedApp.Installed("pkg", "1.0"),
            bundles = listOf(BatchBundleRef(1, "Bundle", null, setOf("Patch"))))
        val done = ready.copy(key = "pkg", state = BatchItemState.SUCCEEDED)
        val reordered = BatchRunState(listOf(done, waiting), BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY)
        assertEquals(listOf(done, ready), reordered.withResolvedAttachment(waiting, ready)?.items)
        assertEquals(null, reordered.copy(phase = BatchPhase.RUNNING).withResolvedAttachment(waiting, ready))
        assertEquals(null, reordered.copy(items = listOf(done, waiting.copy(useMount = true))).withResolvedAttachment(waiting, ready))
        assertEquals(null, reordered.withResolvedAttachment(done, done.copy(state = BatchItemState.READY)))
        assertFalse(done.canEditPatches)
        assertFalse(waiting.canEditPatches)
        assertTrue(ready.canEditPatches)
    }

    @Test
    fun `a second start cannot claim an already dispatched batch`() {
        val ready = listOf("one", "two").map { batchItem(it, state = BatchItemState.READY) }
        val plan = BatchRunState(ready, BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY)
        val state = kotlinx.coroutines.flow.MutableStateFlow<BatchRunState?>(plan)
        assertEquals(plan, state.claimBatchStart())
        assertEquals(BatchPhase.RUNNING, state.value?.phase)
        assertEquals(null, state.claimBatchStart())
        assertEquals(plan.items, state.value?.items)
    }

    @Test
    fun `manual configuration keeps only available patches and options`() {
        val bundles = listOf(
            BatchBundleRef(
                uid = 7,
                name = "Test bundle",
                version = "1.0",
                patchNames = setOf("Keep", "Other")
            )
        )
        val selection = mapOf(
            7 to setOf("Keep", "Removed"),
            9 to setOf("Missing bundle patch")
        )
        val options = mapOf(
            7 to mapOf(
                "Keep" to mapOf("key" to "value"),
                "Removed" to mapOf("old" to true)
            ),
            9 to mapOf(
                "Missing bundle patch" to mapOf("ignored" to 1)
            )
        )

        val sanitizedSelection = selection.availableBatchSelection(bundles.associate { it.uid to it.patchNames })
        val sanitizedOptions = options.forBatchSelection(sanitizedSelection)

        assertEquals(mapOf(7 to setOf("Keep")), sanitizedSelection)
        assertEquals(
            mapOf(7 to mapOf("Keep" to mapOf("key" to "value"))),
            sanitizedOptions
        )
    }

    @Test
    fun `a restored result retains the origin and selection of duplicate manual rows`() {
        val output = File.createTempFile("manual-batch", ".apk")
        try {
            fun payload(uid: Int, patch: String) = PatchProfilePayload(listOf(
                PatchProfilePayload.Bundle(bundleUid = uid, patches = listOf(patch), options = emptyMap())
            ))
            val first = resultItem("example.app", output.absolutePath).copy(
                selectionPayload = payload(1, "First")
            )
            val second = first.copy(
                key = "example.app#2", state = BatchItemState.FAILED.name,
                selectionPayload = payload(2, "Second"), patchedFilePath = null
            )
            val snapshot = BatchResultSnapshot(
                1L, BatchInstallPolicy.SAVE_ONLY.name, false, listOf(first, second), manualQueue = true
            )
            val restored = restoreBatchRunState(
                Json.decodeFromString<BatchResultSnapshot>(Json.encodeToString(snapshot)),
                fromManualRoute = false
            ) { error("Both rows should be available") }

            assertEquals(BatchQueueOrigin.RESTORED_MANUAL, restored.queueOrigin)
            assertTrue(restored.items.first().needsSaveBeforeLeaving)
            val failed = restored.items.last()
            assertFalse(failed.preserveOnAttach)
            val retry = requireNotNull(failed.forRestoredManualRetry())
            assertEquals("example.app#2", retry.key)
            assertEquals(BatchItemState.NEEDS_APK, retry.state)
            assertEquals(mapOf(2 to setOf("Second")), retry.selection)
        } finally {
            output.delete()
        }
    }

    @Test
    fun `failed manual planning keeps the requested settings through a serialized retry`() {
        val entry = ManualBatchPatchEntry(
            input = SelectedApp.Search("example.app", "1.0", 1L),
            key = "example.app#2",
            sourceEntryKey = "saved-variant",
            selection = mapOf(4 to setOf("Legacy")),
            options = mapOf(4 to mapOf("Legacy" to mapOf("icon" to "/managed/icon.png"))),
            useMount = true,
            signatureWorkflow = PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true),
            downloadScope = DownloadPatchScope(editedBuilds = mapOf(4 to setOf("tv")), allowUniversal = false)
        )
        val failed = entry.failedPlanItem("Unable to prepare batch patch")
        assertEquals(BatchItemState.FAILED, failed.state)
        assertEquals(entry, failed.toManualRetryEntry())

        val payload = requireNotNull(failed.selection.toPayload(emptyList(), emptyMap(), failed.options))
            .copy(signatureWorkflow = failed.signatureWorkflow)
            .withBatchPreflightOptions(failed)
        val row = resultItem(failed.packageName, null).copy(
            key = failed.key, state = failed.state.name, selectionPayload = payload,
            preserveOnAttach = failed.preserveOnAttach, useMount = failed.useMount,
            sourceEntryKey = failed.sourceEntryKey, downloadScope = failed.downloadScope
        )
        val snapshot = BatchResultSnapshot(
            1L, BatchInstallPolicy.SAVE_ONLY.name, false, listOf(row), manualQueue = true
        )
        val restored = restoreBatchRunState(
            Json.decodeFromString<BatchResultSnapshot>(Json.encodeToString(snapshot)),
            fromManualRoute = false
        ) { error("A failed plan has no output to restore") }
        assertEquals(BatchQueueOrigin.RESTORED_MANUAL, restored.queueOrigin)
        val retry = requireNotNull(restored.items.single().forRestoredManualRetry())
        assertEquals(BatchItemState.NEEDS_APK, retry.state)
        assertEquals(
            entry.copy(options = emptyMap(), pendingMorpheOptions = payload),
            retry.copy(input = entry.input).toManualRetryEntry()
        )
    }

    @Test fun restoredManualRetryNeverAcquiresOwnershipOfTheLiveQueue() {
        val row = resultItem("example.app", "old.apk")
        val old = BatchResultSnapshot(1L, BatchInstallPolicy.SAVE_ONLY.name, false, listOf(row))
        assertEquals(BatchQueueOrigin.PLANNED, old.restoredQueueOrigin(false))
        assertEquals(BatchQueueOrigin.RESTORED_MANUAL, old.restoredQueueOrigin(true))
        assertEquals(BatchQueueOrigin.RESTORED_MANUAL, old.copy(items = listOf(row.copy(key = "example.app#2"))).restoredQueueOrigin(false))
        assertEquals(BatchQueueOrigin.PLANNED, old.copy(manualQueue = false).restoredQueueOrigin(true))
        val recorded = Json.decodeFromString<BatchResultSnapshot>(Json.encodeToString(old.copy(manualQueue = true)))
        assertEquals(BatchQueueOrigin.RESTORED_MANUAL, recorded.restoredQueueOrigin(false))
        assertEquals(BatchQueueOrigin.PLANNED, recorded.copy(scheduled = true).restoredQueueOrigin(true))

        val detached = batchItem("example.app").copy(key = "example.app#2", selection = mapOf(4 to setOf("chosen")))
        assertEquals(null, detached.toManualRetryEntry())
        val attached = detached.copy(input = SelectedApp.Search("example.app", "1.0"), preserveOnAttach = true)
        val retry = requireNotNull(attached.toManualRetryEntry())
        assertEquals(attached.key, retry.key)
        assertEquals(attached.input, retry.input)
        assertEquals(attached.selection, retry.selection)
        assertTrue(retry.preserveOnAttach)
    }

    @Test
    fun `a restored manual retry keeps its exact queue request and waits for an APK`() {
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(
            bundleUid = 4, patches = listOf("Legacy"),
            options = mapOf("Legacy" to mapOf("color" to SerializedValue.fromValue("blue"))),
        )))
        val old = batchItem("example.app", state = BatchItemState.CANCELLED).copy(
            key = "example.app#2", sourceEntryKey = "saved-variant", useMount = true,
            selection = restoreBatchSelection(payload), selectionPayload = payload,
        )
        val retry = requireNotNull(old.forRestoredManualRetry())
        assertEquals(BatchItemState.NEEDS_APK, retry.state)
        assertEquals(null, retry.input)
        assertEquals(old.key, retry.key)
        assertEquals(old.sourceEntryKey, retry.sourceEntryKey)
        assertEquals(old.selection, retry.selection)
        assertEquals(payload, retry.pendingMorpheOptions)
        assertTrue(retry.preserveOnAttach && retry.useMount)
        assertEquals(null, old.copy(selectionPayload = null).forRestoredManualRetry())
    }

    @Test
    fun `restored result rebuilds its patch selection from metadata`() {
        val payload = PatchProfilePayload(
            bundles = listOf(
                PatchProfilePayload.Bundle(
                    bundleUid = 3,
                    patches = listOf("Patch A", "Patch B"),
                    options = emptyMap()
                ),
                PatchProfilePayload.Bundle(
                    bundleUid = 4,
                    patches = emptyList(),
                    options = emptyMap()
                )
            )
        )

        assertEquals(
            mapOf(3 to setOf("Patch A", "Patch B")),
            restoreBatchSelection(payload)
        )
        assertTrue(restoreBatchSelection(null).isEmpty())
    }

    @Test
    fun `legacy blank original package resolves from the saved entry key`() {
        val legacy = InstalledApp(
            currentPackageName = "com.example.app__bundle_variant",
            originalPackageName = "",
            version = "1.0",
            installType = InstallType.SAVED,
            sortOrder = 0,
            createdAt = 1L
        )

        assertEquals("com.example.app", batchOriginalPackageName(legacy))
    }

    @Test
    fun `shortcut remains only while another saved copy exists`() {
        val sibling = InstalledApp(
            currentPackageName = "com.example.app__bundle_two",
            originalPackageName = "com.example.app",
            version = "1.0",
            installType = InstallType.SAVED,
            sortOrder = 0,
            createdAt = 2L
        )

        assertTrue(
            hasBatchShortcutTarget(
                records = listOf(sibling),
                originalPackageName = "com.example.app",
                hasSavedCopy = { true }
            )
        )
        assertFalse(
            hasBatchShortcutTarget(
                records = listOf(sibling),
                originalPackageName = "com.example.app",
                hasSavedCopy = { false }
            )
        )
    }

    @Test
    fun `batch request identity distinguishes different result sources`() {
        val userResult = batchPlanRequestKey(
            packageNames = listOf("one", "two", "one"),
            showExistingResult = true,
            requestId = "user-session"
        )
        val automaticResult = batchPlanRequestKey(
            packageNames = listOf("one", "two"),
            showExistingResult = true,
            scheduled = true,
            requestId = "automatic-session"
        )
        val nextUserResult = batchPlanRequestKey(
            packageNames = listOf("one", "two"),
            showExistingResult = true,
            requestId = "next-user-session"
        )

        assertEquals(listOf("one", "two"), userResult.packageNames)
        assertFalse(userResult == automaticResult)
        assertFalse(userResult == nextUserResult)
        assertTrue(
            userResult.matchesBatchPlanRequest(
                userResult.copy(requestId = null)
            )
        )
        assertFalse(userResult.matchesBatchPlanRequest(nextUserResult))
        assertFalse(
            canOpenBatchPlan(
                current = BatchRunState(emptyList(), BatchPhase.RUNNING, BatchInstallPolicy.SAVE_ONLY),
                currentRequestKey = userResult,
                requestedKey = automaticResult
            )
        )
        assertTrue(
            canOpenBatchPlan(
                current = BatchRunState(emptyList(), BatchPhase.FINISHED, BatchInstallPolicy.SAVE_ONLY),
                currentRequestKey = userResult,
                requestedKey = automaticResult
            )
        )
        assertEquals(BatchResultStore.USER, batchResultStore(false))
        assertEquals(BatchResultStore.AUTOMATIC, batchResultStore(true))
    }

    @Test
    fun `planned restore uses exact request targets while result notifications and manual routes use input packages`() {
        val pkg = "example.app"
        val variant = "example.app__saved_a"
        val sibling = "example.app__saved_b"
        val row = resultItem(pkg, "missing.apk").copy(key = variant, sourceEntryKey = sibling,
            state = BatchItemState.FAILED.name)
        val snapshot = BatchResultSnapshot(1L, BatchInstallPolicy.SAVE_ONLY.name, false, listOf(row),
            requestId = "plan", manualQueue = false)
        val route = batchPlanRequestKey(listOf(variant), requestId = "plan")
        fun restored(s: BatchResultSnapshot, r: BatchPlanRequestKey): BatchRunState? =
            restoreBatchRunState(s.forRequest(r), r.manualQueue) { "missing" }.takeIf { it.matchesRequest(r) }

        val live = requireNotNull(restored(snapshot, route)).copy(phase = BatchPhase.PREFLIGHT)
        assertTrue(canOpenBatchPlan(live, null, route))
        assertFalse(canOpenBatchPlan(live, null, route.copy(requestId = "different")))
        assertEquals(null, restored(snapshot, route.copy(packageNames = listOf(pkg))))
        assertEquals(null, restored(snapshot, route.copy(packageNames = listOf(sibling))))
        assertEquals(null, restored(snapshot, route.copy(requestId = "different")))
        assertEquals(null, restored(snapshot, route.copy(scheduled = true)))
        val notification = route.copy(packageNames = listOf(pkg), showExistingResult = true, requestId = "new-screen")
        assertTrue(restored(snapshot, notification) != null)
        assertTrue(restored(snapshot.copy(scheduled = true), notification.copy(scheduled = true)) != null)

        val manual = snapshot.copy(manualQueue = true, items = listOf(row.copy(key = pkg), row.copy(key = pkg + "#2")))
        val manualRoute = route.copy(packageNames = listOf(pkg), manualQueue = true)
        assertTrue(restored(manual, manualRoute) != null)
        assertTrue(restored(manual, notification) != null)
        assertEquals(null, restored(manual, manualRoute.copy(manualQueue = false)))
        assertEquals(null, restored(manual, manualRoute.copy(requestId = "different")))
        assertEquals(null, restored(snapshot, manualRoute))

        for (legacyKey in listOf(null, pkg)) {
            val old = snapshot.copy(manualQueue = null, items = listOf(row.copy(key = legacyKey, sourceEntryKey = variant)))
            assertEquals(variant, restored(old, route)?.items?.single()?.key)
            assertEquals(pkg, restored(old, route.copy(packageNames = listOf(pkg)))?.items?.single()?.key)
            assertEquals(null, restored(old, route.copy(packageNames = listOf(sibling))))
            assertEquals(null, restored(old, route.copy(requestId = "different")))
        }
    }

    @Test
    fun `finished batch restoration only accepts the same screen session`() {
        assertTrue(matchesBatchResultSession("session-one", "session-one"))
        assertFalse(matchesBatchResultSession("session-one", "session-two"))
        assertFalse(matchesBatchResultSession(null, "session-one"))
        assertTrue(matchesBatchResultSession("session-one", null))
    }

    @Test
    fun `interrupted install fails only the app being attempted`() {
        val active = batchItem("active", installing = true)
        val untouched = batchItem("untouched", installing = true)
        val installed = batchItem("installed").copy(
            installOutcome = BatchInstallOutcome.INSTALLED
        )
        val result = finishInterruptedInstallState(
            BatchRunState(
                items = listOf(active, untouched, installed),
                phase = BatchPhase.INSTALLING,
                policy = BatchInstallPolicy.SAVE_ONLY,
                activeIndex = 0
            ),
            message = "Installation stopped"
        )

        assertEquals(BatchPhase.FINISHED, result.phase)
        assertEquals(BatchInstallOutcome.FAILED, result.items[0].installOutcome)
        assertEquals("Installation stopped", result.items[0].installMessage)
        assertFalse(result.items[0].installing)
        assertEquals(null, result.items[1].installOutcome)
        assertFalse(result.items[1].installing)
        assertEquals(BatchInstallOutcome.INSTALLED, result.items[2].installOutcome)
    }

    @Test
    fun `completed app is installable while another app is patching`() {
        val output = File.createTempFile("batch-install", ".apk")
        try {
            val finished = batchItem("finished").copy(patchedFile = output)
            val running = batchItem("running", state = BatchItemState.RUNNING)
            val state = BatchRunState(
                items = listOf(finished, running),
                phase = BatchPhase.RUNNING,
                policy = BatchInstallPolicy.SAVE_ONLY,
                activeIndex = 1
            )

            assertTrue(state.canInstallBatchItem(finished))
            assertFalse(state.canInstallBatchItem(running))
            assertFalse(state.canInstallBatchItem(finished.copy(saving = true)))
            assertFalse(state.canInstallBatchItem(finished.copy(
                installOutcome = BatchInstallOutcome.INSTALLED
            )))
            assertFalse(state.copy(phase = BatchPhase.CANCELLING).canInstallBatchItem(finished))
            assertFalse(state.copy(phase = BatchPhase.INSTALLING).canInstallBatchItem(finished))
            assertTrue(state.copy(phase = BatchPhase.FINISHED).canInstallBatchItem(finished))
        } finally {
            output.delete()
        }
    }

    @Test
    fun `another active install blocks per-app installation`() {
        val output = File.createTempFile("batch-install", ".apk")
        try {
            val ready = batchItem("ready").copy(patchedFile = output)
            val installing = batchItem("installing", installing = true)
            val state = BatchRunState(
                items = listOf(ready, installing),
                phase = BatchPhase.RUNNING,
                policy = BatchInstallPolicy.SAVE_ONLY,
                activeInstallKey = installing.packageName
            )

            assertFalse(state.canInstallBatchItem(ready))
        } finally {
            output.delete()
        }
    }

    @Test
    fun `interrupting per-app installation preserves the patch queue`() {
        val installing = batchItem("installing", installing = true)
        val running = batchItem("running", state = BatchItemState.RUNNING)
        val queued = batchItem("queued", state = BatchItemState.READY)
        val state = BatchRunState(
            items = listOf(installing, running, queued),
            phase = BatchPhase.RUNNING,
            policy = BatchInstallPolicy.INSTALL_AFTER,
            activeIndex = 1,
            activeInstallKey = installing.packageName,
            progress = 0.4f,
            detail = running.appName
        )
        val result = interruptBatchItemInstall(state, installing.packageName, "Cancelled")

        assertEquals(BatchPhase.RUNNING, result.phase)
        assertEquals(1, result.activeIndex)
        assertEquals(0.4f, result.progress)
        assertEquals(running.appName, result.detail)
        assertEquals(BatchInstallOutcome.FAILED, result.items[0].installOutcome)
        assertFalse(result.items[0].installing)
        assertEquals(null, result.activeInstallKey)
        assertEquals(running, result.items[1])
        assertEquals(queued, result.items[2])
    }

    @Test
    fun `install cancellation after success does not overwrite the result`() {
        val installed = batchItem("installed").copy(
            installOutcome = BatchInstallOutcome.INSTALLED
        )
        val state = BatchRunState(
            items = listOf(installed),
            phase = BatchPhase.RUNNING,
            policy = BatchInstallPolicy.SAVE_ONLY
        )

        assertEquals(installed, interruptBatchItemInstall(state, "installed", "Cancelled").items[0])
    }

    @Test
    fun `saved entry replacement respects overwrite preference`() {
        val existingKey = "com.example.app__bundle_existing"

        assertEquals(
            existingKey,
            selectBatchSavedEntryKey(
                packageName = "com.example.app",
                variantIdentity = "variant",
                overwriteDisabled = false,
                matchingEntryKey = existingKey,
                uniqueSuffix = "12345678"
            )
        )
        val protectedKey = selectBatchSavedEntryKey(
            packageName = "com.example.app",
            variantIdentity = "variant",
            overwriteDisabled = true,
            matchingEntryKey = existingKey,
            uniqueSuffix = "12345678"
        )
        assertTrue(protectedKey.endsWith("__12345678"))
        assertFalse(protectedKey == existingKey)
    }

    @Test
    fun `restored terminal item without events does not expose progress details`() {
        assertFalse(batchItem("restored").hasProgressDetails)
        assertTrue(
            batchItem("running", state = BatchItemState.RUNNING).hasProgressDetails
        )
    }

    @Test
    fun `persisted logs keep the newest text within the total budget`() {
        assertEquals(
            listOf("c", "dddd"),
            takeLastWithinCharacterBudget(
                lines = listOf("aaaa", "bb", "c", "dddd"),
                maxCharacters = 6
            )
        )
        assertEquals(
            listOf("cdef"),
            takeLastWithinCharacterBudget(
                lines = listOf("abcdef"),
                maxCharacters = 4
            )
        )
    }

    @Test
    fun `batch output pruning retains paths from valid saved results only`() {
        val userOutput = File("user-batch.apk").absolutePath
        val automaticOutput = File("automatic-batch.apk").absolutePath
        val userSnapshot = BatchResultSnapshot(
            completedAt = 1L,
            policy = BatchInstallPolicy.SAVE_ONLY.name,
            scheduled = false,
            items = listOf(resultItem("user", userOutput))
        )
        val automaticSnapshot = BatchResultSnapshot(
            completedAt = 2L,
            policy = BatchInstallPolicy.SAVE_ONLY.name,
            scheduled = true,
            items = listOf(resultItem("automatic", automaticOutput))
        )

        assertEquals(
            setOf(userOutput, automaticOutput),
            retainedBatchOutputPaths(
                Json.Default,
                listOf(
                    "not-json",
                    Json.Default.encodeToString(userSnapshot),
                    Json.Default.encodeToString(automaticSnapshot)
                )
            )
        )
    }

    private fun resultItem(packageName: String, path: String?) = BatchResultItemSnapshot(
        packageName = packageName,
        appName = packageName,
        version = "1.0",
        versionCode = 1L,
        state = BatchItemState.SUCCEEDED.name,
        message = null,
        patchedFilePath = path,
        installOutcome = null,
        installMessage = null,
        installedPackageName = null
    )

    private fun batchItem(
        packageName: String,
        installing: Boolean = false,
        state: BatchItemState = BatchItemState.SUCCEEDED
    ) = BatchPatchItem(
        packageName = packageName,
        appName = packageName,
        version = "1.0",
        versionCode = 1L,
        input = null,
        selection = emptyMap(),
        options = emptyMap(),
        bundles = emptyList(),
        state = state,
        installing = installing
    )
}
