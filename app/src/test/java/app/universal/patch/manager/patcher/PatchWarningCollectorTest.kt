package app.universal.patch.manager.patcher

import app.universal.patch.manager.domain.batch.BatchItemState
import app.universal.patch.manager.domain.batch.BatchResultItemSnapshot
import app.universal.patch.manager.domain.batch.BatchResultSnapshot
import app.universal.patch.manager.patcher.logger.LogLevel
import app.universal.patch.manager.patcher.logger.PatchRunWarnings
import app.universal.patch.manager.patcher.logger.PatchWarningCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PatchWarningCollectorTest {
    @Test fun ignoresRoutineLogsAndRetainsOnlyTheFinalHiddenReplay() {
        val run = PatchWarningCollector(reseam = false)
        run.log(LogLevel.WARN, "JVM unavailable; using ART")
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.WARN, "first patch pass")
        run.progress(ProgressEvent.Completed(StepId.ExecutePatches))
        // Alternate AAPT2 replay hides duplicate step-start events, not the attempt log.
        run.log(LogLevel.INFO, "AAPT2 fallback: true (legacy)")
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.INFO, "warning in an INFO message")
        run.log(LogLevel.TRACE, "trace")
        run.log(LogLevel.ERROR, "a failure is not a patch warning")
        run.log(LogLevel.WARN, "No progress for 65s, taking the stacks of all threads")
        run.log(LogLevel.WARN, "Threads, heap=23MB/1024MB: stack trace")
        run.log(LogLevel.WARN, "optional target absent")
        run.log(LogLevel.INFO, "Writing patched files...")
        run.log(LogLevel.WARN, "compiler output")
        assertEquals(PatchRunWarnings(1, listOf("optional target absent")), run.snapshot())
    }

    @Test fun cleanRetryDoesNotInheritWarningsFromPreviousWorkerOrFrameworkAttempt() {
        val run = PatchWarningCollector(reseam = false)
        run.progress(ProgressEvent.Started(StepId.ExecutePatch(0)))
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.WARN, "could not apply optional rule")
        run.log(LogLevel.WARN, "Framework decode failed, clearing framework cache and retrying once: example")
        run.log(LogLevel.INFO, "Applying patches...")
        assertEquals(PatchRunWarnings(), run.snapshot())
        run.log(LogLevel.WARN, "another pass")
        run.progress(ProgressEvent.Started(StepId.LoadPatches))
        assertEquals(PatchRunWarnings(), run.snapshot())
    }

    @Test fun inputOmissionSurvivesAReplayButAbandonedOutputWarningsDoNot() {
        val run = PatchWarningCollector(reseam = false)
        val missingObb = "Patching without the OBB files of game.apks: missing"
        val finalOutput = "Added placeholder drawables: final_icon"
        run.log(LogLevel.WARN, missingObb)
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.INFO, "Writing patched files...")
        // Even a very noisy discarded pass must not evict the shared input detail.
        repeat(200) { run.log(LogLevel.WARN, "Added placeholder drawables: discarded $it") }
        run.log(LogLevel.INFO, "Applying patches...")
        run.progress(ProgressEvent.Started(StepId.WriteAPK))
        run.log(LogLevel.WARN, finalOutput)
        assertEquals(PatchRunWarnings(2, listOf(missingObb, finalOutput)), run.snapshot())
    }

    @Test fun splitInputWarningSurvivesLoadPatchesButNotANewRuntime() {
        val run = PatchWarningCollector(reseam = false)
        val missingObb = "Patching without the OBB files of game.apks: missing"
        run.progress(ProgressEvent.Started(StepId.PrepareSplitApk))
        run.log(LogLevel.WARN, missingObb)
        run.progress(ProgressEvent.Completed(StepId.PrepareSplitApk))
        run.progress(ProgressEvent.Started(StepId.LoadPatches))
        run.log(LogLevel.INFO, "Applying patches...")
        run.progress(ProgressEvent.Completed(StepId.WriteAPK))
        assertEquals(PatchRunWarnings(1, listOf(missingObb)), run.snapshot())

        run.progress(ProgressEvent.Started(StepId.PrepareSplitApk))
        run.progress(ProgressEvent.Started(StepId.LoadPatches))
        run.log(LogLevel.INFO, "Applying patches...")
        assertEquals(PatchRunWarnings(), run.snapshot())
    }

    @Test fun revancedSanitizerReportsFollowTheInputOrTheFinalWriteAcrossAaptFallback() {
        val run = PatchWarningCollector(reseam = false)
        val input = "Skipped 1 mislabeled image resource rename(s) due to entry name collisions: a.png -> a.jpg"
        val final = "Removed 1 unsupported decoded manifest entry"
        run.progress(ProgressEvent.Started(StepId.LoadPatches))
        run.log(LogLevel.WARN, input)
        run.log(LogLevel.INFO, "Applying patches...")
        run.progress(ProgressEvent.Started(StepId.WriteAPK))
        run.log(LogLevel.WARN, "Removed 3 unsupported decoded manifest entries in earlier pass")
        run.log(LogLevel.INFO, "AAPT2 fallback: true (legacy)")
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.INFO, "Writing patched files...")
        run.log(LogLevel.WARN, "compiler diagnostics")
        run.log(LogLevel.WARN, final)
        assertEquals(PatchRunWarnings(2, listOf(input, final)), run.snapshot())
    }

    @Test fun parallelPatchAndSanitizerCallbacksKeepAccurateCounts() = runBlocking {
        val run = PatchWarningCollector(reseam = false)
        run.log(LogLevel.INFO, "Applying patches...")
        val collision = "Skipped 1 decoded image resource rename(s) due to collisions: icon.png -> icon.jpg"
        val jobs = List(4) { patch ->
            launch(Dispatchers.Default) {
                repeat(250) {
                    run.log(LogLevel.WARN, collision)
                    run.log(LogLevel.WARN, "patch $patch: missing optional target")
                    if (it % 50 == 0) run.snapshot()
                }
            }
        }
        jobs.forEach { it.join() }
        assertEquals(1001, run.snapshot().count)
        assertEquals(128, run.snapshot().details.size)
    }

    @Test fun repeatedDecodedImageScansCountEachPersistentIssueOncePerPass() {
        val run = PatchWarningCollector(reseam = false)
        val collision = "Skipped 1 decoded image resource rename(s) due to collisions: a.png -> a.jpg"
        val invalid = "Detected 1 decoded image resource(s) with unrecognized signatures: b.png"
        val other = collision.replace("a.png", "c.png")
        run.log(LogLevel.INFO, "Applying patches...")
        repeat(2) { run.log(LogLevel.WARN, "optional target absent") }
        repeat(200) {
            run.log(LogLevel.WARN, collision)
            run.log(LogLevel.WARN, invalid)
        }
        run.log(LogLevel.WARN, other)
        assertEquals(PatchRunWarnings(5, listOf("optional target absent", "optional target absent", collision, invalid, other)),
            run.snapshot())
        run.log(LogLevel.INFO, "Applying patches...")
        run.log(LogLevel.WARN, collision)
        assertEquals(PatchRunWarnings(1, listOf(collision)), run.snapshot())
        run.progress(ProgressEvent.Started(StepId.LoadPatches))
        run.log(LogLevel.WARN, collision)
        assertEquals(PatchRunWarnings(1, listOf(collision)), run.snapshot())
    }

    @Test fun frameworkRetryBeforeApplyingDiscardsTheFailedMergeAndRecoveryLogs() {
        val run = PatchWarningCollector(reseam = false)
        run.progress(ProgressEvent.Started(StepId.ExecutePatch(0)))
        run.log(LogLevel.WARN, "first integration merge")
        run.log(LogLevel.WARN, "Framework decode failed, clearing framework cache and retrying once: example")
        run.log(LogLevel.WARN, "Cleared framework cache (framework decode failure retry)")
        run.progress(ProgressEvent.Started(StepId.ExecutePatch(0)))
        run.log(LogLevel.WARN, "final integration merge")
        run.log(LogLevel.INFO, "Applying patches...")
        assertEquals(PatchRunWarnings(1, listOf("final integration merge")), run.snapshot())
    }

    @Test fun reseamRollbackRemovesOnlyRevertedPatchReferences() {
        val run = PatchWarningCollector(reseam = true)
        run.log(LogLevel.WARN, "ART could not start; retrying")
        run.log(LogLevel.WARN, "[bundle/phone] first phone pass")
        run.log(LogLevel.WARN, "[bundle/tv] TV keeps this warning")
        run.log(LogLevel.WARN, "[extra] rolled back dependency")
        run.log(LogLevel.WARN, "Reseam reverted patches and will run them again: bundle/phone, extra")
        run.log(LogLevel.WARN, "[bundle/phone] final phone pass")
        run.progress(ProgressEvent.Completed(StepId.WriteAPK))
        run.log(LogLevel.WARN, "[native] ART stderr diagnostic")
        assertEquals(PatchRunWarnings(2, listOf("[bundle/tv] TV keeps this warning", "[bundle/phone] final phone pass")), run.snapshot())
    }

    @Test fun rollbackStillCountsCorrectlyAfterOlderDetailsWereTrimmed() {
        val run = PatchWarningCollector(reseam = true)
        repeat(400) { run.log(LogLevel.WARN, "[discard] stale: " + it) }
        repeat(160) { run.log(LogLevel.WARN, "[keep] warning: " + it) }
        run.log(LogLevel.WARN, "Reseam reverted patches and will run them again: discard")
        val report = run.snapshot()
        assertEquals(160, report.count)
        assertTrue(report.details.size < report.count)
        assertEquals("[keep] warning: 159", report.details.last())
        assertEquals(PatchRunWarnings(160), report.withinBudget(0))
        assertEquals(report.count, report.withinBudget(32).count)
        assertTrue(report.withinBudget(32).details.sumOf(String::length) <= 32)
    }

    @Test fun batchReportsRoundTripPerQueueEntryWithoutChangingItsOutcome() {
        val item = BatchResultItemSnapshot(
            packageName = "same.app", appName = "App", version = "1", versionCode = 1,
            state = BatchItemState.SUCCEEDED.name, message = null, patchedFilePath = null,
            installOutcome = null, installMessage = null, installedPackageName = null
        )
        val warned = item.copy(key = "second", patchWarnings = PatchRunWarnings(1, listOf("optional target absent")))
        val saved = BatchResultSnapshot(0L, "SAVE_ONLY", false, listOf(item.copy(key = "first"), warned))
        val restored = Json.decodeFromString<BatchResultSnapshot>(Json.encodeToString(saved))
        assertEquals(saved, restored)
        assertEquals(listOf(0, 1), restored.items.map { it.patchWarnings.count })
        assertTrue(restored.items.all { it.state == BatchItemState.SUCCEEDED.name })
    }
}
