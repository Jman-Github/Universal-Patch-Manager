package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.installer.root.RootMountPhase
import app.universal.patch.manager.domain.installer.root.RootMountResult
import app.universal.patch.manager.domain.repository.withSavedAppMutation
import app.universal.patch.manager.ui.viewmodel.executePatchedMount
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class BatchRegressionContractTest {
    @Test
    fun `mount cancellation after completion publishes once before leaving the package lock`() = runBlocking {
        val events = mutableListOf<String>()
        val cancellation = CancellationException("cancel on dispatch back to the UI")
        val job = launch {
            val owner = coroutineContext[Job]!!
            try {
                withSavedAppMutation("example.app") {
                    executePatchedMount(
                        execute = { phase ->
                            withContext(Dispatchers.IO) {
                                phase(RootMountPhase.COMPLETED)
                                owner.cancel(cancellation)
                                RootMountResult.Success("committed")
                            }
                        },
                        onCommittedCancellation = {
                            yield()
                            events += "published"
                        }
                    )
                }
                events += "returned"
            } catch (cancelled: CancellationException) {
                assertTrue(cancelled === cancellation || cancelled.cause === cancellation)
                events += "cancelled"
                throw cancelled
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        withSavedAppMutation("example.app") { events += "released" }
        assertTrue(events == listOf("published", "cancelled", "released"), "committed mount was not published once")
    }

    @Test
    fun `mount cancellation before completion never publishes the selected build`() = runBlocking {
        var published = false
        val cancelled = CancellationException("cancel before commit")
        val failure = runCatching {
            executePatchedMount(
                execute = { phase ->
                    phase(RootMountPhase.COMMITTING)
                    throw cancelled
                },
                onCommittedCancellation = { published = true }
            )
        }.exceptionOrNull()
        assertTrue(failure === cancelled)
        assertFalse(published)
    }

    @Test
    fun `mount cleanup alone cannot publish or report the requested build as active`() = runBlocking {
        var published = false
        val result = runCatching {
            executePatchedMount(
                execute = { RootMountResult.Success("cleanup") },
                onCommittedCancellation = { published = true }
            )
        }
        assertFalse(published)
        assertFalse(result.getOrNull() is RootMountResult.Success, "cleanup alone counted as activation")
    }

    @Test
    fun `saved result keeps the published output identity across notification restore`() {
        val json = Json { ignoreUnknownKeys = true }
        val record = """{
            "packageName":"example.app","appName":"Example","version":"7","versionCode":42,
            "state":"SUCCEEDED","message":null,"patchedFilePath":"saved.apk",
            "installOutcome":null,"installMessage":null,"installedPackageName":null,
            "savedForLater":true,"sourceEntryKey":"example.app__bundle_a",
            "savedOutput":{
                "entryKey":"example.app__bundle_a","packageName":"example.app",
                "version":"7","versionCode":42,"createdAt":123,
                "sha256":"${"a".repeat(64)}"
            }
        }"""
        val item = json.decodeFromString<BatchResultItemSnapshot>(record)
        val restored = json.parseToJsonElement(json.encodeToString(item)).jsonObject
        assertEquals(
            json.parseToJsonElement(record).jsonObject.getValue("savedOutput"),
            restored["savedOutput"],
            "lost the saved output identity"
        )
    }

    @Test
    fun `saved AutoPatch result accepts renamed local bundles after restore`() {
        val published = savedPayload()
        val restored = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(published))
        val local = published.bundles.single()
        val renamed = local.copy(displayName = "My patches", sourceName = "New title")
        val current = published.copy(bundles = listOf(renamed))

        assertEquals(restoreBatchSelection(restored), restoreBatchSelection(current))
        assertTrue(matchesSavedBatchPayload(current, restored), "local bundle rename invalidated the saved result")
    }

    @Test
    fun `saved batch payload still pins patch inputs and revision after a rename`() {
        val saved = savedPayload()
        val local = saved.bundles.single().copy(displayName = "Renamed")
        fun changed(bundle: PatchProfilePayload.Bundle) = saved.copy(bundles = listOf(bundle))

        assertFalse(matchesSavedBatchPayload(null, saved))
        assertFalse(matchesSavedBatchPayload(saved, null))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(bundleUid = 2)), saved))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(patches = listOf("Other"))), saved))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(options = emptyMap())), saved))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(sourceEndpoint = "remote")), saved))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(version = "4")), saved))
        assertFalse(matchesSavedBatchPayload(changed(local.copy(archiveSha256 = "b".repeat(64))), saved))
        assertFalse(matchesSavedBatchPayload(changed(local).copy(patchedAt = 456L), saved))
        val workflow = saved.signatureWorkflow.copy(injected = true)
        assertFalse(matchesSavedBatchPayload(changed(local).copy(signatureWorkflow = workflow), saved))
    }

    private fun savedPayload() = PatchProfilePayload(
        bundles = listOf(
            PatchProfilePayload.Bundle(
                bundleUid = 1,
                patches = listOf("Example"),
                options = mapOf("Example" to mapOf("flag" to Option.SerializedValue(JsonPrimitive(true)))),
                displayName = "Local",
                sourceName = "Original title",
                version = "3",
                archiveSha256 = "a".repeat(64)
            )
        ),
        patchedAt = 123L
    )

    @Test
    fun `old saved results decode without inventing an output identity`() {
        val record = """{
            "packageName":"example.app","appName":"Example","version":"7","versionCode":42,
            "state":"SUCCEEDED","message":null,"patchedFilePath":"saved.apk",
            "installOutcome":null,"installMessage":null,"installedPackageName":null,
            "savedForLater":true,"sourceEntryKey":"example.app__bundle_a"
        }"""
        val item = Json.decodeFromString<BatchResultItemSnapshot>(record)
        assertTrue(item.savedForLater)
        assertFalse("savedOutput" in Json.parseToJsonElement(Json.encodeToString(item)).jsonObject)
    }

    @Test
    fun `interactive downloader activities are limited to user batches`() {
        assertTrue(allowsInteractiveBatchActivity(scheduled = false))
        assertFalse(allowsInteractiveBatchActivity(scheduled = true))
    }

    @Test
    fun `active batch only reopens its matching request`() {
        val requested = batchPlanRequestKey(listOf("one", "two"))
        val different = batchPlanRequestKey(listOf("three", "four"))

        assertTrue(
            canOpenBatchPlan(
                currentPhase = BatchPhase.RUNNING,
                currentRequestKey = requested,
                currentPackageNames = requested.packageNames,
                currentScheduled = false,
                requestedKey = requested
            )
        )
        assertFalse(
            canOpenBatchPlan(
                currentPhase = BatchPhase.RUNNING,
                currentRequestKey = requested,
                currentPackageNames = requested.packageNames,
                currentScheduled = false,
                requestedKey = different
            )
        )
        assertTrue(
            canOpenBatchPlan(
                currentPhase = BatchPhase.FINISHED,
                currentRequestKey = requested,
                currentPackageNames = requested.packageNames,
                currentScheduled = false,
                requestedKey = different
            )
        )
    }

    @Test
    fun `batch saves and installs hold source and output keys until cleanup`() {
        val path = "src/main/java/app/universal/patch/manager/domain/batch/BatchPatchCoordinator.kt"
        val coordinator = listOf(File(path), File("app", path)).first(File::isFile).readText()
        val save = coordinator.substringAfter("private suspend fun persistPatchedItem(")
            .substringBefore("suspend fun saveForLater(")
        val install = coordinator.substringAfter("private suspend fun installOne(")
            .substringBefore("private suspend fun installWithRootMount(")
        val installed = coordinator.substringAfter("private suspend fun persistInstalledPatchedItem(")
            .substringBefore("private suspend fun prepareReplacedInstalledVariant(")

        fun String.requireOrder(vararg steps: String) {
            var offset = 0
            for (step in steps) {
                val position = indexOf(step, offset)
                assertTrue(position >= 0, "Missing or out of order: $step")
                offset = position + step.length
            }
        }
        save.requireOrder(
            "withSavedAppMutation(item.sourceEntryKey ?: finalPackageName, finalPackageName)",
            "persistPatchedItemLocked(", "installedAppRepository.get(",
            "publishBatchApk(installedAppRepository.patchedAppFilesMutex, output, savedOutput)",
            "installedAppRepository.addOrUpdate(", "installedAppRepository.migrateAutoPatchTarget(",
            "installedAppRepository.delete("
        )
        install.requireOrder(
            "activeInstallKey = key",
            "withSavedAppMutation(item.sourceEntryKey ?: targetPackage, targetPackage)",
            "installOneLocked(", "installWithRootMount(", "requestFallbackInstall(",
            "installOneLocked(", "persistInstalledPatchedItem("
        )
        installed.requireOrder(
            "installedAppRepository.get(",
            "publishBatchApk(installedAppRepository.patchedAppFilesMutex, sourceFile, installedCopy)",
            "installedAppRepository.addOrUpdate(", "pendingHistoricalEntry.commitWith(",
            "installedAppRepository.migrateAutoPatchTarget(", "installedAppRepository.delete("
        )
    }

    @Test
    fun `same version automatic save waits for the activated APK copy and source cleanup`() = runBlocking {
        val dir = createTempDirectory("batch-activation").toFile()
        try {
            val source = "example.app__bundle_a"
            val target = "example.app"
            val saved = dir.resolve("${source}_7.apk").apply { writeText("A") }
            val installed = dir.resolve("${target}_7.apk")
            val output = dir.resolve("batch.apk").apply { writeText("B") }
            val files = Mutex()
            var sourceRow: String? = "A"
            val autoPatch = withSavedAppMutation(source, target) {
                val activated = saved.readText()
                val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                    withSavedAppMutation(source, target) {
                        assertEquals(null, sourceRow, "selected the row before mount cleanup")
                        publishBatchApk(files, output, saved) { sourceRow = "B" }
                    }
                }
                publishBatchApk(files, saved, installed) { assertEquals(activated, installed.readText()) }
                sourceRow = null
                writer
            }
            autoPatch.join()
            assertEquals("A", installed.readText())
            assertEquals("B", saved.readText())
            assertEquals("B", sourceRow)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a sweep between batch file replacement and publication sees the committed row`() = runBlocking {
        val dir = createTempDirectory("batch-publish").toFile()
        try {
            val source = dir.resolve("batch.apk").apply { writeText("B") }
            val target = dir.resolve("saved.apk")
            val files = Mutex()
            var committed = false
            lateinit var sweep: Job
            var swept = false
            publishBatchApk(files, source, target) {
                assertEquals("B", target.readText())
                sweep = launch(start = CoroutineStart.UNDISPATCHED) {
                    files.withLock {
                        if (!committed) target.delete()
                        swept = true
                    }
                }
                assertFalse(swept)
                committed = true
            }
            sweep.join()
            assertTrue(swept)
            assertEquals("B", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
