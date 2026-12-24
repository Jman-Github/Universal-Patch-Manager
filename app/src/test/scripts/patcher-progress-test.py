"""Run manager progress tracking regressions without a runtime repository checkout."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[4]
CACHE = Path(os.environ.get("GRADLE_USER_HOME", ROOT / ".gradle-user-home")) / "caches/modules-2/files-2.1"
JAVA = Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-17")) / "bin/java.exe"

def artifact(group, name, version="*", extension="jar"):
    matches = list((CACHE / group / name).glob(version + "/*/*." + extension))
    return max(matches, key=lambda p: p.stat().st_mtime)

def cp(files):
    return os.pathsep.join(map(str, files))

compiler = [artifact("org.jetbrains.kotlin", name, "2.4.10") for name in
    ("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-reflect", "kotlin-script-runtime")]
compiler += [artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
             artifact("org.jetbrains", "annotations", "13.0")]
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="patcher-progress-", dir=ROOT / "build") as temporary:
    work = Path(temporary)
    compose = work / "compose.jar"
    with zipfile.ZipFile(artifact("androidx.compose.runtime", "runtime-android", extension="aar")) as archive:
        compose.write_bytes(archive.read("classes.jar"))
    android = next((Path(os.environ["ANDROID_HOME"]) / "platforms").glob("android-37*/android.jar"))
    dependencies = [compose, android, artifact("androidx.collection", "collection-jvm"),
                    artifact("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.10"),
                    artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
                    artifact("junit", "junit", "4.13.2"), artifact("org.hamcrest", "hamcrest-core")]
    sources = []
    # The JVM check uses the production models, omitting only Android parcel/resource annotations.
    for relative in ("patcher/PatcherProgress.kt", "ui/model/PatcherStep.kt"):
        source = ROOT / "app/src/main/java/app/universal/patch/manager" / relative
        models = source.read_text()
        models = re.sub(r"import (android.os.Parcelable|androidx.annotation.StringRes|app.universal.patch.manager.R|kotlinx.parcelize.Parcelize)\n", "", models)
        models = re.sub(r"enum class StepCategory\([^}]+}", "enum class StepCategory { PREPARING, PATCHING, SAVING }", models)
        models = models.replace("@Parcelize\n", "").replace(" : Parcelable", "")
        target = work / source.name
        target.write_text(models)
        sources.append(target)
    sources += [ROOT / "app/src/main/java/app/universal/patch/manager/ui/model" / name
                for name in ("PatcherProgressTracker.kt", "ExpandableStepProgress.kt")]
    sources += [ROOT / "app/src/test/java/app/universal/patch/manager/ui/model/PatcherProgressTrackerTest.kt"]
    sources += [ROOT / "app/src/main/java/app/universal/patch/manager/patcher/patch/PatchBundleType.kt",
                ROOT / "app/src/main/java/app/universal/patch/manager/patcher/worker/PatchExecutionProgress.kt",
                ROOT / "app/src/test/java/app/universal/patch/manager/patcher/worker/PatchExecutionProgressTest.kt"]
    sources += [ROOT / "app/src/main/java/app/universal/patch/manager/patcher/worker/ReseamProgressFraction.kt",
                ROOT / "app/src/test/java/app/universal/patch/manager/patcher/worker/ReseamProgressFractionTest.kt"]
    sources += [ROOT / "app/src/main/java/app/universal/patch/manager/patcher/split/SplitMergeProgress.kt",
                ROOT / "app/src/test/java/app/universal/patch/manager/patcher/split/SplitMergeProgressTest.kt"]
    replay_test = work / "MorpheSnapshotReplayTest.kt"
    replay_test.write_text("""
package app.universal.patch.manager.ui.model

import androidx.compose.runtime.mutableStateListOf
import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.RemoteError
import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.worker.PatchExecutionProgress
import org.junit.Assert.*
import org.junit.Test

class MorpheSnapshotReplayTest {
    private val a = StepId.ExecutePatch(0)
    private val b = StepId.ExecutePatch(1)
    private val execution = PatchExecutionProgress()
    private val progress = tracker(morphe = true)

    private fun tracker(morphe: Boolean) = PatcherProgressTracker(
        steps = mutableStateListOf(
            Step(StepId.ExecutePatches, "Execute", StepCategory.PATCHING, hide = true),
            Step(a, "A", StepCategory.PATCHING),
            Step(b, "B", StepCategory.PATCHING),
            Step(StepId.WriteAPK, "Write", StepCategory.SAVING),
            Step(StepId.SignAPK, "Sign", StepCategory.SAVING)
        ),
        stepSubSteps = mutableMapOf(),
        isMorpheSelection = { morphe }
    )

    private fun row(id: StepId) = progress.steps.single { it.id == id }
    private fun record(event: ProgressEvent) = execution.record(PatchBundleType.MORPHE, event)

    private fun replay(event: ProgressEvent, failed: Set<Int> = emptySet()) {
        record(event)
        progress.applyPatchExecutionOrder(execution.snapshotOrder(PatchBundleType.MORPHE, event))
        progress.seedProgressFromSnapshot(event, failed)
        progress.processProgressEventLocked(event)
    }

    @Test fun missedFinalizerAndGroupResultsDoNotTurnAWriteFailureIntoAPatchFailure() {
        record(ProgressEvent.Started(a))
        record(ProgressEvent.Started(b))
        replay(ProgressEvent.Completed(b))
        assertEquals(State.RUNNING, row(a).state)
        assertEquals(State.COMPLETED, row(b).state)
        assertEquals(State.WAITING, row(StepId.WriteAPK).state)

        record(ProgressEvent.Completed(a))
        record(ProgressEvent.Completed(StepId.ExecutePatches))
        replay(ProgressEvent.Progress(StepId.WriteAPK, 1L, 2L))
        assertEquals(State.COMPLETED, row(a).state)
        assertEquals(State.RUNNING, row(StepId.WriteAPK).state)
        progress.reconcileFailureState("Write failed")
        assertEquals(StepId.WriteAPK, progress.steps.single { it.state == State.FAILED }.id)
        for (id in listOf(a, b, StepId.ExecutePatches)) assertEquals(State.COMPLETED, row(id).state)
    }

    @Test fun laterPatchSnapshotSettlesOnlyTheFinishedPrefixAndKeepsFailures() {
        val c = StepId.ExecutePatch(2)
        progress.steps.add(progress.steps.indexOf(row(StepId.WriteAPK)), Step(c, "C", StepCategory.PATCHING))
        val failed = setOf(c.index)
        replay(ProgressEvent.Started(StepId.ExecutePatches))
        replay(ProgressEvent.Progress(a, 1L, 2L, "Pending"))
        record(ProgressEvent.Started(b))
        replay(ProgressEvent.Failed(c, RemoteError("Patch", "Failed", "C stack")), failed)
        assertEquals(State.RUNNING, row(a).state)
        assertEquals(State.RUNNING, row(b).state)

        record(ProgressEvent.Completed(a))
        replay(ProgressEvent.Progress(b), failed)
        assertEquals(State.COMPLETED, row(a).state)
        assertNull(row(a).message)
        assertNull(row(a).progress)
        assertEquals(State.RUNNING, row(b).state)
        assertEquals(State.RUNNING, row(StepId.ExecutePatches).state)

        record(ProgressEvent.Completed(b))
        record(ProgressEvent.Completed(StepId.ExecutePatches))
        replay(ProgressEvent.Started(StepId.SignAPK), failed)
        assertEquals(State.COMPLETED, row(b).state)
        assertEquals(State.COMPLETED, row(StepId.ExecutePatches).state)
        assertEquals(State.FAILED, row(c).state)
        assertEquals("C stack", row(c).message)
    }

    @Test fun missingOrderOrNonMorpheOrderCannotSettleAnEarlierRunningPatch() {
        for (morphe in listOf(true, false)) {
            val state = tracker(morphe)
            state.processProgressEventLocked(ProgressEvent.Started(a))
            state.applyPatchExecutionOrder(if (morphe) emptyList() else listOf(a.index, b.index))
            val next = ProgressEvent.Started(b)
            state.seedProgressFromSnapshot(next, emptySet())
            state.processProgressEventLocked(next)
            assertEquals(State.RUNNING, state.steps.single { it.id == a }.state)
        }
    }
}
""", encoding="utf-8")
    sources.append(replay_test)
    # Check the merger's production failure/cancellation row mapping too.
    merger = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/screen/MergeSplitApkScreen.kt").read_text()
    resolver = merger.split("private fun resolveSubStepState(", 1)[1].split(
        "private fun calculateSplitMergeProgress(", 1)[0]
    dashboard = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/viewmodel/DashboardViewModel.kt").read_text()
    statuses = dashboard.split("enum class SplitMergeStepStatus {", 1)[1].split("}", 1)[0]
    merger_test = work / "MergerFailureTest.kt"
    merger_test.write_text(
        "package app.universal.patch.manager.ui.model\n"
        + "enum class SplitMergeStepStatus {" + statuses + "}\n"
        + "private fun resolveSubStepState(" + resolver + """
class MergerFailureTest {
    @org.junit.Test fun stoppedMergeNeverShowsRunningSubSteps() {
        for (status in listOf(SplitMergeStepStatus.FAILED, SplitMergeStepStatus.COMPLETED)) {
            for (current in -1..3) for (index in 0..3) for (skipped in listOf(false, true)) {
                org.junit.Assert.assertNotEquals(State.RUNNING,
                    resolveSubStepState(index, skipped, current, status))
            }
        }
        org.junit.Assert.assertEquals(State.RUNNING,
            resolveSubStepState(1, false, 1, SplitMergeStepStatus.RUNNING))
        org.junit.Assert.assertEquals(State.FAILED,
            resolveSubStepState(1, false, 1, SplitMergeStepStatus.FAILED))
    }
}
""")
    sources.append(merger_test)
    classes = work / "classes"
    subprocess.run([str(JAVA), "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(dependencies),
        "-d", str(classes), *map(str, sources)], check=True, timeout=120)
    subprocess.run([str(JAVA), "-cp", cp([classes] + dependencies), "org.junit.runner.JUnitCore",
        "app.universal.patch.manager.ui.model.PatcherProgressTrackerTest",
        "app.universal.patch.manager.ui.model.MorpheSnapshotReplayTest",
        "app.universal.patch.manager.ui.model.MergerFailureTest",
        "app.universal.patch.manager.patcher.worker.PatchExecutionProgressTest",
        "app.universal.patch.manager.patcher.worker.ReseamProgressFractionTest",
        "app.universal.patch.manager.patcher.split.SplitMergeProgressTest"], check=True, timeout=90)
