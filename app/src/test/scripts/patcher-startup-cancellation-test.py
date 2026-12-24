"""Exercise production startup submission and Back cleanup with controlled coroutine races."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
# Reuse only the artifact helpers, without running that script's tests.
namespace = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(namespace["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, JAVA = namespace["compiler"], namespace["deps"], namespace["JAVA"]
deps = deps + [namespace["artifact"]("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2")]
cp = namespace["cp"]
manager = ROOT / "app/src/main/java/app/universal/patch/manager"
source = (manager / "ui/viewmodel/PatcherViewModel.kt").read_text(encoding="utf-8")
screen = (manager / "ui/screen/PatcherScreen.kt").read_text(encoding="utf-8")
# The loading window consumes Back. Both entry points must ask before stopping the job.
loading = screen[screen.index("    if (viewModel.isPreparingSplitSelection"):screen.index("    viewModel.splitSelectionPreparationError")]
assert "&& !showDismissConfirmationDialog" in loading
assert "cancelButtonText = stringResource(" in loading and "onCancel = ::onPageBack" in loading
assert "fun onPageBack() = requestLeave(toDashboard = false)" in screen
stop = screen.split("    if (showDismissConfirmationDialog) {", 1)[1].split("\n    }", 1)[0]
assert "onDismiss = { showDismissConfirmationDialog = false }" in stop
assert "leaveCurrentScreen()" in stop.split("onConfirm = {", 1)[1]
repository = (manager / "domain/worker/WorkerRepository.kt").read_text(encoding="utf-8")
worker = (manager / "patcher/worker/PatcherWorker.kt").read_text(encoding="utf-8")
rejection = repository[repository.index("class UniqueWorkAlreadyRunningException"):repository.index("class WorkerRepository")]
registry = repository[repository.index("    val workerInputs ="):repository.index("    suspend fun hasActiveUniqueWork(")]
release = repository[repository.index("    fun clearActiveUniqueWork("):repository.index("    fun updateActiveProgressSnapshot(")]
close = worker[worker.index("        override fun close()", worker.index("    class Args(")):worker.index("\n    }\n\n    data class SplitSelection(")]
confirmation = source[source.index("    fun shouldConfirmPatchingCancellation()"):source.index("    private var leavingScreen")]
submission = source[source.index("    private suspend fun launchWorker("):source.index("\n    private suspend fun handleDownloaderActivityRequest(")]
back = source[source.index("    fun onBack(cleanupLocalInput: Boolean)"):source.index("\n    fun isDeviceRooted()")]
# Android Main is replaced with the fixture's single-thread event loop.
back = back.replace("Dispatchers.Main.immediate", "dispatcher")
selection = source[source.index("    val currentSelectedApp:"):source.index("    fun currentSelectionSnapshot()")]
cleanup = source[source.index("    private fun hasTemporaryLocalInput()"):source.index("    private suspend fun awaitWorkToFinish(")]
worker_input = source[source.index("        val selectedForRun = when"):source.index("        val resolvedPreparedInput = preparedInput", source.index("        val selectedForRun = when"))]
callback = source.split("            setInputFile = ", 1)[1].split(",\n            handleStartActivityRequest =", 1)[0]
callback = callback.replace("Dispatchers.Main", "dispatcher")
setup = (manager / "ui/viewmodel/SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
ownership = setup[setup.index("internal object ApprovedLocalInputs"):setup.index("internal fun selectionRecommendedVersion(")]
tracking = setup[setup.index("    private fun trackApprovedInput("):setup.index("    override fun onCleared()", setup.index("    private fun trackApprovedInput("))]
release_input = setup[setup.index("    private fun releaseApprovedInput("):setup.index("    var options: Options")]
release_paths = setup[setup.index("        (_selectedApp as? SelectedApp.Local)", setup.index("    override fun onCleared()")):setup.index("        temporaryLocalCleanupPaths.clear()")]
split_input = source[source.index("        val localInput = (input.selectedApp as? SelectedApp.Local)"):source.index("        val resolvedSplitEntryNames = if (")]
input_state = source[source.index("    private var inputFile:"):source.index("    // The worker may delete a temporary download")]
input_state = input_state.replace("private var inputFile", "var inputFile").replace("by savedStateHandle.saveableVar()", "= null")
activity = (manager / "MainActivity.kt").read_text(encoding="utf-8").split("fun leavePatcher(", 1)[1]
assert "patcherVm.onBack(cleanupLocalInput)" in activity.split("PatcherScreen(", 1)[0]
for route, cleanup_flag in [("onBackClick", "false"), ("onReviewSelection", "false"), ("onBackToDashboard", "true")]:
    block = activity.split(f"{route} = {{", 1)[1].split("\n                }", 1)[0]
    assert f"leavePatcher(cleanupLocalInput = {cleanup_flag})" in block
    if cleanup_flag == "false":
        assert "selectedAppInfoVm.updateSelectedApp(app)" in block
fixture = """
import app.universal.patch.manager.data.platform.SharedApkFiles
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object PatcherWorkspaceGate {
    val mutex = Mutex()
    suspend fun <T> withWorkspace(block: suspend () -> T): T = mutex.withLock { block() }
}
typealias PatchSelection = Unit
typealias Options = Unit
class ParcelUuid(val uuid: UUID)
typealias PatcherWorkerProgressSnapshot = Unit
class DownloadResult(val file: File, val needsSplit: Boolean, val merged: Boolean = false, val cleanup: (() -> Unit)? = null)
object SplitApkPreparer {
    fun splitApkEntryNames(file: File) = ZipFile(file).use { zip ->
        zip.entries().asSequence().map { it.name }.filter { it.endsWith(".apk") }.toSet()
    }
}
open class Worker<A>(val id: UUID)
class PatcherWorker(id: UUID) : Worker<PatcherWorker.Args>(id) {
    class Args(val preparedInput: DownloadResult?) : AutoCloseable {
""" + close + """
    }
    companion object { const val UNIQUE_WORK_NAME = "patching" }
}
object Log {
    fun e(tag: String, message: String, error: Throwable) {}
    fun w(tag: String, message: String, error: Throwable) {}
}
enum class ExistingWorkPolicy { REPLACE }
enum class OutOfQuotaPolicy { RUN_AS_NON_EXPEDITED_WORK_REQUEST }
class OneTimeWorkRequest(val id: UUID = UUID.randomUUID()) {
    class Builder(type: Class<*>) {
        fun setExpedited(policy: OutOfQuotaPolicy) = this
        fun build() = OneTimeWorkRequest()
    }
}
class Operation(private val action: () -> Unit) {
    val result get() = this
    fun get() = action()
}
""" + rejection + """
class Repository {
    val requested = CompletableDeferred<Unit>()
    val committed = CompletableDeferred<Unit>()
    val workManager = WorkManager(this)
    lateinit var id: UUID
    var enqueueFails = false
    var throwBeforeOperation = false
    var cancellationConfirmed = true
    suspend fun cancelPersistedUniqueWorkIfPresent(name: String) {
        requested.complete(Unit)
        committed.await()
    }
""" + registry + release + """
}
class WorkManager(val repository: Repository) {
    val cancelled = CompletableDeferred<UUID>()
    var beforeResult: ((UUID) -> Unit)? = null
    var enqueued = false
    fun enqueueUniqueWork(name: String, policy: ExistingWorkPolicy, request: OneTimeWorkRequest): Operation {
        repository.id = request.id
        if (repository.throwBeforeOperation) error("enqueue failed")
        enqueued = true
        beforeResult?.invoke(request.id)
        return Operation { if (repository.enqueueFails) error("enqueue failed") }
    }
    fun cancelWorkById(id: UUID): Operation {
        cancelled.complete(id)
        return Operation { if (!repository.cancellationConfirmed) error("cancel failed") }
    }
    fun cancelUniqueWork(name: String) { error("Expected cancellation by ID") }
}
sealed interface SelectedApp {
    object Search : SelectedApp
    object Download : SelectedApp
    data class Local(val file: File, val temporary: Boolean) : SelectedApp
}
""" + ownership + """
class ManualSetup {
    private val temporaryLocalCleanupPaths = linkedSetOf<String>()
    private var inputSubmission: Job? = null
""" + tracking + release_input + """
    fun clearAfterHandoff(_selectedApp: SelectedApp) {
        trackApprovedInput(_selectedApp)
""" + release_paths + """
    }
}
class Input(val selectedApp: SelectedApp)
class Filesystem(val tempDir: File) { fun deleteRepatchInputStagingFile(path: String?) {} }
class Fixture(val dispatcher: CoroutineDispatcher, val root: File) {
    val workerRepository = Repository()
    val workManager = workerRepository.workManager
    val workFinished = CompletableDeferred<Unit>()
    val cleaned = CompletableDeferred<Unit>()
    val argsStarted = CompletableDeferred<Unit>()
    val argsReady = CompletableDeferred<Unit>()
    var prePatchPreparationJob: Job? = null
    var workerLaunchJob: Job? = null
    var signatureWorkflowJob: Job? = null
    var installPreparationJob: Job? = null
    class ActiveState(var value: Boolean = false)
    val isPatchingActive = ActiveState()
    var signatureWorkflowRunning = false
    val isPatchingStarting get() = prePatchPreparationJob != null || workerLaunchJob != null
    var leavingScreen = false
    var patcherWorkerId: ParcelUuid? = null
    var disposals = 0
    val preparedFile = root.resolve(UUID.randomUUID().toString()).apply { parentFile.mkdirs(); writeText("apk") }
    var preparedInput: DownloadResult? = DownloadResult(preparedFile, false) { disposals++; check(preparedFile.delete()) }
    var preparedInputIncludesDownload = true
    var selectedSplitConfiguration: Any? = Any()
    var patchedRepatchSourcePath: String? = null
    val fs = Filesystem(root.resolve(UUID.randomUUID().toString()).apply { mkdirs() })
    val tempDir = root.resolve(UUID.randomUUID().toString()).apply { mkdirs() }
    suspend fun buildWorkerArgs(selection: PatchSelection, options: Options): PatcherWorker.Args {
        argsStarted.complete(Unit)
        argsReady.await()
        return PatcherWorker.Args(preparedInput)
    }
    fun clearPendingActivityInteractions() {}
    fun clearPatchingNotification() {}
    fun stopPatchingTaskMonitor() {}
    fun cleanupPreparedInput() {
        check(workerLaunchJob?.isCompleted != false) { "Startup still owns the files" }
        check(prePatchPreparationJob?.isCompleted != false) { "Preparation still owns the files" }
        check(patcherWorkerId == null || workFinished.isCompleted) { "Worker still owns the files" }
        preparedInput?.cleanup?.invoke()
        preparedInput = null
        cleaned.complete(Unit)
    }
    val input = Input(SelectedApp.Local(root.resolve(UUID.randomUUID().toString()), temporary = true))
""" + source[source.index("    private val selectedApp = input.selectedApp"):source.index("    val packageName = selectedApp.packageName")] + """
""" + input_state + """
    var prePatchDownloadProgress: Any? = null
    fun startWorker(): Nothing = error("Expected split selection")
    fun resolveInputBeforePatching(): Nothing = error("Expected a local input")
    suspend fun prepareSplit() {
        preparedInput = null
""" + split_input + """
    }
    val forceKeepLocalInput = false
    fun updateSplitStepRequirement(file: File, needsSplitOverride: Boolean, merged: Boolean) {}
    var afterCopy: () -> Unit = {}
    fun File.copyTo(target: File, overwrite: Boolean): File {
        target.writeBytes(readBytes())
        afterCopy()
        return target
    }
    suspend fun receiveLocalFile() {
""" + worker_input + """
        val receive: suspend (File, Boolean, Boolean) -> Unit = """ + callback + """
        receive(SharedApkFiles.resolve((selectedForRun as SelectedApp.Local).file), false, false)
    }
""" + selection + cleanup + """
    suspend fun awaitWorkToFinish(id: UUID) { workFinished.await() }
    suspend fun submit() = launchWorker(Unit, Unit)
    // PRODUCTION_METHODS
}
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
fun main(args: Array<String>) = runBlocking {
    newSingleThreadContext("Main").use { main ->
        withContext(main) {
            val state = Fixture(main, File(args[0]))
            check(!state.shouldConfirmPatchingCancellation())
            state.prePatchPreparationJob = Job()
            check(state.shouldConfirmPatchingCancellation())
            state.prePatchPreparationJob = null
            state.workerLaunchJob = Job()
            check(state.shouldConfirmPatchingCancellation())
            state.workerLaunchJob = null
            // Worker submission has completed, but the UI/LiveData still says idle.
            state.patcherWorkerId = ParcelUuid(UUID.randomUUID())
            check(state.shouldConfirmPatchingCancellation())
            state.patcherWorkerId = null
            state.isPatchingActive.value = true
            check(state.shouldConfirmPatchingCancellation())
            state.isPatchingActive.value = false
            state.signatureWorkflowRunning = true
            check(state.shouldConfirmPatchingCancellation())
            state.signatureWorkflowRunning = false
            check(!state.shouldConfirmPatchingCancellation())
            val name = PatcherWorker.UNIQUE_WORK_NAME
            fun ready() = Fixture(main, File(args[0])).apply {
                argsReady.complete(Unit)
                workerRepository.committed.complete(Unit)
            }
            // Failed submission must stop looking active only when cancellation was confirmed.
            for (confirmed in listOf(true, false)) {
                val failed = ready()
                failed.workerRepository.enqueueFails = true
                failed.workerRepository.cancellationConfirmed = confirmed
                try {
                    failed.submit()
                    error("Failed enqueue succeeded")
                } catch (error: IllegalStateException) {
                    check(error.message == "enqueue failed")
                }
                check((failed.patcherWorkerId == null) == confirmed)
                check(failed.shouldConfirmPatchingCancellation() == !confirmed)
                val repo = failed.workerRepository
                check(failed.preparedInput == null && failed.preparedFile.isFile == !confirmed)
                check(repo.workerInputs.containsKey(repo.id) == !confirmed)
                check(failed.disposals == if (confirmed) 1 else 0)
                if (!confirmed) {
                    repo.cancellationConfirmed = true
                    check(repo.cancelUniqueWork(name, repo.id))
                }
                repo.clearActiveUniqueWork(name, repo.id)
                check(failed.disposals == 1 && !failed.preparedFile.exists())
            }
            val synchronous = ready()
            synchronous.workerRepository.throwBeforeOperation = true
            check(runCatching { synchronous.submit() }.isFailure)
            check(synchronous.disposals == 1 && synchronous.preparedInput == null && synchronous.patcherWorkerId == null)

            val claimed = ready()
            var owned: PatcherWorker.Args? = null
            claimed.workerRepository.enqueueFails = true
            claimed.workManager.beforeResult = { id -> owned = claimed.workerRepository.claimInput(PatcherWorker(id)) }
            check(runCatching { claimed.submit() }.isFailure)
            check(claimed.disposals == 0 && claimed.preparedFile.isFile)
            requireNotNull(owned).close()
            check(claimed.disposals == 1 && !claimed.preparedFile.exists())

            val retained = ready()
            retained.preparedInput = DownloadResult(retained.preparedFile, false)
            val retainedId = retained.submit()
            check(!retained.workerRepository.cancelUniqueWork(name, UUID.randomUUID()))
            check(retained.workerRepository.workerInputs.containsKey(retainedId))
            check(retained.workerRepository.cancelUniqueWork(name))
            check(retained.preparedFile.isFile && retained.disposals == 0)

            val stopped = Fixture(main, File(args[0]))
            stopped.argsReady.complete(Unit)
            val submission = async(start = CoroutineStart.UNDISPATCHED) { runCatching { stopped.submit() } }
            stopped.workerRepository.requested.await()
            check(stopped.workerRepository.cancelUniqueWork(name))
            stopped.workerRepository.committed.complete(Unit)
            check(submission.await().isFailure && !stopped.workManager.enqueued)
            check(stopped.disposals == 1 && stopped.workerRepository.workerInputs.isEmpty())
            val before = Fixture(main, File(args[0]))
            before.workerLaunchJob = launch(start = CoroutineStart.UNDISPATCHED) { before.submit() }
            before.argsStarted.await()
            before.onBack(true)
            withTimeout(3000) { before.cleaned.await() }
            check(!before.workerRepository.requested.isCompleted)
            check(before.preparedInput == null && before.disposals == 1)

            val during = Fixture(main, File(args[0]))
            during.argsReady.complete(Unit)
            during.workerLaunchJob = launch(start = CoroutineStart.UNDISPATCHED) {
                during.submit()
                currentCoroutineContext().ensureActive()
                error("Cancelled startup resumed after submission")
            }
            during.workerRepository.requested.await()
            during.onBack(true)
            yield()
            check(!during.cleaned.isCompleted && during.preparedInput != null)
            during.workerRepository.committed.complete(Unit)
            check(withTimeout(3000) { during.workManager.cancelled.await() } == during.workerRepository.id)
            check(during.patcherWorkerId?.uuid == during.workerRepository.id)
            check(during.preparedInput == null && during.disposals == 1 && !during.preparedFile.exists())
            check(during.workerRepository.workerInputs.isEmpty())
            check(!during.cleaned.isCompleted)
            PatcherWorkspaceGate.mutex.lock()
            during.workFinished.complete(Unit)
            yield()
            check(!during.cleaned.isCompleted) { "Terminal WorkInfo was mistaken for released files" }
            PatcherWorkspaceGate.mutex.unlock()
            withTimeout(3000) { during.cleaned.await() }
            // Back must be idempotent.
            during.onBack(true)
            check(during.disposals == 1)

            val running = ready()
            val runningId = running.submit()
            running.workerRepository.claimInput(PatcherWorker(runningId)).use {
                running.onBack(true)
                check(withTimeout(3000) { running.workManager.cancelled.await() } == runningId)
                check(running.disposals == 0 && running.preparedFile.isFile)
            }
            running.workFinished.complete(Unit)
            withTimeout(3000) { running.cleaned.await() }
            check(running.disposals == 1 && !running.preparedFile.exists())

            val restored = ready()
            val persistedId = UUID.randomUUID()
            restored.patcherWorkerId = ParcelUuid(persistedId)
            restored.onBack(false)
            check(withTimeout(3000) { restored.workManager.cancelled.await() } == persistedId)
            restored.workFinished.complete(Unit)
            withTimeout(3000) { restored.cleaned.await() }

            val preparing = Fixture(main, File(args[0]))
            val releasePreparation = CompletableDeferred<Unit>()
            preparing.prePatchPreparationJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { releasePreparation.await() }
                }
            }
            check(preparing.shouldConfirmPatchingCancellation())
            check(preparing.prePatchPreparationJob?.isActive == true)
            preparing.onBack(false)
            check(preparing.prePatchPreparationJob?.isCancelled == true)
            yield()
            check(!preparing.cleaned.isCompleted)
            releasePreparation.complete(Unit)
            withTimeout(3000) { preparing.cleaned.await() }
            check(preparing.disposals == 1 && !preparing.workManager.enqueued)

            val installing = Fixture(main, File(args[0]))
            val releaseInstaller = CompletableDeferred<Unit>()
            installing.installPreparationJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { releaseInstaller.await() }
                }
            }
            installing.onBack(true)
            yield()
            check(!installing.cleaned.isCompleted)
            releaseInstaller.complete(Unit)
            withTimeout(3000) { installing.cleaned.await() }
            println("PASS: Back during startup/preparation, worker ownership, and confirmed/unconfirmed enqueue cancellation")

            val failures = mutableListOf<String>()
            for (mode in listOf("return", "cancel-active", "cancel-copy", "fallback", "same-file", "dashboard")) {
                val run = ready()
                val original = (run.input.selectedApp as SelectedApp.Local).file.apply { writeText("approved") }
                if (mode == "same-file") run.inputFile = original
                if (mode == "cancel-copy") {
                    val job = launch(start = CoroutineStart.LAZY) { run.receiveLocalFile() }
                    run.afterCopy = { job.cancel() }
                    job.start()
                    job.join()
                    check(job.isCancelled)
                } else {
                    run.receiveLocalFile()
                    val copy = checkNotNull(run.inputFile)
                    check((copy == original) == (mode == "same-file") && copy.readText() == "approved")
                }
                if (mode == "fallback") check(original.delete())
                val handoff = run.currentSelectedApp as SelectedApp.Local
                val returned = handoff.file
                check(returned == if (mode == "fallback") run.inputFile else original)
                if (mode == "cancel-active") {
                    run.patcherWorkerId = ParcelUuid(UUID.randomUUID())
                    PatcherWorkspaceGate.mutex.lock()
                }
                run.onBack(mode == "dashboard")
                if (mode == "cancel-active") {
                    withTimeout(3000) { run.workManager.cancelled.await() }
                    run.workFinished.complete(Unit)
                    yield()
                    check(!run.cleaned.isCompleted && run.inputFile!!.isFile && original.isFile)
                    PatcherWorkspaceGate.mutex.unlock()
                }
                withTimeout(3000) { run.cleaned.await() }
                PatcherWorkspaceGate.withWorkspace { }
                if (mode == "dashboard") check(!original.exists()) else check(returned.readText() == "approved")
                val expected = if (mode == "fallback") listOf(returned) else emptyList()
                if (run.fs.tempDir.listFiles()!!.toList() != expected) {
                    println("FAIL: $mode redundant worker input")
                    failures += mode
                } else println("PASS: $mode")
                if (mode == "fallback") {
                    ManualSetup().clearAfterHandoff(handoff)
                    check(!returned.exists())
                }
            }
            for (mode in listOf("back", "review", "cancel-active", "dashboard", "worker-copy", "fallback")) {
                val run = ready()
                val staged = (run.input.selectedApp as SelectedApp.Local).file
                val owners = run.root.resolve(UUID.randomUUID().toString()).apply { mkdirs() }
                val archive = owners.resolve("source.apks")
                ZipOutputStream(archive.outputStream()).use { out ->
                    for (entry in listOf("base.apk", "config.en.apk")) {
                        out.putNextEntry(ZipEntry(entry))
                        out.write(entry.toByteArray())
                        out.closeEntry()
                    }
                }
                val bytes = archive.readBytes()
                val others = listOf(owners.resolve("download.apks"), owners.resolve("saved.apks"))
                SharedApkFiles.copy(archive, others.first(), listOf(owners))
                SharedApkFiles.copy(others.first(), others.last(), listOf(owners))
                others.first().copyTo(staged)
                val blob = SharedApkFiles.resolve(staged)
                check(blob != staged && blob.extension == "apks" && blob.readBytes().contentEquals(bytes))
                check(others.all { it.isFile && SharedApkFiles.resolve(it) == blob })
                if (mode == "worker-copy") {
                    run.receiveLocalFile()
                    val copy = checkNotNull(run.inputFile)
                    check(copy != blob && copy.readBytes().contentEquals(bytes))
                    run.receiveLocalFile()
                    check(run.inputFile == copy)
                } else {
                    run.prepareSplit()
                    check(run.inputFile == blob && run.preparedInput?.file == blob)
                    if (mode == "review") {
                        run.preparedInput = null // Worker took the prepared input before Review.
                        run.receiveLocalFile() // Retry reuses the already resolved file.
                        check(run.inputFile == blob)
                    }
                }
                check(staged.isFile && blob.isFile)
                if (mode == "fallback") check(staged.delete())
                val handoff = run.currentSelectedApp as SelectedApp.Local
                val returned = handoff.file
                check(returned == if (mode == "fallback") blob else staged)
                if (mode == "cancel-active") run.patcherWorkerId = ParcelUuid(UUID.randomUUID())
                run.onBack(mode == "dashboard")
                if (mode == "cancel-active") {
                    withTimeout(3000) { run.workManager.cancelled.await() }
                    check(!run.cleaned.isCompleted && staged.isFile && blob.isFile)
                    run.workFinished.complete(Unit)
                }
                withTimeout(3000) { run.cleaned.await() }
                PatcherWorkspaceGate.withWorkspace { }
                check(run.fs.tempDir.listFiles()!!.isEmpty())
                check(staged.exists() == (mode != "dashboard" && mode != "fallback"))
                if (mode == "fallback") {
                    check(blob.isFile)
                    ManualSetup().clearAfterHandoff(handoff)
                }
                val retained = if (mode == "dashboard" || mode == "fallback") others else others + returned
                if (!retained.all { it.isFile && SharedApkFiles.resolve(it) == blob && blob.isFile && blob.readBytes().contentEquals(bytes) }) {
                    println("FAIL: pooled-$mode shared archive lost")
                    failures += "pooled-$mode"
                } else println("PASS: pooled-$mode")
            }
            check(failures.isEmpty()) { failures }
        }
    }
}
""".replace("    // PRODUCTION_METHODS", confirmation + "\n" + submission + "\n" + back)
scratch = ROOT / "build/devupdate"
scratch.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="patcher-startup-cancel-", dir=scratch) as temporary:
    work = Path(temporary)
    harness = work / "Main.kt"
    harness.write_text(fixture, encoding="utf-8")
    classes = work / "classes"
    subprocess.run(list(map(str, [JAVA, "-cp", cp(compiler),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, harness,
        manager / "data/platform/SharedApkFiles.kt"])), check=True, timeout=90)
    results = [subprocess.run([JAVA, *flags, f"-Djava.io.tmpdir={work}", "-cp", cp([classes] + deps),
                               "MainKt", work / "files"], timeout=20).returncode for flags in ([], ["-ea"])]
    assert results == [0, 0], results
