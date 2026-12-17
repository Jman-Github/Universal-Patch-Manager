package app.universal.patch.manager.domain.batch

import app.revanced.library.ApkSigner
import app.universal.patch.manager.domain.manager.InPlaceApkSigner
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.ui.model.SelectedApp
import java.io.File
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Date
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BatchApkDownloadTest {
    private val pin = "ab".repeat(32)
    private fun missing(name: String) = BatchPatchItem(
        name, name, null, null, null, emptyMap(), emptyMap(), bundles = emptyList(),
        state = BatchItemState.NEEDS_APK
    )

    @Test fun disabledOrAlreadyChosenNeverCallsDownloader() = runBlocking {
        val absent = missing("test.app")
        val chosen = SelectedApp.Local("test.app", "1", File("manual.apk"), false)
        val rows = listOf(absent.copy(input = chosen), absent.copy(state = BatchItemState.READY, input = chosen),
            absent.copy(input = SelectedApp.Search("test.app", "2")), absent.copy(state = BatchItemState.EXCLUDED),
            absent.copy(forceVersionMismatch = true), absent.copy(preserveOnAttach = true))
        val off = rows + absent
        assertSame(off, off.fillMissingBatchApks(false) { error("disabled") })
        var calls = 0
        val result = rows.fillMissingBatchApks(true) { calls++; null }
        assertEquals(0, calls)
        result.zip(rows).forEach { (actual, original) -> assertSame(original, actual) }
    }

    @Test fun failedAndUnverifiableRowsRemainManualAndNextOneRuns() = runBlocking {
        val items = listOf("failed", "unverified", "good").map(::missing)
        val calls = mutableListOf<String>()
        val result = items.fillMissingBatchApks(true) { item ->
            calls += item.key
            when (item.key) {
                "failed" -> throw IOException()
                "unverified" -> null
                else -> item.copy(state = BatchItemState.READY,
                    input = SelectedApp.Local(item.key, "2", File("staged.apk"), false))
            }
        }
        assertEquals(items.map { it.key }, calls)
        assertTrue(result.take(2).all { it.canAttachInput && it.input == null && it.batchDownloadFailed })
        assertTrue(result.last().state.isRunnable)
        assertFalse(result.last().batchDownloadFailed)
    }

    @Test fun verifiedInputWaitingForOptionsDoesNotStrandReadySibling() = runBlocking {
        val first = missing("app")
        val other = missing("other").copy(state = BatchItemState.READY)
        val file = SelectedApp.Local("app", "1", File("staged.apk"), false)
        val selection = mapOf(1 to setOf("patch"))
        val review = BatchPatchReview(selection, emptyMap(), emptyMap(),
            issue = BatchSelectionIssue.RequiredOptions(listOf("patch")))
        val pending = first.copy(input = file, selection = selection, patchReview = review,
            state = BatchItemState.MISSING_PATCHES, bundles = listOf(BatchBundleRef(1, "source", null, selection.getValue(1))))
        val plan = BatchRunState(listOf(pending, other), BatchPhase.PREFLIGHT, BatchInstallPolicy.SAVE_ONLY)
        assertFalse(plan.canStartBatchPatch())
        val items = listOf(first, other).fillMissingBatchApks(true) { pending }
        val downloaded = items.first()
        assertTrue(downloaded.canEditPatches && !downloaded.batchDownloadFailed)
        assertSame(file, downloaded.input)
        assertTrue(plan.copy(items = items).canStartBatchPatch())
        assertEquals(listOf(other), plan.copy(items = items).runnable)
        assertFalse(plan.copy(items = listOf(downloaded.copy(state = BatchItemState.EXCLUDED), other)).canStartBatchPatch())
        assertFalse(downloaded.copy(patchReview = review.copy(versionMismatch = true)).canReviewBatchDownload)
        assertFalse(downloaded.copy(patchReview = review.copy(missingSources = selection)).canReviewBatchDownload)
        assertFalse(downloaded.copy(patchReview = review.copy(missing = selection)).canReviewBatchDownload)
        val options = mapOf(1 to mapOf("patch" to mapOf("path" to "overlay.png")))
        val fixed = downloaded.withPickerConfiguration(selection, options, reviewed = review)
        assertTrue(fixed.state.isRunnable)
        assertSame(file, fixed.input)
    }

    @Test fun pluginCancellationIsLocalButQueueCancellationPropagates() = runBlocking {
        assertFalse(stageBatchDownload { throw CancellationException("plugin stopped") })
        assertTrue(stageBatchDownload { true })
        var resumed = false
        val job = launch {
            stageBatchDownload {
                this@launch.cancel()
                throw CancellationException("queue stopped")
            }
            resumed = true
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(resumed)
    }

    @Test fun pluginTimeoutDoesNotCancelTheBatch() = runBlocking {
        val result = listOf(missing("slow"), missing("next")).fillMissingBatchApks(true) { item ->
            if (item.key == "slow") withTimeoutOrNull(120_000L) { withTimeout(0L) { error("timed out") } }
            item.copy(state = BatchItemState.READY)
        }
        assertTrue(result.first().batchDownloadFailed && result.first().canAttachInput)
        assertTrue(result.last().state.isRunnable)
    }

    @Test fun cancellingParentStillStopsTheBatch() = runBlocking {
        val seen = mutableListOf<String>()
        val job = launch {
            listOf(missing("first"), missing("next")).fillMissingBatchApks(true) { item ->
                seen += item.key
                cancel()
                withTimeout(0L) { error("unreachable") }
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("first"), seen)
    }

    @Test fun cancellationStopsLookup() {
        assertFailsWith<CancellationException> {
            runBlocking { listOf(missing("app")).fillMissingBatchApks(true) { throw CancellationException() } }
        }
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test fun readsVerifiedCertificateAndRejectsTampering() {
        val apk = temporary.newFile("batch.apk")
        ApkModule().use { module ->
            module.setManifest(AndroidManifestBlock().apply {
                packageName = "test.app"
                versionName = "2"
                versionCode = 42
                setMinSdkVersion(26)
            })
            module.add(ByteInputSource("payload".toByteArray(), "assets/payload.txt"))
            module.writeApk(apk)
        }
        assertEquals(null, verifiedBatchSigner(apk, 33))
        val key = ApkSigner.newPrivateKeyCertificatePair("Batch test", Date(System.currentTimeMillis() + 86_400_000))
        InPlaceApkSigner("test", key.privateKey, listOf(key.certificate)).sign(apk, 26)
        val expected = MessageDigest.getInstance("SHA-256").digest(key.certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, verifiedBatchSigner(apk, 33))
        RandomAccessFile(apk, "rw").use { file ->
            // Change the first local header timestamp without touching the signing block.
            file.seek(10)
            val changed = file.read() xor 1
            file.seek(10)
            file.write(changed)
        }
        assertEquals(null, verifiedBatchSigner(apk, 33))
    }

    @Test fun pinMustMatchThePackageVersionAndBuildThatDeclaredIt() {
        val row = mapOf("packageName" to "test.app", "versions" to listOf("2"),
            "versionCodes" to mapOf("2" to listOf(42)), "signatures" to listOf(pin.uppercase()))
        fun targets(vararg entries: Map<String, Any>) = BundleMetadata(PatchBundleType.MORPHE,
            listOf(mapOf("name" to "patch", "compatiblePackages" to entries.toList()))
        ).patches.single().compatiblePackages.orEmpty()
        val signed = targets(row)
        assertTrue(signed.acceptsBatchApk("test.app", "2", 42, pin))
        assertFalse(signed.acceptsBatchApk("wrong.app", "2", 42, pin))
        assertFalse(signed.acceptsBatchApk("test.app", "1", 42, pin))
        assertFalse(signed.acceptsBatchApk("test.app", "2", 99, pin))
        assertFalse(signed.acceptsBatchApk("test.app", "2", 42, "cd".repeat(32)))
        assertFalse(signed.acceptsBatchApk("test.app", "2", 42, null))
        val unpinned = row - "signatures"
        assertFalse(targets(unpinned).acceptsBatchApk("test.app", "2", 42, pin))
        assertFalse(targets(unpinned, row + ("packageName" to "other")).acceptsBatchApk("test.app", "2", 42, pin))
        assertFalse(targets(row + ("signatures" to listOf("bad"))).acceptsBatchApk("test.app", "2", 42, "bad"))
    }
}
