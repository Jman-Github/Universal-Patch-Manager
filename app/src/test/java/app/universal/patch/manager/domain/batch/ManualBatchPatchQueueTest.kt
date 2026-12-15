package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.PendingPatchOptionInputOwnership
import app.universal.patch.manager.domain.repository.collectStringValues
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ManualBatchPatchQueueTest {
    @Test
    fun `temporary local apk is copied into queue owned storage`() {
        val root = Files.createTempDirectory("manual-batch-queue").toFile()
        try {
            val source = root.resolve("input.apk").apply { writeText("apk-data") }
            val input = SelectedApp.Local(
                packageName = "com.example.app",
                version = "1.0",
                file = source,
                temporary = true
            )
            val (prepared, ownedPath) = prepareManualBatchInput(
                input = input,
                targetDirectory = root.resolve("queue")
            )
            val local = assertIs<SelectedApp.Local>(prepared)

            assertFalse(local.temporary)
            assertNotEquals(source.canonicalPath, local.file.canonicalPath)
            assertTrue(source.delete())
            assertTrue(local.file.isFile)
            assertEquals("apk-data", local.file.readText())
            assertEquals(local.file.canonicalPath, ownedPath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `queueing an app with another bundle adds an entry instead of replacing it`() {
        val entries = listOf(entry(bundle = 1))

        assertEquals(-1, manualBatchEntryIndex(entries, null, APP, mapOf(2 to setOf("Other"))))
        assertEquals("$APP#2", nextManualBatchEntryKey(entries, APP))
        assertEquals("com.example.other", nextManualBatchEntryKey(entries, "com.example.other"))
    }

    @Test
    fun `queueing an app with the same bundles replaces its entry`() {
        val entries = listOf(entry(bundle = 1), entry(bundle = 2, key = "$APP#2"))

        assertEquals(1, manualBatchEntryIndex(entries, null, APP, mapOf(2 to setOf("Other"))))
        assertEquals(0, manualBatchEntryIndex(entries, APP, APP, mapOf(2 to setOf("Other"))))
        assertEquals("$APP#3", nextManualBatchEntryKey(entries, APP))
    }

    @Test
    fun `batch items for the same app keep their own keys and order`() {
        val first = BatchPatchItem(
            packageName = APP,
            appName = "App",
            version = null,
            versionCode = null,
            input = null,
            selection = mapOf(1 to setOf("Patch")),
            options = emptyMap(),
            bundles = listOf(
                BatchBundleRef(1, "First bundle", null, setOf("Patch")),
                BatchBundleRef(2, "Second bundle", null, setOf("Patch"))
            ),
            state = BatchItemState.READY
        )
        val second = first.copy(selection = mapOf(2 to setOf("Patch")), key = "$APP#2")

        assertEquals(APP, first.key)
        assertEquals(
            listOf("$APP#2", APP),
            reorderBatchItems(listOf(first, second), listOf("$APP#2", APP)).map { it.key }
        )
        assertEquals("First bundle", first.selectedBundleNames())
        assertEquals("Second bundle", second.selectedBundleNames())
    }

    @Test
    fun `outputs for the same app keep their own saved entries`() {
        val first = item(key = APP).copy(sourceEntryKey = "saved-youtube")
        val second = item(key = "$APP#2").copy(sourceEntryKey = "saved-youtube")
        val other = item(key = "com.example.other").copy(sourceEntryKey = "saved-other")

        assertTrue(sharesBatchSourceEntry(listOf(first, second, other), first))
        assertFalse(sharesBatchSourceEntry(listOf(first, other), first))
        assertFalse(sharesBatchSourceEntry(listOf(first, second, other), other))
    }

    @Test
    fun `an output waits to install while the app is still a queued input`() {
        val patched = item(key = APP).copy(
            state = BatchItemState.SUCCEEDED,
            patchedFile = Files.createTempFile("patched", ".apk").toFile().apply { deleteOnExit() }
        )
        val waiting = item(key = "$APP#2").copy(
            input = SelectedApp.Installed(packageName = APP, version = "1.0")
        )
        val running = BatchRunState(
            items = listOf(patched, waiting),
            phase = BatchPhase.RUNNING,
            policy = BatchInstallPolicy.SAVE_ONLY
        )

        assertFalse(running.canInstallBatchItem(patched))
        assertTrue(running.copy(phase = BatchPhase.FINISHED).canInstallBatchItem(patched))
        assertTrue(
            running.copy(items = listOf(patched, waiting.copy(state = BatchItemState.SUCCEEDED)))
                .canInstallBatchItem(patched)
        )
    }

    @Test fun cancellingAStagedCopyLeavesNoOrphan() = runBlocking {
        val root = Files.createTempDirectory("manual-batch-cancel").toFile()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        try {
            val source = root.resolve("original.apks").apply { writeText("original") }
            val staging = root.resolve("queue")
            val queue = ManualBatchPatchQueue({
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                staging
            }, ::collectStringValues, PendingPatchOptionInputOwnership())
            val submission = launch(start = CoroutineStart.UNDISPATCHED) {
                queue.upsert(SelectedApp.Local(APP, "1", source, temporary = true),
                    mapOf(1 to setOf("Patch")), emptyMap(), false)
            }
            check(entered.await(10, TimeUnit.SECONDS))
            submission.cancel()
            resume.countDown()
            submission.cancelAndJoin()
            assertTrue(queue.snapshot().isEmpty())
            assertTrue(staging.listFiles().orEmpty().isEmpty(), "Cancelled queue copy leaked a staged APK")
            assertEquals("original", source.readText())
        } finally { resume.countDown(); root.deleteRecursively() }
    }

    @Test fun missingPickerInputCannotReplaceAnOwnedQueueEntry() = runBlocking {
        val root = Files.createTempDirectory("queue-replacement").toFile()
        try {
            val source = root.resolve("input.apk").apply { writeText("original") }
            val queue = ManualBatchPatchQueue({ root.resolve("queue") }, ::collectStringValues, PendingPatchOptionInputOwnership())
            val input = SelectedApp.Local(APP, "1", source, temporary = true)
            val selection = mapOf(1 to setOf("Patch"))
            queue.upsert(input, selection, emptyMap(), false)
            val original = queue.snapshot().single()
            assertTrue(source.delete())
            val error = runCatching { queue.upsert(input, selection, emptyMap(), false) }.exceptionOrNull()
            assertEquals(original, queue.snapshot().single())
            assertEquals("original", assertIs<SelectedApp.Local>(original.input).file.readText())
            assertIs<java.io.IOException>(error)
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun removingOneRowKeepsTheStagedApkForItsSibling() = runBlocking {
        val root = Files.createTempDirectory("manual-batch-share").toFile()
        try {
            val source = root.resolve("original.apk").apply { writeText("original") }
            val queue = ManualBatchPatchQueue({ root.resolve("queue") }, ::collectStringValues, PendingPatchOptionInputOwnership())
            queue.upsert(SelectedApp.Local(APP, "1", source, temporary = true), mapOf(1 to setOf("a")), emptyMap(), false)
            val first = queue.snapshot().single()
            queue.upsert(first.input, mapOf(2 to setOf("b")), emptyMap(), false)
            queue.remove(first.key)
            val last = queue.snapshot().single()
            val shared = assertIs<SelectedApp.Local>(last.input).file
            assertTrue(shared.isFile, "Removing one row deleted its sibling's APK")
            queue.remove(last.key)
            assertFalse(shared.exists())
            assertEquals("original", source.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun pickerResetAndExplicitClearKeepTheirOwnRetryPolicy() = runBlocking {
        val queue = ManualBatchPatchQueue({ File(".") }, ::collectStringValues, PendingPatchOptionInputOwnership())
        val input = SelectedApp.Search(APP, "1")
        val both = mapOf(1 to setOf("Phone", "TV"))
        queue.upsert(input, both, emptyMap(), false)
        fun sync(row: BatchPatchItem): BatchConfiguration {
            queue.updateConfiguration(APP, row.selection, row.requestOptions, row.preserveOnAttach,
                row.pendingMorpheOptions, row.downloadScope)
            return queue.snapshot().single().requestedConfiguration()
        }
        val reset = item(APP).copy(input = input, apkRequiredPatchKeys = both,
            bundles = listOf(BatchBundleRef(1, "Bundle", null, both.getValue(1))))
            .withPickerConfiguration(both, emptyMap(), followsDefaults = true, allowUniversal = false)
        val retry = sync(reset)
        assertTrue(retry.followsPickerDefaults)
        assertFalse(retry.preserveOnAttach)
        assertEquals(false, retry.downloadScope?.allowUniversal)
        val tv = mapOf(1 to setOf("TV"))
        assertEquals(tv, retry.selectionForInput { tv })
        val cleared = sync(reset.withPickerConfiguration(emptyMap(), emptyMap(), allowUniversal = false))
        assertTrue(cleared.preserveOnAttach)
        assertEquals(false, cleared.downloadScope?.allowUniversal)
        assertTrue(cleared.selectionForInput { tv }.isEmpty())
    }

    @Test fun uncheckedFileStaysOwnedThroughManualSaveAndAttachmentUntilReset() = runBlocking {
        val active = mutableSetOf<String>()
        val queue = ManualBatchPatchQueue({ File(".") }, ::collectStringValues, PendingPatchOptionInputOwnership(
            onAcquire = { active.addAll(it) }, onRelease = { active.removeAll(it) }))
        val input = SelectedApp.Installed(APP, "1")
        val both = mapOf(1 to setOf("A", "B"))
        val onlyB = mapOf(1 to setOf("B"))
        val path = "/managed/a.png"
        val draft = mapOf(1 to mapOf("A" to mapOf("path" to path)))
        queue.upsert(input, both, emptyMap(), false)
        val saved = item(APP).copy(input = input, selection = both).withPickerConfiguration(onlyB, draft)
        fun sync(row: BatchPatchItem) = queue.updateConfiguration(APP, row.selection, row.requestOptions,
            row.preserveOnAttach, row.pendingMorpheOptions, row.downloadScope)
        sync(saved)
        assertEquals(setOf(path), active)
        assertTrue(saved.options.isEmpty())
        queue.upsert(SelectedApp.Installed(APP, "2"), saved.selection, saved.requestOptions, false, key = APP)
        assertEquals(setOf(path), active)
        assertEquals(draft, queue.snapshot().single().requestedConfiguration().options)
        sync(saved.withPickerConfiguration(onlyB, emptyMap()))
        assertTrue(active.isEmpty())
        assertTrue(queue.snapshot().single().options.isEmpty())
    }

    @Test fun deferredFileOptionIsOwnedUntilTheLastQueueReferenceIsRemoved() = runBlocking {
        val owned = mutableSetOf<String>()
        val queue = ManualBatchPatchQueue({ File(".") }, ::collectStringValues, PendingPatchOptionInputOwnership(
            onAcquire = { owned.addAll(it) }, onRelease = { owned.removeAll(it) }))
        val path = "/managed/phone-theme.png"
        val deferred = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("Theme"),
            options = mapOf("Theme" to mapOf("icons" to Option.SerializedValue.fromValue(listOf(path)))),
            displayName = "not-an-option")))
        val selection = mapOf(1 to setOf("Theme"))
        queue.upsert(SelectedApp.Installed(APP, "1"), selection, emptyMap(), false, pendingMorpheOptions = deferred)
        assertEquals(setOf(path), owned, "Pending variant file lost its queue ownership")
        queue.updateConfiguration(APP, selection, mapOf(1 to mapOf("Theme" to mapOf("icons" to listOf(path)))), true, null)
        assertEquals(setOf(path), owned)
        queue.remove(APP)
        assertTrue(owned.isEmpty())
    }

    private fun item(key: String) = BatchPatchItem(
        packageName = APP,
        appName = "App",
        version = "1.0",
        versionCode = null,
        input = null,
        selection = mapOf(1 to setOf("Patch")),
        options = emptyMap(),
        bundles = emptyList(),
        state = BatchItemState.READY,
        key = key
    )

    private fun entry(bundle: Int, key: String = APP) = ManualBatchPatchEntry(
        input = SelectedApp.Local(
            packageName = APP,
            version = "1.0",
            file = File("app.apk"),
            temporary = false
        ),
        selection = mapOf(bundle to setOf("Patch")),
        options = emptyMap(),
        useMount = false,
        key = key
    )

    private companion object {
        const val APP = "com.example.app"
    }
}
