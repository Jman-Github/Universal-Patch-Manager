"""Exercise worker rejection, cancellation and failed retry recovery with the coordinator code."""
from pathlib import Path
import subprocess
import tempfile

base = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(base)}
exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
domain = ns["ROOT"] / "app/src/main/java/app/universal/patch/manager/domain"
coordinator = (domain / "batch/BatchPatchCoordinator.kt").read_text(encoding="utf-8")

def section(start, end):
    begin = coordinator.index(start)
    return coordinator[begin:coordinator.index(end, begin)]

worker = (domain / "worker/WorkerRepository.kt").read_text(encoding="utf-8")
cancel_work = worker[worker.index("    fun cancelUniqueWork("):worker.index("    fun updateActiveProgressSnapshot(")]
rejection = worker[worker.index("class UniqueWorkAlreadyRunningException"):worker.index("class WorkerRepository")]
queue = section("                    var keepOutput = false", "                        repatchSourcePath = patchResult.")
patcher = section("    private suspend fun runPatcher(", "): BatchPatchWorkerResult {")
enqueue = section("        val id = try {\n            workerRepository.launchExpedited", "        return try {\n            PatcherWorker.showInitialNotification")
cleanup_start = coordinator.rindex("                    } finally {", 0, coordinator.index("signatureMetadataSource?.delete()"))
cleanup = coordinator[cleanup_start:coordinator.index("                } catch (cancelled:", cleanup_start)]
interrupted = section("        } catch (cancelled: CancellationException) {\n            withContext(NonCancellable) { installJob", "    private suspend fun hasOriginalSignatureMetadata")
cancel = section("    suspend fun cancel()", "    @Synchronized\n    fun clear()")
finish = section("    private suspend fun finish(state:", "    private suspend fun persistResult")
retry = section("    @Synchronized\n    private fun publishPlan(", "    @Synchronized\n    fun start()")
save = section("    suspend fun saveForLater(", "    fun discardUnsavedPatchedFiles(")
save_update = section("    private fun updateSavedItem(", "    suspend fun shutdown(")
inputs = (domain / "repository/PatchOptionInputManager.kt").read_text(encoding="utf-8")
ownership = inputs[inputs.index("internal data class PendingInputTransfer("):]
reconcile = section("internal fun PendingPatchOptionInputOwnership.reconcileBatchInputs(", "internal fun canLaunchExternalBatchInstaller(")
resolver = (domain / "batch/BatchPlanResolver.kt").read_text(encoding="utf-8")
planned_retry = resolver[resolver.index("    suspend fun resolveRetry("):resolver.index("    suspend fun resolveManual(")]
models = (domain / "batch/BatchPatchModels.kt").read_text(encoding="utf-8")
item_states = models[models.index("enum class BatchItemState"):models.index("enum class BatchInstallOutcome")]
can_attach = models[models.index("    val canAttachInput get()"):models.index("    val canEditPatches get()")]
can_retry = models[models.index("    val canRetry get()"):models.index("    val activeItem get()")]
result_start = models.index("internal fun BatchRunState.resultForSaveAndLeave()")
result_for_save = models[result_start:models.index("\n\n", result_start)]
fixture = """
package app.universal.patch.manager.domain.batch
import app.universal.patch.manager.domain.storage.PatcherWorkspaceGate
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class Work {
    val cancelled = mutableListOf<UUID>()
    lateinit var current: UUID
    fun cancelUniqueWork(name: String) { cancelled += current }
    fun cancelWorkById(id: UUID) { cancelled += id }
}
""" + rejection + """
class PatcherWorker {
    class Args
    companion object {
        const val UNIQUE_WORK_NAME = "patch"
        fun clearBackgroundExecutionRequested() {}
    }
}
object R { object string { const val patcher_already_running = "busy" } }
object Log {
    fun w(tag: String, message: String, error: Throwable) {}
    fun e(tag: String, message: String, error: Throwable) {}
}
class Repository {
    var launchError: Throwable? = null
    suspend fun <W, A> launchExpedited(name: String, args: A): UUID {
        launchError?.let { throw it }
        return UUID.randomUUID()
    }
    val workManager = Work()
    val activeUniqueWorkIds = ConcurrentHashMap<String, UUID>()
    val workerInputs = ConcurrentHashMap<UUID, Any>()
    val activeWorkerProgressSnapshots = ConcurrentHashMap<UUID, Any>()
""" + cancel_work + """
}
fun checkCancellationTarget() {
    val old = UUID.randomUUID(); val next = UUID.randomUUID()
    val repo = Repository()
    repo.activeUniqueWorkIds["patch"] = old
    repo.workerInputs[old] = Unit; repo.workerInputs[next] = Unit
    // The replacement owns the name by the time WorkManager processes the request.
    repo.workManager.current = next
    repo.cancelUniqueWork("patch", expectedId = old)
    check(repo.workManager.cancelled == listOf(old)) { "A replacement worker was cancelled by name" }
    repo.activeUniqueWorkIds["patch"] = next
    repo.cancelUniqueWork("patch", expectedId = old)
    check(repo.activeUniqueWorkIds["patch"] == next && repo.workerInputs.keys == setOf(next))
    check(repo.workManager.cancelled == listOf(old))
    repo.cancelUniqueWork("patch")
    check(repo.workManager.cancelled == listOf(old, next) && repo.workerInputs.isEmpty())
}

""" + ownership + "\n" + reconcile + item_states + """
enum class BatchPhase { RUNNING, INSTALLING, CANCELLING, FINISHED, PLANNING, PREFLIGHT }
enum class BatchQueueOrigin { PLANNED, LIVE_MANUAL, RESTORED_MANUAL }
typealias ManualBatchPatchEntry = BatchPatchItem
data class BatchPatchReview(val options: String?)
data class BatchPatchItem(val state: BatchItemState = BatchItemState.RUNNING, val installing: Boolean = false,
    val key: String = "item", val saving: Boolean = false, val savedForLater: Boolean = false,
    val patchedFile: File? = null, val repatchSourcePath: String? = null,
    val input: String? = null, val message: String? = null, val logLines: List<String> = emptyList(),
    val packageName: String = key, val sourceEntryKey: String? = null, val request: String? = null,
    val useMount: Boolean = false, val signatureWorkflow: Boolean = false,
    val options: String? = null, val pendingMorpheOptions: String? = null, val patchReview: BatchPatchReview? = null) {
    val requestOptions get() = options
    val needsSaveBeforeLeaving get() = state == BatchItemState.SUCCEEDED && patchedFile?.isFile == true && !savedForLater
    fun heldBatchConfiguration() = request
""" + can_attach + """
    fun toManualRetryEntry() = takeIf { input != null }
    fun forRestoredManualRetry(): BatchPatchItem? = null
    fun forRetryPreflight() = this
}
data class BatchRunState(val phase: BatchPhase = BatchPhase.RUNNING, val items: List<BatchPatchItem> = listOf(BatchPatchItem()),
    val activeIndex: Int? = 0, val activeInstallKey: String? = null, val detail: String? = null,
    val scheduled: Boolean = false, val progress: Float = 0f, val restored: Boolean = false,
    val queueOrigin: BatchQueueOrigin = BatchQueueOrigin.PLANNED, val resultBeforeRetry: BatchRunState? = null,
    val resultUnavailable: Boolean = false) {
""" + can_retry + """
    val unsavedPatchedItems get() = items.filter { it.needsSaveBeforeLeaving }
}
""" + result_for_save + """
data class SavedOutput(val file: File, val repatchSourcePath: String, val sourceEntryKey: String)
class PlannedResolver(val snapshot: BatchRunState) {
""" + planned_retry + """
    fun resolveItem(targetIdentifier: String, recordedPackageName: String?, forcedUseMount: Boolean?,
        attachedInput: String? = null, requested: String? = null, retry: BatchRunState? = null): BatchPatchItem {
        val row = snapshot.items.single { it.key == targetIdentifier }
        if (row.request == null) {
            check(attachedInput == null && requested == null && retry == null && forcedUseMount == null)
            check(recordedPackageName == row.packageName.takeUnless { it == row.key })
        } else {
            check(retry === snapshot && attachedInput == row.input && requested == row.request)
            check(recordedPackageName == row.packageName && forcedUseMount == row.useMount)
        }
        return row.copy(key = row.packageName, signatureWorkflow = false)
    }
}
fun File.patchedSelectionFile() = resolveSibling("selection")
class BatchPatchCoordinator(val scope: CoroutineScope, val output: File) {
    val executionGate = BatchExecutionGate()
    val executionOwner = Any().also { check(executionGate.tryAcquire(it)) }
    val mutableState = MutableStateFlow<BatchRunState?>(BatchRunState())
    val persisting = CompletableDeferred<Unit>()
    val allowSave = CompletableDeferred<Unit>()
    val closed = AtomicBoolean(false)
    var liveScheduledExecution = false
    val workerRepository = Repository()
    val app = this
    fun getString(value: String) = value
    val TAG = "batch"
    val prefs = this
    val autoPatchInstallWithShizuku = AtomicBoolean(false)
    fun batchForcedUseMount(scheduled: Boolean, shizuku: Boolean): Boolean? = null
    val resolver = this
    var resolve: suspend (List<BatchPatchItem>) -> List<BatchPatchItem> = { rows ->
        rows.map { it.copy(state = BatchItemState.READY) }
    }
    var plannedSnapshot: BatchRunState? = null
    suspend fun resolveRetry(items: List<BatchPatchItem>, forcedUseMount: Boolean?, retry: BatchRunState): List<BatchPatchItem> {
        plannedSnapshot = retry
        return resolve(PlannedResolver(retry).resolveRetry(items, forcedUseMount, retry))
    }
    suspend fun resolveManual(entries: List<ManualBatchPatchEntry>, retry: BatchRunState): List<BatchPatchItem> {
        check(retry.phase == BatchPhase.FINISHED)
        return resolve(entries)
    }
    var job: Job? = null
    var installJob: Job? = null
    var cancellation: CompletableDeferred<Unit>? = null
    val fs = this
    fun deleteRepatchInputStagingFile(path: String?) {}
    fun releaseExecution() { executionGate.release(executionOwner) }
    var persistPatchedItem: suspend (BatchPatchItem, File) -> SavedOutput = { _, _ -> error("Unexpected save") }
    val persisted = mutableListOf<BatchRunState>()
    suspend fun persistResult(state: BatchRunState) {
        persisted += state
        persisting.complete(Unit)
        allowSave.await()
    }
    suspend fun finishInterruptedInstall(error: Throwable): Unit = error("No install expected")
    fun start() {
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) { runQueue() }
    }
""" + patcher + """) {
        val backgroundExecution = false
        val args = PatcherWorker.Args()
""" + enqueue + """
        awaitCancellation()
    }
    suspend fun runQueue() {
        val signatureMetadataSource: File? = null
        val item = BatchPatchItem(); val itemIndex = 0; val queueIndex = 0; val indexes = listOf(0)
        try {
""" + queue + cleanup + interrupted + cancel + finish + retry + save + save_update + """
}
suspend fun checkRejection(dir: File) = coroutineScope {
    val release = CompletableDeferred<Unit>()
    val otherWorker = launch(start = CoroutineStart.UNDISPATCHED) {
        PatcherWorkspaceGate.withWorkspace { release.await() }
    }
    fun attempt(output: File, error: Exception) = async(start = CoroutineStart.UNDISPATCHED) {
        output.writeText("staged")
        val coordinator = BatchPatchCoordinator(this, output)
        coordinator.workerRepository.launchError = error
        runCatching { coordinator.runQueue() }.exceptionOrNull()
    }
    val duplicate = UniqueWorkAlreadyRunningException("patch")
    val uncertain = IllegalStateException("unknown enqueue outcome")
    val rejectedOutput = dir.resolve("rejected.apk")
    val uncertainOutput = dir.resolve("uncertain.apk")
    val rejected = attempt(rejectedOutput, duplicate)
    val pending = attempt(uncertainOutput, uncertain)
    try {
        val error = withTimeout(2_000) { rejected.await() }
        check(error?.cause === duplicate && !rejectedOutput.exists())
        check(!otherWorker.isCompleted)
        withTimeoutOrNull(150) { pending.join() }
        check(!pending.isCompleted && uncertainOutput.exists()) { "Unconfirmed enqueue bypassed the gate" }
    } finally {
        release.complete(Unit)
    }
    check(pending.await() === uncertain && !uncertainOutput.exists())
    println("Rejected work cleaned up without waiting; uncertain submission waited for the workspace")
}

suspend fun checkRetry(output: File) = coroutineScope {
    val success = BatchPatchItem(BatchItemState.SUCCEEDED, key = "saved", patchedFile = output)
    val failed = BatchPatchItem(BatchItemState.FAILED, key = "pkg__saved", packageName = "pkg",
        input = "installed@42", request = "edited", useMount = true, signatureWorkflow = true,
        message = "original", logLines = listOf("log"))
    val cancelled = BatchPatchItem(BatchItemState.CANCELLED, key = "cancelled", input = "installed@7")
    for (live in listOf(false, true)) {
        val c = BatchPatchCoordinator(this, output)
        c.liveScheduledExecution = live
        val original = BatchRunState(BatchPhase.FINISHED, listOf(success, failed, cancelled),
            activeIndex = null, scheduled = true, restored = !live, progress = 1f)
        c.mutableState.value = original
        c.resolve = { error("lookup failed") }
        check(c.retryFailed())
        c.job!!.join()
        check(c.mutableState.value === original && original.canRetry && !c.persisting.isCompleted)
        check(c.executionGate.isOwnedBy(c.executionOwner) == live)
        c.resolve = { rows ->
            check(c.plannedSnapshot === original && rows == listOf(failed, cancelled))
            listOf(failed.copy(state = BatchItemState.READY))
        }
        check(c.retryFailed())
        c.job!!.join()
        val plan = c.mutableState.value!!
        check(plan.phase == BatchPhase.PREFLIGHT && plan.resultBeforeRetry == original)
        check(plan.items[0] === success && plan.items[1].state == BatchItemState.READY)
        check(plan.items[2].state == BatchItemState.FAILED && c.executionGate.isOwnedBy(c.executionOwner))
    }
    val manual = BatchPatchCoordinator(this, output)
    val result = BatchRunState(BatchPhase.FINISHED, listOf(failed, cancelled), queueOrigin = BatchQueueOrigin.LIVE_MANUAL)
    manual.mutableState.value = result
    check(manual.retryFailed(emptyList()))
    manual.job!!.join()
    check(manual.mutableState.value === result && result.canRetry && !manual.persisting.isCompleted)
    check(!manual.executionGate.isOwnedBy(manual.executionOwner))
    manual.resolve = { rows -> rows.map { it.copy(state = BatchItemState.NEEDS_APK) } }
    check(manual.retryFailed(listOf(cancelled)))
    manual.job!!.join()
    val plan = manual.mutableState.value!!
    check(plan.phase == BatchPhase.PREFLIGHT && plan.items.last().canAttachInput)
    check(plan.items.first().logLines == failed.logLines && plan.resultBeforeRetry == result)
    check(plan.queueOrigin == BatchQueueOrigin.LIVE_MANUAL)

    for (origin in listOf(BatchQueueOrigin.LIVE_MANUAL, BatchQueueOrigin.RESTORED_MANUAL)) {
        val detached = BatchPatchCoordinator(this, output)
        val old = failed.copy(options = "previous.file")
        val completed = result.copy(items = listOf(success, old), queueOrigin = origin,
            restored = origin == BatchQueueOrigin.RESTORED_MANUAL)
        detached.mutableState.value = completed
        // Result links supply no queue. Restored runs must ignore even a new entry with the same key.
        val entries = if (completed.restored) listOf(old.copy(input = "unrelated")) else null
        check(detached.retryFailed(entries))
        detached.job!!.join()
        val retry = detached.mutableState.value!!
        check(retry.phase == BatchPhase.PREFLIGHT && retry.queueOrigin == BatchQueueOrigin.RESTORED_MANUAL)
        check(retry.resultBeforeRetry == completed && retry.items.first() === success && !detached.persisting.isCompleted)
        val ready = retry.items.last()
        check(ready == old.copy(state = BatchItemState.READY))
        val owner = PendingPatchOptionInputOwnership()
        val edited = retry.copy(items = listOf(success, ready.copy(options = "picked.file")))
        owner.reconcileBatchInputs(edited) { rows ->
            (rows as List<*>).filterIsInstance<List<*>>().flatten().filterIsInstance<String>().toSet()
        }
        check(owner.releaseAll() == setOf("previous.file", "picked.file"))
    }

    val interrupted = BatchPatchCoordinator(this, output)
    interrupted.mutableState.value = result
    interrupted.resolve = { throw CancellationException("lookup interrupted") }
    check(interrupted.retryFailed(emptyList()))
    interrupted.job!!.join()
    check(interrupted.job!!.isCancelled && interrupted.mutableState.value === result)
    check(!interrupted.executionGate.isOwnedBy(interrupted.executionOwner))

    val resolving = CompletableDeferred<Unit>()
    interrupted.resolve = { resolving.complete(Unit); awaitCancellation() }
    check(interrupted.retryFailed(emptyList()))
    resolving.await()
    val cancel = launch { interrupted.cancel() }
    interrupted.persisting.await()
    try {
        check(interrupted.mutableState.value?.phase == BatchPhase.CANCELLING)
        check(interrupted.executionGate.isOwnedBy(interrupted.executionOwner))
    } finally {
        interrupted.allowSave.complete(Unit)
    }
    cancel.join()
    check(interrupted.mutableState.value?.canRetry == true)
    check(!interrupted.executionGate.isOwnedBy(interrupted.executionOwner))
    println("Retry recovered on resolver failure and missing sources; mixed plans and cancellation ownership verified")
}

suspend fun checkSaveAndLeave(dir: File) = coroutineScope {
    for (cancel in listOf(false, true)) {
        fun sibling(key: String) = BatchPatchItem(BatchItemState.SUCCEEDED, key = key, packageName = "pkg",
            patchedFile = dir.resolve("$key-$cancel.apk").apply { writeText("temporary") })
        val first = sibling("one")
        val second = sibling("two")
        val failed = BatchPatchItem(BatchItemState.FAILED, key = "pkg__failed", packageName = "pkg",
            input = "old.apk", request = "original", options = "previous.file")
        val original = BatchRunState(BatchPhase.FINISHED, listOf(first, second, failed), activeIndex = null, progress = 1f)
        val c = BatchPatchCoordinator(this, dir.resolve("unused.apk"))
        c.mutableState.value = original
        check(c.retryFailed())
        c.job!!.join()
        val plan = c.mutableState.value!!
        val edited = plan.items.last().copy(input = "new.apk", request = "custom", options = "picked.file")
        c.mutableState.value = plan.copy(items = listOf(edited, second, first))
        c.allowSave.complete(Unit)
        val attempts = mutableListOf<String>()
        var failSecond = true
        c.persistPatchedItem = { row, file ->
            attempts += row.key
            check(c.mutableState.value!!.phase == BatchPhase.PREFLIGHT && c.mutableState.value!!.items.first() === edited)
            if (row.key == second.key && failSecond) {
                if (cancel) throw CancellationException("interrupted")
                error("copy failed")
            }
            val target = dir.resolve("saved-${file.name}")
            check(file.renameTo(target))
            SavedOutput(target, "retained-${row.key}", "saved-${row.key}")
        }
        if (cancel) {
            check(runCatching { c.saveAllForLater() }.exceptionOrNull() is CancellationException)
        } else {
            check(!c.saveAllForLater())
        }
        val retry = c.mutableState.value!!
        val completed = retry.resultBeforeRetry!!
        check(retry.phase == BatchPhase.PREFLIGHT && retry.items.first() === edited)
        check(completed.phase == BatchPhase.FINISHED && completed.items.last() === failed)
        check(retry.items.none { it.saving } && completed.items.none { it.saving })
        val saved = completed.items.first()
        check(saved.savedForLater && saved.patchedFile?.isFile == true && saved.sourceEntryKey == "saved-one")
        check(saved.repatchSourcePath == "retained-one" && retry.items.last() == saved)
        check(retry.unsavedPatchedItems.map { it.key } == listOf(second.key) && retry.items[1] == completed.items[1])
        check(c.executionGate.isOwnedBy(c.executionOwner) && !c.executionGate.isSavingFor(c.executionOwner))
        check(!c.executionGate.tryAcquire(Any()))
        if (!cancel) check(c.persisted.single() == completed)

        failSecond = false
        check(c.saveAllForLater())
        check(attempts == listOf("one", "two", "two")) { "An already moved output was saved twice" }
        val finished = c.mutableState.value!!
        check(finished == c.persisted.last() && finished.phase == BatchPhase.FINISHED && finished.items.last() === failed)
        check(finished.resultBeforeRetry == null && finished.items.take(2).all { it.savedForLater && !it.saving })
        check(!c.executionGate.isOwnedBy(c.executionOwner))
    }
}

fun main(args: Array<String>) = runBlocking {
    withTimeout(5_000) {
        checkRejection(File(args[0]).parentFile)
        checkRetry(File(args[0]))
        checkSaveAndLeave(File(args[0]).parentFile)
        val output = File(args[0]).apply { writeText("writing") }
        val releaseWorker = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            PatcherWorkspaceGate.withWorkspace { releaseWorker.await(); output.writeText("published") }
        }
        val coordinator = BatchPatchCoordinator(this, output)
        coordinator.start()
        val cancel = async(start = CoroutineStart.UNDISPATCHED) { coordinator.cancel() }
        yield()
        val removedEarly = !output.exists()
        releaseWorker.complete(Unit)
        worker.join()
        coordinator.persisting.await()
        val secondCancel = async(start = CoroutineStart.UNDISPATCHED) { coordinator.cancel() }
        check(!secondCancel.isCompleted)
        val retryAdmitted = coordinator.retryFailed()
        val phaseDuringSave = coordinator.mutableState.value?.phase
        coordinator.allowSave.complete(Unit)
        cancel.await(); secondCancel.await()
        println("removedEarly=$removedEarly orphan=${output.exists()} retryDuringSave=$retryAdmitted phase=$phaseDuringSave")
        check(!removedEarly && !output.exists()) { "Workspace cleanup raced output publication" }
        check(!retryAdmitted && phaseDuringSave == BatchPhase.CANCELLING) { "Cancellation exposed an unfinished result" }
        check(!coordinator.executionGate.isOwnedBy(coordinator.executionOwner))
        check(coordinator.retryFailed() && coordinator.executionGate.isOwnedBy(coordinator.executionOwner))
        checkCancellationTarget()
    }
}
"""
with tempfile.TemporaryDirectory(prefix="batch-cancel-") as directory:
    src, classes = Path(directory)/"Main.kt", Path(directory)/"classes"
    src.write_text(fixture, encoding="utf-8")
    java, cp = ns["JAVA"], ns["cp"]
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp(ns["deps"]), "-d", classes, src,
                    domain/"batch/BatchExecutionControl.kt", domain/"storage/CacheCleanupGuard.kt",
                    domain/"storage/PatcherWorkspaceGate.kt"], check=True, timeout=90)
    subprocess.run([java, "-cp", cp([classes] + ns["deps"]), "app.universal.patch.manager.domain.batch.MainKt",
                    Path(directory)/"out.apk"], check=True, timeout=15)
